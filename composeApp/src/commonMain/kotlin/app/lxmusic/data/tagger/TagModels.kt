package app.lxmusic.data.tagger

import app.lxmusic.data.download.AudioContainer
import okio.Path

data class CoverArt(
    val bytes: ByteArray,
    val mimeType: String,
) {
    override fun equals(other: Any?): Boolean =
        other is CoverArt && mimeType == other.mimeType && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = 31 * bytes.contentHashCode() + mimeType.hashCode()
}

data class TagPicture(
    val pictureType: Int,
    val mimeType: String,
    val data: ByteArray,
)

/** 希望写入文件的标签内容（由 Song + 元数据补充构造）。 */
data class TagPayload(
    val title: String,
    val artists: List<String>,
    val album: String,
    val albumArtist: String? = null,
    val lyrics: String? = null,
    val cover: CoverArt? = null,
) {
    /** 降级为「仅基础标签」：标题 + 艺术家 + 专辑（去掉歌词与封面）。 */
    fun basicOnly(): TagPayload = copy(lyrics = null, cover = null)

    override fun toString(): String =
        "TagPayload(title=$title, artists=$artists, album=$album, albumArtist=$albumArtist, lyrics=${lyrics?.length ?: 0} chars, cover=${cover?.bytes?.size ?: 0} bytes)"
}

/** 从标签中独立解析出的字段；用于纯 Kotlin L2 核验与 jaudiotagger L1 回读。 */
data class TagReadback(
    val container: AudioContainer,
    val title: String?,
    val album: String?,
    val albumArtist: String?,
    /** 每个逻辑 ARTIST 值（MP3 为单个 TPE1 按分隔符拆分；FLAC 为多条 ARTIST）。 */
    val artists: List<String>,
    /** 原始条数：MP3 为 TPE1 帧个数（必须为 1）；FLAC 为 ARTIST 注释条数。 */
    val artistEntryTexts: List<String>,
    val lyrics: String?,
    val pictures: List<TagPicture>,
)

/** 文本标签写入后端（jaudiotagger 高层只写文本字段；封面由自写字节注入/自写 VorbisComment 字段完成）。 */
interface TagBackend {
    suspend fun write(file: Path, payload: TagPayload, mp3Separator: String, writeLyrics: Boolean)
    suspend fun readBack(file: Path, mp3Separator: String): TagReadback
}

data class ExternalToolOutcome(
    val tool: String,
    val available: Boolean,
    val exitCode: Int? = null,
    val output: String? = null,
    val skippedReason: String? = null,
)

/** L3 外部工具钩子（Windows 上探测 metaflac / ffprobe；不可用时必须显式 skipped，不冒充通过）。 */
interface ExternalTagTools {
    suspend fun metaflacList(file: Path): ExternalToolOutcome
    suspend fun ffprobeFormat(file: Path): ExternalToolOutcome
}

data class AudioFingerprint(
    val container: AudioContainer,
    val audioStart: Int,
    val audioEnd: Int,
    val audioSha256: String,
    val streamInfoDigest: String?,
    val sizeBytes: Int,
)

data class VerificationCheck(
    val layer: String,
    val name: String,
    val passed: Boolean?,
    val skipped: Boolean = false,
    val detail: String = "",
)

data class VerificationReport(
    val passed: Boolean,
    val checks: List<VerificationCheck>,
) {
    fun summary(): String = buildString {
        val failed = checks.count { it.passed == false }
        val skipped = checks.count { it.skipped }
        val passedCount = checks.count { it.passed == true }
        append(if (passed) "核验通过" else "核验失败")
        append("（通过 $passedCount，失败 $failed，跳过 $skipped）")
        checks.filter { it.passed != true }.forEach { c ->
            append("\n- [${c.layer}] ${c.name}：").append(if (c.skipped) "跳过" else "失败")
            if (c.detail.isNotBlank()) append("（${c.detail}）")
        }
    }
}

object Base64Codec {
    private const val CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun encode(data: ByteArray): String {
        val out = StringBuilder((data.size + 2) / 3 * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xFF else 0
            out.append(CHARS[b0 ushr 2])
            out.append(CHARS[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            if (i + 1 < data.size) out.append(CHARS[((b1 and 0x0F) shl 2) or (b2 ushr 6)]) else out.append('=')
            if (i + 2 < data.size) out.append(CHARS[b2 and 0x3F]) else out.append('=')
            i += 3
        }
        return out.toString()
    }

    fun decode(text: String): ByteArray? {
        val clean = text.filterNot { it.isWhitespace() }
        if (clean.length % 4 == 1) return null
        val out = ArrayList<Byte>()
        var buffer = 0
        var bits = 0
        for (ch in clean) {
            if (ch == '=') break
            val v = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in 'a'..'z' -> ch - 'a' + 26
                in '0'..'9' -> ch - '0' + 52
                '+' -> 62
                '/' -> 63
                else -> return null
            }
            buffer = (buffer shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.add(((buffer ushr bits) and 0xFF).toByte())
            }
        }
        return out.toByteArray()
    }
}
