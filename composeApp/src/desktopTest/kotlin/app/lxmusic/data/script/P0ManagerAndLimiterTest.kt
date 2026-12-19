package app.lxmusic.data.script

import app.lxmusic.domain.LxQuality
import app.lxmusic.domain.LxScriptMetadata
import app.lxmusic.domain.SourceLimitConfig
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okio.Path.Companion.toPath
import java.nio.file.Files
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

class P0ManagerAndLimiterTest {
    private class FakeHttpEngine(private val body: String = """{"ok":true}""") : HostHttpEngine {
        val requests: MutableList<HostHttpRequest> = Collections.synchronizedList(mutableListOf())
        override suspend fun execute(request: HostHttpRequest): HostHttpResponse {
            requests += request
            return HostHttpResponse(200, "OK", mapOf("Content-Type" to listOf("application/json")), body.toByteArray())
        }
    }

    private val fixtureScript = """
        /*!
         * @name 恢复测试音源
         * @version 9.9.9
         */
        const { EVENT_NAMES, on, send, request } = globalThis.lx;
        console.log('MUSIC_U=supersecret; __csrf_token=csrfsecret; Cookie: MUSIC_U=another');
        send(EVENT_NAMES.inited, {
          sources: { wy: { name: '恢复源', type: 'music', actions: ['musicUrl'], qualitys: ['128k', '320k'] } }
        });
        on(EVENT_NAMES.request, function (event) {
          return new Promise(function (resolve, reject) {
            request('https://api.example.test/restore?songmid=' + event.info.musicInfo.songmid, {}, function (err, resp) {
              if (err) return reject(err);
              resolve('https://cdn.example.test/restore/' + resp.body.ok + '.mp3');
            });
          });
        });
    """.trimIndent()

    private fun tempRoot() = Files.createTempDirectory("lxmusic-p0-test").resolve("sources").toString().toPath()

    private fun newManager(root: okio.Path, logs: MutableList<String>, engine: HostHttpEngine): ScriptManager {
        val rateLimits = RateLimitService()
        val store = LocalScriptStore(root)
        val factory = QuickJsRuntimeFactory(rateLimits, engine, { logs += it }, initedTimeoutMs = 3000)
        return ScriptManager(store, factory, rateLimits) { logs += it }
    }

    @Test
    fun importRestoreActuallyExecutesScriptsAndResolveWorks() = runBlocking {
        val root = tempRoot()
        val logs = mutableListOf<String>()
        val engine1 = FakeHttpEngine()
        val manager1 = newManager(root, logs, engine1)
        try {
            manager1.importScript("fixture.js", fixtureScript)
            val state1 = manager1.state.value
            assertEquals(1, state1.scripts.size)
            val card1 = state1.scripts.single()
            assertEquals("恢复测试音源", card1.metadata.name)
            assertEquals("9.9.9", card1.metadata.version)
            assertEquals(ScriptLoadStatus.READY, card1.status, "card error=${card1.error}")
            assertEquals(listOf("wy"), card1.sources.map { it.key })
            assertEquals(listOf(LxQuality.Q128, LxQuality.Q320), card1.sources.single().supportedQualities)
            assertEquals(1, LocalScriptStore(root).listIds().size)

            // 日志脱敏：捕获日志里不能出现 MUSIC_U / __csrf_token / secret
            val allLogs = logs.joinToString("\n")
            assertFalse(allLogs.contains("MUSIC_U"), allLogs)
            assertFalse(allLogs.contains("__csrf_token"), allLogs)
            assertFalse(allLogs.contains("supersecret"), allLogs)
            assertTrue(allLogs.contains("[REDACTED]"), allLogs)

            val resolved = manager1.resolveMusicUrl(
                scriptId = card1.id,
                sourceKey = "wy",
                quality = LxQuality.Q128,
                musicInfo = Json.parseToJsonElement("""{"songmid":"abc"}"""),
                timeoutMs = 60_000,
            )
            assertTrue(resolved.isSuccess, "resolve error: ${resolved.exceptionOrNull()?.message}")
            assertEquals("https://cdn.example.test/restore/true.mp3", resolved.getOrThrow())

            // 模拟重启：新 manager 同一存储目录，restore 必须真正执行脚本并产出 READY + sources（旧项目只登记未执行的 bug 回归）
            val logs2 = mutableListOf<String>()
            val manager2 = newManager(root, logs2, FakeHttpEngine())
            try {
                manager2.restore()
                val card2 = manager2.state.value.scripts.single()
                assertEquals(ScriptLoadStatus.READY, card2.status, "restore error=${card2.error}")
                assertEquals("恢复测试音源", card2.metadata.name)
                assertEquals(listOf("wy"), card2.sources.map { it.key })
                assertNotNull(card2.sources.single().supportedQualities)
            } finally {
                manager2.close()
            }

            manager1.deleteScript(card1.id)
            assertTrue(manager1.state.value.scripts.isEmpty())
            assertTrue(LocalScriptStore(root).listIds().isEmpty())
        } finally {
            manager1.close()
        }
    }

