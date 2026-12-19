package app.lxmusic.data.tagger

import app.lxmusic.data.download.AudioContainer
import app.lxmusic.data.download.AudioValidator

data class Id3v2Header(
    val major: Int,
    val flags: Int,
    val tagSize: Int,
    val totalSize: Int,
)

/**
 * 纯 Kotlin 独立标签解析器（L2 核验）：
 * - ID3v2.2/2.3/2.4：按版本区分帧长（v2.3 普通大端 int32、v2.4 syncsafe），解析 TPE1/TPE2/TIT2/TALB/USLT/APIC；
 * - FLAC：fLaC 元数据块与 Vorbis Comment 逐条解析（ARTIST 条数、ALBUMARTIST、LYRICS、METADATA_BLOCK_PICTURE base64/PICTURE 块）。
 * 不依赖 jaudiotagger，也不依赖 javax.imageio。
 */
object TagFormat {

    // ------------------------------------------------------------ ID3v2

    fun id3Header(bytes: ByteArray): Id3v2Header? {
        if (bytes.size < 10 || !matchesAscii(bytes, 0, "ID3")) return null
        val major = bytes[3].toInt() and 0xFF
        if (major !in 2..4) return null
        val flags = bytes[5].toInt() and 0xFF
        val size = syncSafe(bytes, 6)
        var total = 10 + size
        if (major == 4 && (flags and 0x10) != 0) total += 10
        if (total > bytes.size) return null
        return Id3v2Header(major, flags, size, total)
    }

    fun readId3(bytes: ByteArray): TagReadback? {
        val header = id3Header(bytes) ?: return null
        val tagEnd = minOf(bytes.size, 10 + header.tagSize)
        var pos = 10
        // 扩展头
        if (header.flags and 0x40 != 0 && pos + 4 <= tagEnd) {
            val extSize = if (header.major == 4) syncSafe(bytes, pos) else readInt32(bytes, pos) + 4
            if (extSize > 0 && pos + extSize <= tagEnd) pos += extSize
        }
        var title: String? = null
        var album: String? = null
        var albumArtist: String? = null
        val tpe1Frames = ArrayList<String>()
        var lyrics: String? = null
        val pictures = ArrayList<TagPicture>()
        var guard = 0
        while (pos + (if (header.major == 2) 6 else 10) <= tagEnd && guard++ < 20000) {
            if (bytes[pos].toInt() == 0) break
            val idLen = if (header.major == 2) 3 else 4
            val frameId = ascii(bytes, pos, idLen)
            val headerLen = if (header.major == 2) 6 else 10
            val frameSize = when (header.major) {
                2 -> ((bytes[pos + 3].toInt() and 0xFF) shl 16) or ((bytes[pos + 4].toInt() and 0xFF) shl 8) or (bytes[pos + 5].toInt() and 0xFF)
                3 -> readInt32(bytes, pos + 4)
                else -> syncSafe(bytes, pos + 4)
            }
            val dataStart = pos + headerLen
            if (frameSize <= 0 || dataStart + frameSize > tagEnd) break
            val dataEnd = dataStart + frameSize
            when (frameId) {
                "TIT2" -> if (title == null) title = decodeTextFrame(bytes, dataStart, dataEnd)
                "TALB" -> if (album == null) album = decodeTextFrame(bytes, dataStart, dataEnd)
                "TPE2" -> if (albumArtist == null) albumArtist = decodeTextFrame(bytes, dataStart, dataEnd)
                "TPE1" -> tpe1Frames.add(decodeTextFrame(bytes, dataStart, dataEnd))
                "USLT" -> if (lyrics == null) lyrics = decodeUslt(bytes, dataStart, dataEnd)
                "APIC" -> parseApic(bytes, dataStart, dataEnd)?.let { pictures.add(it) }
                "PIC" -> if (header.major == 2) parsePic22(bytes, dataStart, dataEnd)?.let { pictures.add(it) }
            }
            pos = dataEnd
        }
        val artists = tpe1Frames.flatMap { splitArtistField(it) }.filter { it.isNotBlank() }
        return TagReadback(
            container = AudioContainer.MP3,
            title = title?.takeIf { it.isNotBlank() },
            album = album?.takeIf { it.isNotBlank() },
            albumArtist = albumArtist?.takeIf { it.isNotBlank() },
            artists = artists,
            artistEntryTexts = tpe1Frames,
            lyrics = lyrics?.takeIf { it.isNotBlank() },
            pictures = pictures,
        )
    }

