package app.lxmusic.data.tagger

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okio.Path
import java.io.File

class ProcessExternalTagTools(
    private val timeoutMs: Long = 10_000,
) : ExternalTagTools {
    override suspend fun metaflacList(file: Path): ExternalToolOutcome =
        runTool("metaflac", listOf("--list", file.toString()))

    override suspend fun ffprobeFormat(file: Path): ExternalToolOutcome =
        runTool(
            "ffprobe",
            listOf("-v", "error", "-show_entries", "format=format_name", "-of", "default=noprint_wrappers=1:nokey=1", file.toString()),
        )

    private suspend fun runTool(tool: String, args: List<String>): ExternalToolOutcome {
        val exe = findExecutable(tool)
            ?: return ExternalToolOutcome(tool, available = false, skippedReason = "$tool 不在 PATH 中")
        return withContext(Dispatchers.IO) {
            try {
                val result = withTimeout(timeoutMs) {
                    val process = ProcessBuilder(listOf(exe) + args)
                        .redirectErrorStream(true)
                        .start()
                    val output = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val finished = process.waitFor()
                    finished to output
                }
                ExternalToolOutcome(tool, available = true, exitCode = result.first, output = result.second.take(20_000))
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                ExternalToolOutcome(tool, available = true, exitCode = -1, output = "", skippedReason = "$tool 执行超时")
            } catch (e: Throwable) {
                ExternalToolOutcome(tool, available = false, skippedReason = "$tool 无法执行：${e.message?.take(80).orEmpty()}")
            }
        }
    }

    private fun findExecutable(tool: String): String? {
        val path = System.getenv("PATH") ?: return null
        val names = if (System.getProperty("os.name").orEmpty().lowercase().contains("win")) {
            listOf("$tool.exe", tool)
        } else listOf(tool)
        for (dir in path.split(File.pathSeparatorChar)) {
            if (dir.isBlank()) continue
            for (name in names) {
                val candidate = File(dir, name)
                if (candidate.isFile && candidate.canExecute()) return candidate.absolutePath
            }
        }
        return null
    }
}
