package app.lxmusic.data.script

import app.lxmusic.domain.LxQuality
import app.lxmusic.domain.LxScriptMetadata
import app.lxmusic.domain.SourceLimitConfig
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.io.File
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * 真实联网取址验证（默认跳过）：gradle :composeApp:desktopTest -Dlx.live=true --tests ...RealScriptsLiveTest
 * 使用用户提供测试歌单中的第一首歌；不把任何真实 Cookie 写入仓库。
 */
class RealScriptsLiveTest {
    private fun scriptDir(): File {
        val cwd = File(System.getProperty("user.dir"))
        val candidates = listOf(
            File(cwd, "test-fixtures/private-scripts"),
            File(cwd.parentFile, "test-fixtures/private-scripts"),
        )
        return candidates.firstOrNull { it.isDirectory } ?: candidates.first()
    }

    @Test
    fun liveResolveFromRealScripts() = runBlocking {
        if (!System.getProperty("lx.live").equals("true", ignoreCase = true)) {
            println("SKIP live test (set -Dlx.live=true)")
            return@runBlocking
        }
        val dir = scriptDir()
        val files = listOf("default.js", "stellarwave-v4.0.1.js", "gd-music-source.js").map { File(dir, it) }
        if (files.any { !it.exists() }) {
            println("SKIP: private scripts not found in ${dir.absolutePath}")
            return@runBlocking
        }
        val musicInfo = Json.parseToJsonElement(
            """
            {
              "name": "Whisper a Secret to Me",
              "songName": "Whisper a Secret to Me",
              "title": "Whisper a Secret to Me",
              "songmid": "3468201620",
              "songId": "3468201620",
              "id": 3468201620,
              "rid": 3468201620,
              "hash": "3468201620",
              "singer": "塞壬唱片-MSR/Adam Gubman",
              "artist": "塞壬唱片-MSR/Adam Gubman",
              "artists": [{"id": 32540734, "name": "塞壬唱片-MSR"}, {"id": 13600644, "name": "Adam Gubman"}],
              "ar": [{"id": 32540734, "name": "塞壬唱片-MSR"}, {"id": 13600644, "name": "Adam Gubman"}],
              "albumName": "星星不愿入睡OST",
              "album": {"id": 413254272, "name": "星星不愿入睡OST"},
              "al": {"id": 413254272, "name": "星星不愿入睡OST"},
              "dt": 207194,
              "duration": 207194,
              "source": "wy",
              "meta": {
                "songId": "3468201620",
                "songmid": "3468201620",
                "id": "3468201620",
                "rid": "3468201620",
                "copyrightId": "3468201620",
                "hash": "3468201620"
              }
            }
            """.trimIndent(),
        )
        val rateLimits = RateLimitService()
        rateLimits.setConfig(SourceLimitConfig("*", maxCalls = 600, period = 60.seconds, burst = 300))
        val results = mutableListOf<String>()
        for (file in files) {
            val text = file.readText(Charsets.UTF_8)
            val metadata = ScriptMetadataParser.parse(text, file.name)
            val logs = mutableListOf<String>()
            val runtime = QuickJsScriptRuntime(
                scriptId = file.nameWithoutExtension,
                rateLimits = rateLimits,
                httpEngine = OkHttpHostHttpEngine(),
                logSink = { msg ->
                    logs += msg
                    if (logs.size <= 12) println("  [$file] $msg")
                },
                initedTimeoutMs = 15_000,
            )
            val started = runtime.start(text, metadata)
            if (started.isFailure) {
                println("LIVE ${file.name}: START FAILED ${started.exceptionOrNull()?.message}")
                results += "${file.name}: START_FAILED"
                runtime.close()
                continue
            }
            val payload = started.getOrThrow()
            val wy = payload.sources["wy"]
            if (wy == null) {
                println("LIVE ${file.name}: no wy source")
                results += "${file.name}: NO_WY"
                runtime.close()
                continue
            }
            val quality = listOf(LxQuality.Q320, LxQuality.Q128, LxQuality.FLAC, LxQuality.FLAC24)
                .firstOrNull { it in wy.supportedQualities } ?: LxQuality.Q128
            val startMs = System.currentTimeMillis()
            val resolved = runtime.resolveMusicUrl("wy", quality, musicInfo, 60_000)
            val cost = System.currentTimeMillis() - startMs
            if (resolved.isSuccess) {
                val url = resolved.getOrThrow()
                val host = runCatching { URI(url).host }.getOrNull()
                println("LIVE ${file.name}: SUCCESS quality=${quality.lxKey} host=$host cost=${cost}ms")
                results += "${file.name}: SUCCESS(${quality.lxKey},$host,${cost}ms)"
            } else {
                val msg = resolved.exceptionOrNull()?.message?.replace(Regex("\\s+"), " ")?.take(500)
                println("LIVE ${file.name}: FAILED quality=${quality.lxKey} cost=${cost}ms err=$msg")
                results += "${file.name}: FAILED(${quality.lxKey},${cost}ms)"
            }
            runtime.close()
        }
        println("LIVE SUMMARY: " + results.joinToString(" | "))
        assertTrue(results.any { it.contains(": SUCCESS") }, "No real script returned a musicUrl: $results")
    }
}