    // ------------------------------------------------------------ FLAC

    fun readFlac(bytes: ByteArray): TagReadback? {
        if (bytes.size < 8 || !matchesAscii(bytes, 0, "fLaC")) return null
        var pos = 4
        var title: String? = null
        var album: String? = null
        var albumArtist: String? = null
        val artists = ArrayList<String>()
        var lyrics: String? = null
        val pictures = ArrayList<TagPicture>()
        var last = false
        var guard = 0
        while (pos + 4 <= bytes.size && guard++ < 4096) {
            val headerByte = bytes[pos].toInt() and 0xFF
            last = (headerByte and 0x80) != 0
            val type = headerByte and 0x7F
            val length = ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
                (bytes[pos + 3].toInt() and 0xFF)
            val dataStart = pos + 4
            val dataEnd = dataStart + length
            if (dataEnd > bytes.size) return null
            when (type) {
                4 -> parseVorbisComment(bytes, dataStart, dataEnd).forEach { (key, value) ->
                    when (key.uppercase()) {
                        "TITLE" -> if (title == null) title = value
                        "ALBUM" -> if (album == null) album = value
                        "ALBUMARTIST", "ALBUM ARTIST" -> if (albumArtist == null) albumArtist = value
                        "ARTIST" -> artists.add(value)
                        "LYRICS", "UNSYNCEDLYRICS" -> if (lyrics == null) lyrics = value
                        "METADATA_BLOCK_PICTURE" -> Base64Codec.decode(value)?.let { parsePictureBlock(it) }?.let { pictures.add(it) }
                    }
                }
                6 -> parsePictureBlock(bytes, dataStart, dataEnd)?.let { pictures.add(it) }
            }
            pos = dataEnd
            if (last) break
        }
        if (!last) return null
        return TagReadback(
            container = AudioContainer.FLAC,
            title = title?.takeIf { it.isNotBlank() },
            album = album?.takeIf { it.isNotBlank() },
            albumArtist = albumArtist?.takeIf { it.isNotBlank() },
            artists = artists.filter { it.isNotBlank() },
            artistEntryTexts = artists.filter { it.isNotBlank() },
            lyrics = lyrics?.takeIf { it.isNotBlank() },
            pictures = pictures,
        )
    }

    private fun parseVorbisComment(bytes: ByteArray, start: Int, end: Int): List<Pair<String, String>> {
        var pos = start
        if (pos + 4 > end) return emptyList()
        val vendorLen = readLe32(bytes, pos)
        pos += 4
        if (vendorLen < 0 || pos + vendorLen + 4 > end) return emptyList()
        pos += vendorLen
        val count = readLe32(bytes, pos)
        pos += 4
        if (count < 0 || count > 100_000) return emptyList()
        val out = ArrayList<Pair<String, String>>(count)
        repeat(count) {
            if (pos + 4 > end) return out
            val len = readLe32(bytes, pos)
            pos += 4
            if (len < 0 || pos + len > end) return out
            val text = bytes.decodeToString(pos, pos + len)
            pos += len
            val eq = text.indexOf('=')
            if (eq > 0) out.add(text.substring(0, eq) to text.substring(eq + 1))
        }
        return out
    }

    // ------------------------------------------------------------ PICTURE block

    /** PICTURE 块（FLAC type 6 与 METADATA_BLOCK_PICTURE base64 内容同构，不带块头）。 */
    fun parsePictureBlock(bytes: ByteArray): TagPicture? = parsePictureBlock(bytes, 0, bytes.size)

