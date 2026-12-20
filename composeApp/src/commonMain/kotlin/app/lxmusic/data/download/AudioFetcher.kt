package app.lxmusic.data.download

import app.lxmusic.data.tagger.CoverArt
import okio.Path

enum class FetchErrorKind { HTTP, NETWORK, TIMEOUT, NON_AUDIO, TOO_SMALL, PROTOCOL, CANCELLED }

class AudioFetchException(
    val kind: FetchErrorKind,
    message: String,
    val httpStatus: Int? = null,
    val contentType: String? = null,
    val host: String? = null,
) : Exception(message)

/**
 * 已通过预检的音频响应流（状态码/Content-Type/长度/文件头嗅探都合格）。
 * 实现必须保证：请求不带任何网易云 Cookie，UA 统一使用 LxHttpDefaults.USER_AGENT。
 * 若服务器接受 Range（206），[resumedFrom] 为复用的已有字节数，[saveTo] 会追加写入；
 * 若服务器忽略 Range 返回 200，[resumedFrom] 为 0 并从头覆盖写入。
 */
interface AudioTransfer {
    val statusCode: Int
    val contentType: String?

    /** 完整资源的总长度（续传时为 rangeStart + 剩余长度），未知为 null。 */
    val contentLength: Long?
    val host: String

    /** 本次复用的已有字节数（0 表示从头下载/服务器忽略 Range）。 */
    val resumedFrom: Long

    suspend fun saveTo(dest: Path, onProgress: (bytesWritten: Long, totalBytes: Long?) -> Unit): Long
    fun close()
}

interface AudioFetcher {
    /**
     * 建立连接并完成 URL 预检；失败抛 [AudioFetchException]。
     * rangeStart > 0 时会附带 `Range: bytes=rangeStart-` 请求断点续传。
     */
    suspend fun open(url: String, timeoutMs: Long = 60_000, rangeStart: Long = 0): AudioTransfer
}

fun interface CoverFetcher {
    suspend fun fetch(url: String): Result<CoverArt>
}

/**
 * 最终落盘导出（Android SAF 等）。桌面直接返回 null 表示本地文件即最终产物。
 * 返回非 null 字符串为导出后的展示位置（如 content URI）。
 */
interface OutputExporter {
    suspend fun export(localFile: Path, fileName: String, mimeType: String): Result<String?>
}

object NoopOutputExporter : OutputExporter {
    override suspend fun export(localFile: Path, fileName: String, mimeType: String): Result<String?> =
        Result.success(null)
}

/** 按设置调整网易云封面 URL 的尺寸参数（不本地缩放）。size=null 表示原图。 */
object CoverUrlSizer {
    fun apply(url: String, size: Int?): String {
        val base = url.substringBefore('?')
        return if (size == null || size <= 0) base else "$base?param=${size}y$size"
    }
}
