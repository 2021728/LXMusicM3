package app.lxmusic.data.script

import app.lxmusic.domain.LxScriptMetadata
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RealScriptsP0Test {
    private fun scriptDir(): File {
        val cwd = File(System.getProperty("user.dir"))
        val candidates = listOf(
            File(cwd, "test-fixtures/private-scripts"),
            File(cwd.parentFile, "test-fixtures/private-scripts"),
        )
        return candidates.firstOrNull { it.isDirectory } ?: candidates.first()
    }

    @Test
    fun threeCommunityScriptsLoadAndDeclareSources() = runBlocking {
        val dir = scriptDir()
        val files = listOf("default.js", "stellarwave-v4.0.1.js", "gd-music-source.js").map { File(dir, it) }
        if (files.any { !it.exists() }) {
            println("SKIP: private scripts not found in ${dir.absolutePath}")
            return@runBlocking
        }
        for (file in files) {
            val text = file.readText(Charsets.UTF_8)
            val metadata = ScriptMetadataParser.parse(text, file.name)
            val logs = mutableListOf<String>()
            val engine = OkHttpHostHttpEngine()
            val runtime = QuickJsScriptRuntime(
                scriptId = file.nameWithoutExtension,
                rateLimits = RateLimitService(),
                httpEngine = engine,
                logSink = { logs += it },
                initedTimeoutMs = 15_000,
            )
            val started = runtime.start(text, metadata)
            if (started.isFailure) {
                println("=== ${file.name} FAILED: ${started.exceptionOrNull()?.message}")
                logs.forEach { println("  LOG: $it") }
            }
            assertTrue(started.isSuccess, "${file.name} load failed: ${started.exceptionOrNull()?.message}")
            val payload = started.getOrThrow()
            println("=== ${file.name} metadata=${metadata}")
            println("    sources=${payload.sources.entries.joinToString { (k, v) -> "$k:${v.name}:${v.qualitys}" }}")
            logs.take(6).forEach { println("    LOG: $it") }
            assertTrue(payload.sources.isNotEmpty(), "${file.name} declared no sources")
            when (file.name) {
                "default.js" -> {
                    assertEquals("杰翔聚合音源", metadata.name)
                    assertEquals("2.4.4", metadata.version)
                    assertTrue(payload.sources.keys.containsAll(listOf("tx", "wy", "kw", "kg", "mg")))
                }
                "stellarwave-v4.0.1.js" -> {
                    assertEquals("星澜聚合音源 (StellarWave)", metadata.name)
                    assertEquals("v4.0.1", metadata.version)
                    assertTrue(payload.sources.keys.containsAll(listOf("tx", "wy", "kw", "kg", "mg", "qs")))
                }
                "gd-music-source.js" -> {
                    assertEquals("GD音乐台音源", metadata.name)
                    assertTrue(payload.sources.keys.containsAll(listOf("wy", "tx", "kw", "kg", "mg")))
                }
            }
            runtime.close()
        }
    }
}
