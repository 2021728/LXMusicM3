package app.lxmusic.data.download

import app.lxmusic.data.script.LxHttpDefaults
import app.lxmusic.data.tagger.CoverArt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import okio.Buffer
import okio.FileSystem
import okio.Path
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 音频下载 HTTP 客户端：独立 OkHttp 实例，不挂 CookieJar/认证拦截器，
 * 下载请求不带任何网易云 Cookie；每次请求统一 UA。
 */
class OkHttpAudioFetcher(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build(),
) : AudioFetcher {

    override suspend fun open(url: String, timeoutMs: Long): AudioTransfer {
        val parsedUrl = runCatching { url.toHttpUrlOrNull() }.getOrNull()
            ?: throw AudioFetchException(FetchErrorKind.PROTOCOL, "无效的音频 URL")
        if (parsedUrl.scheme != "http" && parsedUrl.scheme != "https") {
            throw AudioFetchException(FetchErrorKind.PROTOCOL, "不支持的 URL 协议：${parsedUrl.scheme}")
        }
        val request = Request.Builder()
            .url(parsedUrl)
            .header("User-Agent", LxHttpDefaults.USER_AGENT)
            .header("Accept", "*/*")
            .header("Accept-Encoding", "identity")
            .get()
            .build()
        val call = client.newCall(request)
        val response = try {
            withTimeout(timeoutMs.coerceIn(1000, 180_000)) { call.awaitResponse() }
        } catch (e: TimeoutCancellationException) {
            call.cancel()
            throw AudioFetchException(FetchErrorKind.TIMEOUT, "连接/响应超时（${timeoutMs}ms）")
        } catch (e: CancellationException) {
            call.cancel()
            throw e
        } catch (e: IOException) {
            throw e.toFetchError(host = parsedUrl.host)
        }

        val finalUrl = response.request.url
        val host = finalUrl.host
        val contentType = response.header("Content-Type")
        try {
            if (finalUrl.scheme != "http" && finalUrl.scheme != "https") {
                throw AudioFetchException(FetchErrorKind.PROTOCOL, "重定向到不支持的协议：${finalUrl.scheme}", host = host)
            }
            val code = response.code
            if (code !in 200..299) {
                throw AudioFetchException(
                    FetchErrorKind.HTTP,
                    "HTTP $code",
                    httpStatus = code,
                    contentType = contentType,
                    host = host,
                )
            }
            val ct = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            if (ct.isNotEmpty() && NON_AUDIO_CONTENT_TYPES.any { ct.contains(it) }) {
                throw AudioFetchException(
                    FetchErrorKind.NON_AUDIO,
                    "Content-Type 不是音频（$ct）",
                    httpStatus = code,
                    contentType = ct,
                    host = host,
                )
            }
            val body = response.body
            val contentLength = body.contentLength().takeIf { it >= 0 }
            if (contentLength != null && contentLength < AudioValidator.MIN_AUDIO_BYTES) {
                throw AudioFetchException(
                    FetchErrorKind.TOO_SMALL,
                    "Content-Length 过小（$contentLength 字节）",
                    httpStatus = code,
                    contentType = ct.ifEmpty { null },
                    host = host,
                )
            }
            val source = body.source()
            val head = runCatching {
                source.peek().readByteArray(minOf(256L, contentLength ?: 256L))
            }.getOrDefault(ByteArray(0))
            if (looksLikeTextDocument(head)) {
                throw AudioFetchException(
                    FetchErrorKind.NON_AUDIO,
                    "响应内容疑似 HTML/JSON 错误页",
                    httpStatus = code,
                    contentType = ct.ifEmpty { null },
                    host = host,
                )
            }
            return OkHttpAudioTransfer(response, code, ct.ifEmpty { null }, contentLength, host)
        } catch (e: Throwable) {
            runCatching { response.close() }
            throw e
        }
    }

    private fun looksLikeTextDocument(head: ByteArray): Boolean {
        if (head.isEmpty()) return false
        val prefix = head.copyOfRange(0, minOf(head.size, 128)).decodeToString().trimStart('\uFEFF', ' ', '\n', '\r', '\t').lowercase()
        if (prefix.isEmpty()) return false
        return prefix.startsWith("<!doctype") || prefix.startsWith("<html") || prefix.startsWith("{") || prefix.startsWith("[") ||
            prefix.contains("<body") || prefix.contains("<head")
    }

    private fun IOException.toFetchError(host: String?): AudioFetchException {
        val timeout = this is SocketTimeoutException ||
            (this is InterruptedIOException && (message?.contains("timeout", ignoreCase = true) == true || message?.contains("timed out", ignoreCase = true) == true))
        return AudioFetchException(
            if (timeout) FetchErrorKind.TIMEOUT else FetchErrorKind.NETWORK,
            "网络错误：${javaClass.simpleName}: ${message?.take(120).orEmpty()}",
            host = host,
        )
    }

    private companion object {
        val NON_AUDIO_CONTENT_TYPES = listOf("text/", "html", "json", "xml", "javascript")
    }
}

