package app.lxmusic.fixtures

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.Closeable
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

data class RecordedRequest(
    val method: String,
    val path: String,
    val query: String?,
    val headers: Map<String, List<String>>,
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
}

/** 本地 HTTP 夹具：用于断言下载/封面/元数据请求头与降级链路（不访问外网）。 */
class LocalHttpServer(
    private val handler: (HttpExchange) -> Unit,
) : Closeable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    val port: Int get() = server.address.port

    init {
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { exchange ->
            requests.add(
                RecordedRequest(
                    method = exchange.requestMethod,
                    path = exchange.requestURI.path,
                    query = exchange.requestURI.query,
                    headers = exchange.requestHeaders.entries.associate { it.key to it.value.toList() },
                ),
            )
            try {
                handler(exchange)
            } catch (e: Throwable) {
                runCatching { exchange.sendResponseHeaders(500, -1) }
            } finally {
                runCatching { exchange.close() }
            }
        }
        server.start()
    }

    fun url(path: String, query: String? = null): String =
        "http://127.0.0.1:$port$path" + (query?.let { "?$it" } ?: "")

    override fun close() {
        server.stop(0)
    }
}

fun HttpExchange.respondBytes(
    bytes: ByteArray,
    status: Int = 200,
    contentType: String = "application/octet-stream",
    extraHeaders: Map<String, String> = emptyMap(),
) {
    responseHeaders.set("Content-Type", contentType)
    responseHeaders.set("Content-Length", bytes.size.toString())
    extraHeaders.forEach { (k, v) -> responseHeaders.set(k, v) }
    sendResponseHeaders(status, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}

fun HttpExchange.respondStatus(status: Int, contentType: String = "text/plain") {
    val body = "status $status".toByteArray()
    respondBytes(body, status, contentType)
}
