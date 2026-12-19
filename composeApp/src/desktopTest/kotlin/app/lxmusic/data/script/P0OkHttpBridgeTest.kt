package app.lxmusic.data.script

import app.lxmusic.domain.LxQuality
import app.lxmusic.domain.LxScriptMetadata
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class P0OkHttpBridgeTest {
    @Test
    fun okHttpBridgeSendsUnifiedUaWithoutCookieAndReturnsParsedBody() = runBlocking {
        val received = java.util.concurrent.atomic.AtomicReference<String>("")
        val receivedCookie = java.util.concurrent.atomic.AtomicReference<String>("")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/echo") { exchange ->
            val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            val ua = exchange.requestHeaders.getFirst("User-Agent").orEmpty()
            val cookie = exchange.requestHeaders.getFirst("Cookie")
            received.set(ua)
            receivedCookie.set(cookie ?: "NONE")
            val response = """{"ua":${JsonPrimitive(ua)},"cookie":${if (cookie == null) "null" else JsonPrimitive(cookie).toString()},"echo":${JsonPrimitive(body)}}"""
            val bytes = response.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            exchange.responseHeaders.add("X-Reply", "ok")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val port = server.address.port
        val runtime = QuickJsScriptRuntime(
            scriptId = "okhttp-1",
            rateLimits = RateLimitService(),
            httpEngine = OkHttpHostHttpEngine(),
            initedTimeoutMs = 3000,
        )
        val script = """
            const { EVENT_NAMES, on, send, request } = globalThis.lx;
            send(EVENT_NAMES.inited, { sources: { wy: { name: 'ok', type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } });
            on(EVENT_NAMES.request, function () {
              return new Promise(function (resolve, reject) {
                request('http://127.0.0.1:$port/echo', {
                  method: 'POST',
                  headers: { 'Content-Type': 'application/json', 'User-Agent': 'script-spoof', 'Cookie': 'script-cookie=1' },
                  body: JSON.stringify({ hello: 'world' })
                }, function (err, resp, body) {
                  if (err) return reject(err);
                  var u = resp.body.ua;
                  var c = resp.body.cookie;
                  var e = resp.body.echo;
                  var ct = resp.headers['content-type'] || '';
                  var xr = resp.headers['x-reply'] || '';
                  resolve('https://cdn.example.test/result?ua=' + encodeURIComponent(u) + '&cookie=' + encodeURIComponent(String(c)) + '&echo=' + encodeURIComponent(e) + '&ct=' + encodeURIComponent(ct) + '&xr=' + encodeURIComponent(xr));
                });
              });
            });
        """.trimIndent()
        try {
            val started = runtime.start(script, LxScriptMetadata(name = "okhttp"))
            assertTrue(started.isSuccess, "start failed: ${started.exceptionOrNull()?.message}")
            val resolved = runtime.resolveMusicUrl("wy", LxQuality.Q128, Json.parseToJsonElement("{}"), 10_000)
            assertTrue(resolved.isSuccess, "resolve failed: ${resolved.exceptionOrNull()?.message}")
            val url = resolved.getOrThrow()
            val query = URI(url).rawQuery
            val params = query.split("&").associate { it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), Charsets.UTF_8.name()) }
            assertEquals(LxHttpDefaults.USER_AGENT, received.get())
            assertEquals(LxHttpDefaults.USER_AGENT, params["ua"], "host must override UA from script")
            assertEquals("script-cookie=1", params["cookie"])
            assertEquals("script-cookie=1", receivedCookie.get(), "host must not strip or rewrite script's own Cookie header")
            assertEquals("""{"hello":"world"}""", params["echo"])
            assertTrue(params["ct"]?.startsWith("application/json") == true, "content-type=${params["ct"]}")
            assertEquals("ok", params["xr"])
        } finally {
            runtime.close()
            server.stop(0)
            (server.executor as? java.util.concurrent.ExecutorService)?.shutdownNow()
        }
    }
}