private class OkHttpAudioTransfer(
    private val response: Response,
    override val statusCode: Int,
    override val contentType: String?,
    override val contentLength: Long?,
    override val host: String,
) : AudioTransfer {
    override suspend fun saveTo(dest: Path, onProgress: (Long, Long?) -> Unit): Long {
        val fileSystem = FileSystem.SYSTEM
        val parent = dest.parent
        if (parent != null) fileSystem.createDirectories(parent)
        var written = 0L
        var lastReportBytes = 0L
        var lastReportMs = 0L
        try {
            withContext(Dispatchers.IO) {
                fileSystem.sink(dest).use { sink ->
                    val source = response.body.source()
                    val buffer = Buffer()
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = source.read(buffer, 64 * 1024)
                        if (read == -1L) break
                        sink.write(buffer, read)
                        written += read
                        val now = kotlin.time.TimeSource.Monotonic.markNow()
                        // 每 64KB 或每约 150ms 汇报一次（阈值判断简单可靠）
                        if (written - lastReportBytes >= 64 * 1024 || lastReportMs == 0L) {
                            onProgress(written, contentLength)
                            lastReportBytes = written
                            lastReportMs = 1
                        }
                    }
                    sink.flush()
                }
            }
        } catch (e: CancellationException) {
            runCatching { FileSystem.SYSTEM.delete(dest, mustExist = false) }
            throw e
        } catch (e: IOException) {
            val timeout = e is SocketTimeoutException || (e is InterruptedIOException && e.message?.contains("time", ignoreCase = true) == true)
            throw AudioFetchException(
                if (timeout) FetchErrorKind.TIMEOUT else FetchErrorKind.NETWORK,
                "下载流中断：${e.javaClass.simpleName}: ${e.message?.take(120).orEmpty()}",
                host = host,
            )
        }
        if (contentLength != null && written != contentLength) {
            throw AudioFetchException(FetchErrorKind.NETWORK, "下载不完整（$written / $contentLength 字节）", host = host)
        }
        onProgress(written, contentLength ?: written)
        return written
    }

    override fun close() {
        runCatching { response.close() }
    }
}

private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { runCatching { cancel() } }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (!cont.isCancelled) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (cont.isCancelled) runCatching { response.close() } else cont.resume(response)
        }
    })
}

/** 封面抓取：同样不带 Cookie、统一 UA；校验 JPEG/PNG 魔数与大小上限。 */
class OkHttpCoverFetcher(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build(),
    private val maxBytes: Long = 8L * 1024 * 1024,
) : CoverFetcher {
    override suspend fun fetch(url: String): Result<CoverArt> = runCatching {
        val parsed = url.toHttpUrlOrNull() ?: error("无效的封面 URL")
        if (parsed.scheme != "http" && parsed.scheme != "https") error("不支持的封面 URL 协议")
        val request = Request.Builder()
            .url(parsed)
            .header("User-Agent", LxHttpDefaults.USER_AGENT)
            .header("Accept", "image/*,*/*;q=0.8")
            .get()
            .build()
        val call = client.newCall(request)
        val response = withTimeout(30_000) { call.awaitResponse() }
        response.use { resp ->
            if (resp.code !in 200..299) error("封面请求 HTTP ${resp.code}")
            val declared = resp.body.contentLength()
            if (declared > maxBytes) error("封面过大（$declared 字节）")
            val bytes = withContext(Dispatchers.IO) {
                val source = resp.body.source()
                val out = Buffer()
                var total = 0L
                while (true) {
                    val read = source.read(out, 32 * 1024)
                    if (read == -1L) break
                    total += read
                    if (total > maxBytes) error("封面超过大小上限")
                }
                out.readByteArray()
            }
            if (bytes.size < 100) error("封面内容过小")
            val mime = when {
                bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() -> "image/jpeg"
                bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() &&
                    bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte() && bytes[6] == 0x1A.toByte() && bytes[7] == 0x0A.toByte() -> "image/png"
                else -> error("封面不是合法的 JPEG/PNG")
            }
            CoverArt(bytes, mime)
        }
    }
}