    private fun parsePictureBlock(bytes: ByteArray, start: Int, end: Int): TagPicture? {
        var pos = start
        if (pos + 8 > end) return null
        val type = readBe32(bytes, pos)
        val mimeLen = readBe32(bytes, pos + 4)
        pos += 8
        if (mimeLen < 0 || pos + mimeLen + 4 > end) return null
        val mime = bytes.decodeToString(pos, pos + mimeLen)
        pos += mimeLen
        val descLen = readBe32(bytes, pos)
        pos += 4
        if (descLen < 0 || pos + descLen + 20 > end) return null
        pos += descLen
        pos += 16 // width, height, depth, colors
        val dataLen = readBe32(bytes, pos)
        pos += 4
        if (dataLen < 0 || pos + dataLen > end) return null
        return TagPicture(type, mime, bytes.copyOfRange(pos, pos + dataLen))
    }

    fun buildPictureBlock(pictureType: Int, mimeType: String, description: String, data: ByteArray): ByteArray {
        val mime = mimeType.encodeToByteArray()
        val desc = description.encodeToByteArray()
        val out = ByteArray(4 + 4 + mime.size + 4 + desc.size + 16 + 4 + data.size)
        var p = 0
        fun putBe32(v: Int) {
            out[p++] = (v ushr 24).toByte()
            out[p++] = (v ushr 16).toByte()
            out[p++] = (v ushr 8).toByte()
            out[p++] = v.toByte()
        }
        putBe32(pictureType)
        putBe32(mime.size)
        mime.copyInto(out, p); p += mime.size
        putBe32(desc.size)
        desc.copyInto(out, p); p += desc.size
        repeat(16) { out[p++] = 0 }
        putBe32(data.size)
        data.copyInto(out, p)
        return out
    }

    // ------------------------------------------------------------ Fingerprint

    fun fingerprint(bytes: ByteArray): AudioFingerprint? {
        val parsed = AudioValidator.parse(bytes) ?: return null
        if (parsed.audioEnd <= parsed.audioOffset || parsed.audioEnd > bytes.size) return null
        return AudioFingerprint(
            container = parsed.container,
            audioStart = parsed.audioOffset,
            audioEnd = parsed.audioEnd,
            audioSha256 = AudioValidator.sha256Hex(bytes, parsed.audioOffset, parsed.audioEnd),
            streamInfoDigest = parsed.flacInfo?.rawDigest,
            sizeBytes = bytes.size,
        )
    }

    // ------------------------------------------------------------ text decoding

    fun decodeTextFrame(bytes: ByteArray, start: Int, end: Int): String {
        if (start >= end) return ""
        val enc = bytes[start].toInt() and 0xFF
        val text = decodeEncoded(bytes, start + 1, end, enc)
        return text.split('\u0000').map { it.trim() }.filter { it.isNotEmpty() }.joinToString("/")
    }

    private fun decodeUslt(bytes: ByteArray, start: Int, end: Int): String? {
        if (start + 4 > end) return null
        val enc = bytes[start].toInt() and 0xFF
        val textStart = skipEncodedTerminated(bytes, start + 4, end, enc)
        if (textStart >= end) return null
        return decodeEncoded(bytes, textStart, end, enc).trim('\u0000').trim()
    }

    private fun parseApic(bytes: ByteArray, start: Int, end: Int): TagPicture? {
        if (start >= end) return null
        val enc = bytes[start].toInt() and 0xFF
        var pos = start + 1
        val mimeEnd = indexOfZero(bytes, pos, end)
        if (mimeEnd < 0) return null
        val mime = ascii(bytes, pos, mimeEnd - pos)
        pos = mimeEnd + 1
        if (pos >= end) return null
        val picType = bytes[pos].toInt() and 0xFF
        pos += 1
        pos = skipEncodedTerminated(bytes, pos, end, enc)
        if (pos > end) return null
        return TagPicture(picType, mime, bytes.copyOfRange(pos, end))
    }

