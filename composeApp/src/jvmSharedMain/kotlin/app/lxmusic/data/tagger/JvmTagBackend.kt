package app.lxmusic.data.tagger

import app.lxmusic.data.download.AudioContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.flac.FlacTag
import org.jaudiotagger.tag.id3.AbstractID3v2Tag
import org.jaudiotagger.tag.id3.ID3v23Tag
import org.jaudiotagger.tag.id3.ID3v24Tag
import org.jaudiotagger.tag.vorbiscomment.VorbisCommentTag
import java.io.File
import java.io.RandomAccessFile
import java.util.logging.Level
import java.util.logging.Logger

class JaudiotaggerTagBackend : TagBackend {

    init {
        runCatching { Logger.getLogger("org.jaudiotagger").level = Level.OFF }
    }

    override suspend fun write(file: Path, payload: TagPayload, mp3Separator: String, writeLyrics: Boolean) =
        withContext(Dispatchers.IO) {
            when (detectContainer(file.toFile())) {
                AudioContainer.MP3 -> writeMp3(file.toFile(), payload, mp3Separator, writeLyrics)
                AudioContainer.FLAC -> writeFlac(file.toFile(), payload, writeLyrics)
                null -> throw IllegalStateException("无法识别的音频容器，拒绝写标签")
            }
        }

    override suspend fun readBack(file: Path, mp3Separator: String): TagReadback = withContext(Dispatchers.IO) {
        val javaFile = file.toFile()
        val container = detectContainer(javaFile) ?: throw IllegalStateException("无法识别的音频容器")
        val audioFile = AudioFileIO.read(javaFile)
        when (container) {
            AudioContainer.MP3 -> {
                val tag = audioFile.tag as? AbstractID3v2Tag
                    ?: throw IllegalStateException("jaudiotagger 未读到 ID3v2 标签")
                val rawEntries = tag.getFields(FieldKey.ARTIST).mapNotNull { field ->
                    (field as? org.jaudiotagger.tag.TagTextField)?.content
                        ?: runCatching { field.toString() }.getOrNull()
                }
                TagReadback(
                    container = container,
                    title = runCatching { tag.getFirst(FieldKey.TITLE) }.getOrNull(),
                    album = runCatching { tag.getFirst(FieldKey.ALBUM) }.getOrNull(),
                    albumArtist = runCatching { tag.getFirst(FieldKey.ALBUM_ARTIST) }.getOrNull(),
                    artists = rawEntries.flatMap { TagFormat.splitArtistField(it, mp3Separator) },
                    artistEntryTexts = rawEntries,
                    lyrics = runCatching { tag.getFirst(FieldKey.LYRICS) }.getOrNull(),
                    pictures = emptyList(),
                )
            }
            AudioContainer.FLAC -> {
                val flacTag = audioFile.tag as? FlacTag
                    ?: throw IllegalStateException("jaudiotagger 未读到 FLAC 标签")
                val vc = flacTag.vorbisCommentTag
                val artistEntries = runCatching { vc.getAll(FieldKey.ARTIST) }.getOrNull()
                    ?: vc.getFields("ARTIST").let { list ->
                        list.mapNotNull { (it as? org.jaudiotagger.tag.TagTextField)?.content }
                    }
                TagReadback(
                    container = container,
                    title = runCatching { vc.getFirst(FieldKey.TITLE) }.getOrNull(),
                    album = runCatching { vc.getFirst(FieldKey.ALBUM) }.getOrNull(),
                    albumArtist = runCatching { vc.getFirst(FieldKey.ALBUM_ARTIST) }.getOrNull(),
                    artists = artistEntries.filter { it.isNotBlank() },
                    artistEntryTexts = artistEntries.filter { it.isNotBlank() },
                    lyrics = runCatching { vc.getFirst(FieldKey.LYRICS) }.getOrNull(),
                    pictures = emptyList(),
                )
            }
        }
    }

    private fun writeMp3(file: File, payload: TagPayload, separator: String, writeLyrics: Boolean) {
        val audioFile = AudioFileIO.read(file)
        val keepV24 = audioFile.tag is ID3v24Tag
        val tag: AbstractID3v2Tag = if (keepV24) ID3v24Tag() else ID3v23Tag()
        tag.setField(FieldKey.TITLE, payload.title)
        val joinedArtists = payload.artists.filter { it.isNotBlank() }.joinToString(separator)
        if (joinedArtists.isNotBlank()) tag.setField(FieldKey.ARTIST, joinedArtists)
        if (payload.album.isNotBlank()) tag.setField(FieldKey.ALBUM, payload.album)
        payload.albumArtist?.takeIf { it.isNotBlank() }?.let { tag.setField(FieldKey.ALBUM_ARTIST, it) }
        if (writeLyrics && !payload.lyrics.isNullOrBlank()) {
            tag.setField(FieldKey.LYRICS, payload.lyrics)
        }
        audioFile.tag = tag
        AudioFileIO.write(audioFile)
        // 封面由自写字节注入（APIC，type 3）；不调用 jaudiotagger ArtworkFactory（避免 javax.imageio 依赖）
        payload.cover?.let { Id3CoverInjector.inject(file, it, keepV24) }
    }

