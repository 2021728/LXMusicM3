package app.lxmusic.data.script

import app.lxmusic.domain.LxQuality
import app.lxmusic.domain.LxScriptMetadata
import app.lxmusic.domain.SourceLimitConfig
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class P0RuntimeTest {
    private class RecordingHttpEngine(
        private val responder: (HostHttpRequest) -> HostHttpResponse,
    ) : HostHttpEngine {
        val requests: MutableList<HostHttpRequest> = Collections.synchronizedList(mutableListOf())
        override suspend fun execute(request: HostHttpRequest): HostHttpResponse {
            requests += request
            return responder(request)
        }
    }

    private fun jsonResponse(body: String, status: Int = 200): HostHttpResponse = HostHttpResponse(
        statusCode = status,
        statusMessage = "OK",
        headers = mapOf("Content-Type" to listOf("application/json")),
        raw = body.toByteArray(Charsets.UTF_8),
    )

    private val testScript = """
        /**
         * @name 测试音源
         * @description 用于 P0 契约测试
         * @version 1.2.3
         * @author tester
         */
        const { EVENT_NAMES, on, send, request } = globalThis.lx;
        send(EVENT_NAMES.inited, {
          openDevTools: false,
          sources: {
            wy: { name: '网易云测试', type: 'music', actions: ['musicUrl'], qualitys: ['128k', '320k', 'flac', 'flac24bit', 'hires'] }
          }
        });
        on(EVENT_NAMES.request, function (payload) {
          if (payload.action !== 'musicUrl') return Promise.reject(new Error('unsupported action'));
          return new Promise(function (resolve, reject) {
            var url = 'https://api.example.test/song/' + payload.info.musicInfo.songmid +
              '?media=' + payload.info.musicInfo.strMediaMid + '&q=' + payload.info.type;
            request(url, { method: 'GET', headers: { 'X-Test': 'ok', 'User-Agent': 'spoofed-agent' } }, function (err, resp) {
              if (err) return reject(err);
              resolve('https://cdn.example.test/audio/' + resp.body.id + '.flac?q=' + payload.info.type);
            });
          });
        });
    """.trimIndent()

    @Test
    fun loadsScriptParsesInitedAndResolvesMusicUrl() = runBlocking {
        val rateLimits = RateLimitService()
        val engine = RecordingHttpEngine { jsonResponse("""{"id":"abc123"}""") }
        val runtime = QuickJsScriptRuntime("script-1", rateLimits, engine)
        val metadata = ScriptMetadataParser.parse(testScript, "test.js")
        assertEquals("测试音源", metadata.name)
        assertEquals("1.2.3", metadata.version)

        val start = runtime.start(testScript, metadata)
        assertTrue(start.isSuccess, "start failed: ${start.exceptionOrNull()?.message}")
        val inited = start.getOrThrow()
        val wy = inited.sources["wy"]
        assertNotNull(wy)
        assertEquals("网易云测试", wy.name)
        assertEquals(listOf("128k", "320k", "flac", "flac24bit", "hires"), wy.qualitys)
        assertEquals(setOf(LxQuality.Q128, LxQuality.Q320, LxQuality.FLAC, LxQuality.FLAC24), wy.supportedQualities)
        assertEquals(setOf("hires"), wy.unknownQualities)

        val musicInfo = Json.parseToJsonElement(
            """{"songmid":"001234","strMediaMid":"media-9","name":"测试歌曲","id":347230}""",
        )
        val resolved = runtime.resolveMusicUrl("wy", LxQuality.FLAC24, musicInfo, 10_000)
        assertTrue(resolved.isSuccess, "resolve failed: ${resolved.exceptionOrNull()?.message}")
        assertEquals("https://cdn.example.test/audio/abc123.flac?q=flac24bit", resolved.getOrThrow())

        assertEquals(1, engine.requests.size)
        val req = engine.requests.first()
        assertEquals("https://api.example.test/song/001234?media=media-9&q=flac24bit", req.url)
        assertEquals(LxHttpDefaults.USER_AGENT, req.headers["User-Agent"])
        assertEquals("ok", req.headers["X-Test"])
        assertFalse(req.headers.keys.any { it.equals("Cookie", ignoreCase = true) })

        // 同一次音乐查询结束后，不应保留第二个待处理请求
        assertTrue(engine.requests.size == 1)
        runtime.close()
    }

    @Test
    fun sandboxDoesNotExposeHostBindingsOrNodeGlobals() = runBlocking {
        val script = """
            const names = ['__lxHostContext','__lxHostSend','__lxHostLog','__lxHostRequestStart',
              '__lxHostRequestCancel','__lxHostScheduleTimer','__lxHostCancelTimer','__lxHostInvokeResult',
              '__lxHostMd5','__lxHostRandomBytes','__lxHostAesEncrypt','__lxHostRsaEncrypt','__lxHostInflate','__lxHostDeflate'];
            const leaked = [];
            for (const n of names) {
              try { if (typeof globalThis[n] !== 'undefined') leaked.push(n); } catch (e) { leaked.push('err:' + n); }
            }
            try { if (typeof require !== 'undefined') leaked.push('require'); } catch (e) {}
            try { if (typeof process !== 'undefined') leaked.push('process'); } catch (e) {}
            try {
              const own = Object.getOwnPropertyNames(globalThis).filter(function (k) { return k.indexOf('__lxHost') === 0; });
              for (const k of own) leaked.push('own:' + k);
            } catch (e) { leaked.push('own-error'); }
            globalThis.lx.send('inited', {
              sources: { wy: { name: leaked.length ? leaked.join(',') : 'safe', type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } }
            });
        """.trimIndent()
        val engine = RecordingHttpEngine { jsonResponse("{}") }
        val runtime = QuickJsScriptRuntime("sandbox-1", RateLimitService(), engine, initedTimeoutMs = 3000)
        val started = runtime.start(script, LxScriptMetadata(name = "sandbox"))
        assertTrue(started.isSuccess, "start failed: ${started.exceptionOrNull()?.message}")
        assertEquals("safe", started.getOrThrow().sources["wy"]?.name)
        runtime.close()
    }

    @Test
    fun rateLimitRejectsEleventhRequestAndUpdateTakesEffectImmediately() = runBlocking {
        val rateLimits = RateLimitService()
        rateLimits.setConfig(SourceLimitConfig("wy", maxCalls = 10, period = 60.seconds, burst = 10))
        val engine = RecordingHttpEngine { jsonResponse("""{"ok":true}""") }
        val script = """
            const { EVENT_NAMES, on, send, request } = globalThis.lx;
            send(EVENT_NAMES.inited, { sources: { wy: { name: '限流测试', type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } });
            const one = function (i) {
              return new Promise(function (resolve) {
                request('https://api.example.test/r/' + i, { method: 'GET' }, function (err) {
                  resolve(err ? (err.code || err.message) : 'OK');
                });
              });
            };
            on(EVENT_NAMES.request, async function () {
              let last = 'NONE';
              for (let i = 1; i <= 11; i++) last = await one(i);
              return 'https://cdn.example.test/result?last=' + encodeURIComponent(last);
            });
        """.trimIndent()
        val runtime = QuickJsScriptRuntime("rate-1", rateLimits, engine, initedTimeoutMs = 3000)
        val started = runtime.start(script, LxScriptMetadata(name = "rate"))
        assertTrue(started.isSuccess, "start failed: ${started.exceptionOrNull()?.message}")
        val info = Json.parseToJsonElement("""{"songmid":"x"}""")

        val first = runtime.resolveMusicUrl("wy", LxQuality.Q128, info, 10_000)
        assertTrue(first.isSuccess, "resolve failed: ${first.exceptionOrNull()?.message}")
        assertTrue(first.getOrThrow().contains("last=RATE_LIMITED"), "got ${first.getOrThrow()}")
        assertEquals(10, engine.requests.size)

        rateLimits.setConfig(SourceLimitConfig("wy", maxCalls = 20, period = 60.seconds, burst = 20))
        val second = runtime.resolveMusicUrl("wy", LxQuality.Q128, info, 10_000)
        assertTrue(second.isSuccess, "resolve2 failed: ${second.exceptionOrNull()?.message}")
        assertTrue(second.getOrThrow().contains("last=OK"), "got ${second.getOrThrow()}")
        assertEquals(21, engine.requests.size)
        runtime.close()
    }

    @Test
    fun timersAndBufferAndCryptoUtilitiesWork() = runBlocking {
        val script = """
            const { EVENT_NAMES, on, send } = globalThis.lx;
            const md5 = globalThis.lx.utils.crypto.md5('abc');
            const b64 = Buffer.from('洛雪').toString('base64');
            const decoded = Buffer.from(b64, 'base64').toString('utf8');
            const viaUtils = globalThis.lx.utils.buffer.bufToString(globalThis.lx.utils.buffer.from('abc', 'utf8'), 'hex');
            let intervalCount = 0;
            const interval = setInterval(function () { intervalCount++; if (intervalCount >= 2) clearInterval(interval); }, 10);
            send(EVENT_NAMES.inited, { sources: { wy: { name: md5 + '|' + b64 + '|' + decoded + '|' + viaUtils, type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } });
            on(EVENT_NAMES.request, function () {
              return new Promise(function (resolve) {
                let tries = 0;
                const check = function () {
                  if (intervalCount >= 2 || ++tries > 200) {
                    resolve('https://cdn.example.test/timeout?iv=' + intervalCount);
                  } else {
                    setTimeout(check, 5);
                  }
                };
                setTimeout(check, 5);
              });
            });
        """.trimIndent()
        val runtime = QuickJsScriptRuntime("utils-1", RateLimitService(), RecordingHttpEngine { jsonResponse("{}") }, initedTimeoutMs = 3000)
        val started = runtime.start(script, LxScriptMetadata(name = "utils"))
        assertTrue(started.isSuccess, "start failed: ${started.exceptionOrNull()?.message}")
        val name = started.getOrThrow().sources["wy"]?.name
        assertEquals("900150983cd24fb0d6963f7d28e17f72|5rSb6Zuq|洛雪|616263", name)
        val resolved = runtime.resolveMusicUrl("wy", LxQuality.Q128, Json.parseToJsonElement("{}"), 10_000)
        assertTrue(resolved.isSuccess, "resolve failed: ${resolved.exceptionOrNull()?.message}")
        val url = resolved.getOrThrow()
        assertTrue(url.contains("iv=2"), "timer result was $url")
        runtime.close()
    }

    @Test
    fun missingInitedTimesOutAndEmptySourcesFails() = runBlocking {
        val runtime = QuickJsScriptRuntime("timeout-1", RateLimitService(), RecordingHttpEngine { jsonResponse("{}") }, initedTimeoutMs = 250)
        val timedOut = runtime.start("const x = 1;", LxScriptMetadata(name = "no-init"))
        assertTrue(timedOut.isFailure)
        assertTrue(timedOut.exceptionOrNull()?.message?.contains("INITED_TIMEOUT") == true)
        runtime.close()

        val runtime2 = QuickJsScriptRuntime("empty-1", RateLimitService(), RecordingHttpEngine { jsonResponse("{}") }, initedTimeoutMs = 1500)
        val empty = runtime2.start(
            "globalThis.lx.send('inited', { sources: {} });",
            LxScriptMetadata(name = "empty"),
        )
        assertTrue(empty.isFailure)
        println("empty sources error: ${empty.exceptionOrNull()?.message}")
        runtime2.close()
    }
}
