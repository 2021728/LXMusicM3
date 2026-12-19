package app.lxmusic.data.script

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 两端共用的 OkHttp 出站实现（P0 的 __lxRequest 实际网络执行）。
 * 不挂 Cookie 拦截器、不自动注入任何凭据；UA 由入口统一覆盖。
 */
class OkHttpHostHttpEngine(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build(),
) : HostHttpEngine {
    override suspend fun execute(request: HostHttpRequest): HostHttpResponse {
        val builder = Request.Builder().url(request.url)
        var hasUserAgent = false
        request.headers.forEach { (key, value) ->
            if (key.isNotBlank()) {
                if (key.equals("User-Agent", ignoreCase = true)) hasUserAgent = true
                runCatching { builder.header(key, value) }
            }
        }
        if (!hasUserAgent) builder.header("User-Agent", LxHttpDefaults.USER_AGENT)

        val method = request.method.uppercase()
        val body = request.body?.toRequestBody(request.contentType?.toMediaTypeOrNull())
            ?: if (method in METHODS_REQUIRING_BODY) ByteArray(0).toRequestBody(null) else null
        builder.method(method, body)

        val call = client.newCall(builder.build())
        call.timeout().timeout(request.timeoutMs.coerceIn(1000, 60_000), TimeUnit.MILLISECONDS)

        val response = suspendCancellableCoroutine<Response> { cont ->
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!cont.isCancelled) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isCancelled) {
                        runCatching { response.close() }
                    } else {
                        cont.resume(response)
                    }
                }
            })
        }
        return response.use { resp ->
            val bytes = withContext(Dispatchers.IO) {
                val source = resp.body.source()
                val buffer = Buffer()
                var total = 0L
                while (true) {
                    val read = source.read(buffer, 8192)
                    if (read == -1L) break
                    total += read
                    if (total > MAX_RESPONSE_BYTES) {
                        throw HostHttpException("RESPONSE_TOO_LARGE: 响应超过 16MB 上限", "RESPONSE_TOO_LARGE")
                    }
                }
                buffer.readByteArray()
            }
            HostHttpResponse(
                statusCode = resp.code,
                statusMessage = resp.message,
                headers = resp.headers.toMultimap(),
                raw = bytes,
            )
        }
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 16L * 1024 * 1024
        val METHODS_REQUIRING_BODY = setOf("POST", "PUT", "PATCH", "PROPPATCH", "REPORT")
    }
}