    private fun writeFlac(file: File, payload: TagPayload, writeLyrics: Boolean) {
        val audioFile = AudioFileIO.read(file)
        val vc = VorbisCommentTag()
        runCatching { vc.vendor = "LXMusicM3" }
        vc.addField("TITLE", payload.title)
        payload.artists.filter { it.isNotBlank() }.forEach { artist ->
            // 多艺术家：重复的 ARTIST 字段，每个艺术家一条
            vc.addField("ARTIST", artist)
        }
        if (payload.album.isNotBlank()) vc.addField("ALBUM", payload.album)
        payload.albumArtist?.takeIf { it.isNotBlank() }?.let { vc.addField("ALBUMARTIST", it) }
        if (writeLyrics && !payload.lyrics.isNullOrBlank()) vc.addField("LYRICS", payload.lyrics)
        payload.cover?.let { cover ->
            val block = TagFormat.buildPictureBlock(3, cover.mimeType, "", cover.bytes)
            vc.addField("METADATA_BLOCK_PICTURE", Base64Codec.encode(block))
        }
        audioFile.tag = FlacTag(vc, emptyList())
        AudioFileIO.write(audioFile)
    }

    companion object {
        fun detectContainer(file: File): AudioContainer? {
            return runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    val buf = ByteArray(4)
                    if (raf.read(buf) < 4) return@use null
                    when {
                        buf[0] == 'f'.code.toByte() && buf[1] == 'L'.code.toByte() && buf[2] == 'a'.code.toByte() && buf[3] == 'C'.code.toByte() -> AudioContainer.FLAC
                        buf[0] == 'I'.code.toByte() && buf[1] == 'D'.code.toByte() && buf[2] == '3'.code.toByte() -> AudioContainer.MP3
                        buf[0] == 0xFF.toByte() && (buf[1].toInt() and 0xE0) == 0xE0 -> AudioContainer.MP3
                        else -> null
                    }
                }
            }.getOrNull()
        }
    }
}

/**
 * 自写 ID3v2 APIC 注入器：
 * 在 jaudiotagger 写完文本标签后，重写 ID3v2 头并追加单个 APIC（FrontCover，type 3），
 * 清理旧 APIC，不依赖 javax.imageio；v2.3 帧长用普通大端 int32，v2.4 用 syncsafe。
 */
object Id3CoverInjector {
    fun inject(file: File, cover: CoverArt, v24: Boolean) {
        val bytes = file.readBytes()
        val header = TagFormat.id3Header(bytes)
            ?: throw IllegalStateException("写标签后缺少 ID3v2 头，无法注入封面")
        val major = if (v24) 4 else 3
        val tagEnd = 10 + header.tagSize
        if (tagEnd > bytes.size) throw IllegalStateException("ID3v2 声明长度超过文件大小")
        val frames = ArrayList<ByteArray>()
        var pos = 10 + extHeaderSize(bytes, header)
        while (pos + 10 <= tagEnd) {
            if (bytes[pos].toInt() == 0) break
            val id = TagFormat.ascii(bytes, pos, 4)
            val size = if (header.major == 4) TagFormat.syncSafe(bytes, pos + 4) else TagFormat.readInt32(bytes, pos + 4)
            if (size <= 0 || pos + 10 + size > tagEnd) break
            if (id != "APIC") {
                frames.add(bytes.copyOfRange(pos, pos + 10 + size))
            }
            pos += 10 + size
        }
        val mime = cover.mimeType.encodeToByteArray()
        val bodySize = 1 + mime.size + 1 + 1 + 1 + cover.bytes.size
        val apic = ByteArray(10 + bodySize)
        var p = 0
        fun putAscii(s: String) {
            s.forEach { apic[p++] = it.code.toByte() }
        }
        putAscii("APIC")
        if (major == 4) {
            val sync = intArrayOf((bodySize shr 21) and 0x7F, (bodySize shr 14) and 0x7F, (bodySize shr 7) and 0x7F, bodySize and 0x7F)
            sync.forEach { apic[p++] = it.toByte() }
        } else {
            apic[p++] = (bodySize ushr 24).toByte()
            apic[p++] = (bodySize ushr 16).toByte()
            apic[p++] = (bodySize ushr 8).toByte()
            apic[p++] = bodySize.toByte()
        }
        apic[p++] = 0
        apic[p++] = 0
        apic[p++] = 0x00 // ISO-8859-1
        mime.copyInto(apic, p); p += mime.size
        apic[p++] = 0x00
        apic[p++] = 0x03 // FrontCover
        apic[p++] = 0x00 // empty description terminator
        cover.bytes.copyInto(apic, p)

        val totalBody = frames.sumOf { it.size } + apic.size
        val out = ByteArray(10 + totalBody + (bytes.size - tagEnd))
        var o = 0
        out[o++] = 'I'.code.toByte()
        out[o++] = 'D'.code.toByte()
        out[o++] = '3'.code.toByte()
        out[o++] = major.toByte()
        out[o++] = 0
        out[o++] = 0
        out[o++] = ((totalBody shr 21) and 0x7F).toByte()
        out[o++] = ((totalBody shr 14) and 0x7F).toByte()
        out[o++] = ((totalBody shr 7) and 0x7F).toByte()
        out[o++] = (totalBody and 0x7F).toByte()
        frames.forEach { it.copyInto(out, o); o += it.size }
        apic.copyInto(out, o); o += apic.size
        bytes.copyInto(out, o, tagEnd, bytes.size)
        // 原地覆盖（调用方在临时副本上操作，失败不会影响原始下载文件）
        val tmp = File(file.parentFile, file.name + ".cover.tmp")
        tmp.writeBytes(out)
        if (!tmp.renameTo(file)) {
            file.writeBytes(out)
            tmp.delete()
        }
    }

    private fun extHeaderSize(bytes: ByteArray, header: Id3v2Header): Int {
        if (header.flags and 0x40 == 0) return 0
        return if (header.major == 4) TagFormat.syncSafe(bytes, 10) else TagFormat.readInt32(bytes, 10) + 4
    }
}