    private fun parsePic22(bytes: ByteArray, start: Int, end: Int): TagPicture? {
        if (start + 5 > end) return null
        val enc = bytes[start].toInt() and 0xFF
        val format = ascii(bytes, start + 1, 3)
        var pos = start + 4
        val picType = bytes[pos].toInt() and 0xFF
        pos += 1
        pos = skipEncodedTerminated(bytes, pos, end, enc)
        val mime = if (format.equals("JPG", true)) "image/jpeg" else "image/png"
        return TagPicture(picType, mime, bytes.copyOfRange(pos, end))
    }

    private fun skipEncodedTerminated(bytes: ByteArray, start: Int, end: Int, enc: Int): Int {
        if (enc == 1 || enc == 2) {
            var i = start
            while (i + 1 < end) {
                if (bytes[i].toInt() == 0 && bytes[i + 1].toInt() == 0) return i + 2
                i += 2
            }
            return end
        }
        var i = start
        while (i < end) {
            if (bytes[i].toInt() == 0) return i + 1
            i++
        }
        return end
    }

    fun decodeEncoded(bytes: ByteArray, start: Int, end: Int, enc: Int): String {
        if (start >= end) return ""
        return when (enc) {
            0 -> String(bytes, start, end - start, Charsets.ISO_8859_1)
            3 -> bytes.decodeToString(start, end)
            1 -> {
                if (end - start >= 2) {
                    val b0 = bytes[start].toInt() and 0xFF
                    val b1 = bytes[start + 1].toInt() and 0xFF
                    when {
                        b0 == 0xFE && b1 == 0xFF -> decodeUtf16(bytes, start + 2, end, bigEndian = true)
                        b0 == 0xFF && b1 == 0xFE -> decodeUtf16(bytes, start + 2, end, bigEndian = false)
                        else -> decodeUtf16(bytes, start, end, bigEndian = true)
                    }
                } else String(bytes, start, end - start, Charsets.ISO_8859_1)
            }
            2 -> decodeUtf16(bytes, start, end, bigEndian = true)
            else -> bytes.decodeToString(start, end)
        }
    }

    private fun decodeUtf16(bytes: ByteArray, start: Int, end: Int, bigEndian: Boolean): String {
        val count = (end - start) / 2
        val chars = CharArray(count)
        var p = start
        for (i in 0 until count) {
            val b0 = bytes[p].toInt() and 0xFF
            val b1 = bytes[p + 1].toInt() and 0xFF
            val unit = if (bigEndian) (b0 shl 8) or b1 else (b1 shl 8) or b0
            chars[i] = unit.toChar()
            p += 2
        }
        // 去掉终止 NUL 与 BOM
        var len = chars.size
        while (len > 0 && (chars[len - 1] == '\u0000' || chars[len - 1] == '\uFEFF')) len--
        return chars.concatToString(0, len)
    }

    // ------------------------------------------------------------ helpers

    fun splitArtistField(field: String, separator: String = "/"): List<String> =
        field.split(separator).map { it.trim() }.filter { it.isNotEmpty() }

    fun matchesAscii(bytes: ByteArray, offset: Int, text: String): Boolean {
        if (offset < 0 || offset + text.length > bytes.size) return false
        for (i in text.indices) {
            if (bytes[offset + i].toInt() and 0xFF != text[i].code) return false
        }
        return true
    }

    fun ascii(bytes: ByteArray, offset: Int, length: Int): String {
        val chars = CharArray(length)
        for (i in 0 until length) chars[i] = (bytes[offset + i].toInt() and 0xFF).toChar()
        return chars.concatToString()
    }

    private fun indexOfZero(bytes: ByteArray, start: Int, end: Int): Int {
        var i = start
        while (i < end) {
            if (bytes[i].toInt() == 0) return i
            i++
        }
        return -1
    }

    fun syncSafe(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0x7F) shl 21) or
            ((bytes[offset + 1].toInt() and 0x7F) shl 14) or
            ((bytes[offset + 2].toInt() and 0x7F) shl 7) or
            (bytes[offset + 3].toInt() and 0x7F)

    fun readInt32(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun readBe32(bytes: ByteArray, offset: Int): Int = readInt32(bytes, offset)

    private fun readLe32(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}