    @Test
    fun badScriptsAreMarkedErrorWithoutKillingManager() = runBlocking {
        val root = tempRoot()
        val logs = mutableListOf<String>()
        val manager = newManager(root, logs, FakeHttpEngine())
        try {
            manager.importScript("empty-init.js", "globalThis.lx.send('inited', { sources: {} });")
            val card = manager.state.value.scripts.single()
            assertEquals(ScriptLoadStatus.ERROR, card.status)
            assertTrue(card.error?.contains("sources") == true, "error=${card.error}")

            manager.importScript("syntax-error.js", "function broken( {")
            val errorCard = manager.state.value.scripts.first { it.fileName == "syntax-error.js" }
            assertEquals(ScriptLoadStatus.ERROR, errorCard.status)
            assertTrue(!errorCard.error.isNullOrBlank())

            assertFailsWith<LxScriptException> {
                manager.importScript("blank.js", "   ")
            }
            assertEquals(2, manager.state.value.scripts.size)
        } finally {
            manager.close()
        }
    }

    @Test
    fun tokenBucketRefillsWithClockAndConfigUpdateIsImmediate() = runBlocking {
        var now = 0L
        val limiter = RateLimitService(nowMs = { now })
        limiter.setConfig(SourceLimitConfig("wy", maxCalls = 10, period = 60.seconds, burst = 10))
        repeat(10) { i ->
            assertTrue(limiter.tryAcquire("wy"), "call $i should pass")
        }
        assertFalse(limiter.tryAcquire("wy"), "11th call should be rejected")
        // 另一个 sourceKey 不受影响
        assertTrue(limiter.tryAcquire("tx"))

        // 60s / 10 = 6s 补 1 个令牌
        now += 6_000
        assertTrue(limiter.tryAcquire("wy"), "refilled token should pass")
        assertFalse(limiter.tryAcquire("wy"), "bucket empty again")

        now += 100
        limiter.setConfig(SourceLimitConfig("wy", maxCalls = 20, period = 60.seconds, burst = 20))
        val allowed = (1..20).count { limiter.tryAcquire("wy") }
        assertEquals(20, allowed, "config update should rebuild bucket immediately")
        assertFalse(limiter.tryAcquire("wy"))
    }

    @Test
    fun logRedactorMasksSensitiveTokensAndCookieHeaders() {
        val input = "Cookie: MUSIC_U=abc123; __csrf_token=xyz; Set-Cookie: a=b\nMUSIC_U=raw __csrf_token=raw2"
        val output = LogRedactor.redact(input)
        assertFalse(output.contains("MUSIC_U"), output)
        assertFalse(output.contains("__csrf_token"), output)
        assertFalse(output.contains("abc123"), output)
        assertFalse(output.contains("xyz"), output)
        assertTrue(output.contains("[REDACTED]"))
    }

    @Test
    fun hostCryptoAesAndRsaWorkThroughJsUtils() = runBlocking {
        val script = """
            const lx = globalThis.lx;
            const { EVENT_NAMES, on, send } = lx;
            const key = Buffer.from('00112233445566778899aabbccddeeff', 'hex');
            const iv = Buffer.from('0102030405060708090a0b0c0d0e0f10', 'hex');
            const encrypted = lx.utils.crypto.aesEncrypt(Buffer.from('hello-aes'), 'aes-128-cbc', key, iv);
            const big = new Uint8Array(128); big[127] = 7;
            let rsaOk = false;
            try {
              const rsaPub = lx.utils.crypto.rsaEncrypt(big, 'invalid-pem');
              rsaOk = rsaPub.length > 0;
            } catch (e) { rsaOk = false; }
            send(EVENT_NAMES.inited, { sources: { wy: { name: 'aes=' + encrypted.toString('base64') + '|rsa=' + rsaOk, type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } });
            on(EVENT_NAMES.request, () => Promise.resolve('https://cdn.example.test/x.mp3'));
        """.trimIndent()
        val runtime = QuickJsScriptRuntime("crypto-1", RateLimitService(), FakeHttpEngine(), initedTimeoutMs = 3000)
        val started = runtime.start(script, LxScriptMetadata(name = "crypto"))
        assertTrue(started.isSuccess, "start failed: ${started.exceptionOrNull()?.message}")
        val name = started.getOrThrow().sources["wy"]?.name.orEmpty()
        println("crypto name=$name")
        val encoded = name.substringAfter("aes=").substringBefore("|rsa=")
        val decrypted = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding").run {
            val keyBytes = byteArrayOf(0, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88.toByte(), 0x99.toByte(), 0xaa.toByte(), 0xbb.toByte(), 0xcc.toByte(), 0xdd.toByte(), 0xee.toByte(), 0xff.toByte())
            val ivBytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)
            init(javax.crypto.Cipher.DECRYPT_MODE, javax.crypto.spec.SecretKeySpec(keyBytes, "AES"), javax.crypto.spec.IvParameterSpec(ivBytes))
            doFinal(java.util.Base64.getDecoder().decode(encoded))
        }
        assertEquals("hello-aes", decrypted.toString(Charsets.UTF_8))
        assertTrue(name.contains("rsa=false"), "invalid PEM should fail cleanly: $name")
        runtime.close()
    }
}
