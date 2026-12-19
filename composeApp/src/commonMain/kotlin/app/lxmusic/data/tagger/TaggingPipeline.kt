package app.lxmusic.data.tagger

import app.lxmusic.data.download.NamingTemplate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path

sealed interface TaggingOutcome {
    data class Success(val finalFile: Path, val report: VerificationReport) : TaggingOutcome
    /** 核验失败：原始下载文件保持原样（字节未变），调用方可重试或降级为仅基础标签。 */
    data class VerifyFailed(val report: VerificationReport, val reason: String) : TaggingOutcome
    data class WriteFailed(val reason: String) : TaggingOutcome
}

/**
 * 事务性标签写入：
 * 下载的原始文件只读；复制到临时副本 → 写标签 → 独立核验 → 通过后才原子移动到输出目录。
 * 任何失败都清理副本、保留原始下载文件，不留 .tmp 残留。
 */
class TaggingPipeline(
    private val backend: TagBackend,
    private val verifier: TagVerifier,
    private val fileSystem: FileSystem = FileSystem.SYSTEM,
    private val log: (String) -> Unit = {},
) {
    suspend fun tagAndPlace(
        downloadedFile: Path,
        outputDir: Path,
        baseName: String,
        payload: TagPayload,
        mp3Separator: String,
        writeLyrics: Boolean,
        strictVerify: Boolean,
        deleteOriginalOnSuccess: Boolean = true,
    ): TaggingOutcome = withContext(Dispatchers.Default) {
        val originalBytes = try {
            fileSystem.read(downloadedFile) { readByteArray() }
        } catch (e: Throwable) {
            return@withContext TaggingOutcome.WriteFailed("读取下载文件失败：${e.message?.take(120).orEmpty()}")
        }
        val originalFp = TagFormat.fingerprint(originalBytes)
            ?: return@withContext TaggingOutcome.WriteFailed("无法解析下载文件的音频容器")
        val container = originalFp.container
        try {
            fileSystem.createDirectories(outputDir)
        } catch (e: Throwable) {
            return@withContext TaggingOutcome.WriteFailed("无法创建输出目录：${e.message?.take(120).orEmpty()}")
        }
        val parent = downloadedFile.parent ?: outputDir
        val workCopy = parent / (downloadedFile.name + ".tagwork." + container.extension)
        val injectorTmp = parent / (workCopy.name + ".cover.tmp")
        var moved = false
        try {
            fileSystem.delete(workCopy, mustExist = false)
            fileSystem.copy(downloadedFile, workCopy)
            try {
                backend.write(workCopy, payload, mp3Separator, writeLyrics)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                fileSystem.delete(workCopy, mustExist = false)
                fileSystem.delete(injectorTmp, mustExist = false)
                log("[tag] write failed: ${e.message?.take(160).orEmpty()}")
                return@withContext TaggingOutcome.WriteFailed("写标签失败：${e.message?.take(160).orEmpty()}")
            }
            val l1: TagReadback? = try {
                backend.readBack(workCopy, mp3Separator)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log("[tag] L1 jaudiotagger readback unavailable: ${e.message?.take(120).orEmpty()}")
                null
            }
            val l1Error = if (l1 == null) "jaudiotagger 回读不可用" else null
            val report = verifier.verify(
                taggedFile = workCopy,
                payload = payload,
                originalFingerprint = originalFp,
                l1 = l1,
                l1Error = l1Error,
                mp3Separator = mp3Separator,
                writeLyrics = writeLyrics,
                strict = strictVerify,
            )
            if (!report.passed) {
                fileSystem.delete(workCopy, mustExist = false)
                fileSystem.delete(injectorTmp, mustExist = false)
                val reason = report.checks.firstOrNull { it.passed == false }?.let { "[${it.layer}] ${it.name}：${it.detail}" }
                    ?: "核验未通过"
                log("[tag] verification failed: $reason")
                return@withContext TaggingOutcome.VerifyFailed(report, reason)
            }
            val finalName = NamingTemplate.uniqueName(baseName, container.extension) { name ->
                fileSystem.exists(outputDir / name)
            }
            val finalFile = outputDir / finalName
            try {
                    runCatching { fileSystem.atomicMove(workCopy, finalFile) }
                    .getOrElse {
                        fileSystem.delete(finalFile, mustExist = false)
                        try {
                            fileSystem.copy(workCopy, finalFile)
                            fileSystem.delete(workCopy, mustExist = false)
                        } catch (copyError: Throwable) {
                            fileSystem.delete(finalFile, mustExist = false)
                            throw copyError
                        }
                    }
                moved = true
            } catch (e: Throwable) {
                fileSystem.delete(workCopy, mustExist = false)
                return@withContext TaggingOutcome.WriteFailed("写入输出目录失败：${e.message?.take(120).orEmpty()}")
            }
            if (deleteOriginalOnSuccess) {
                fileSystem.delete(downloadedFile, mustExist = false)
            }
            TaggingOutcome.Success(finalFile, report)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            runCatching { fileSystem.delete(workCopy, mustExist = false) }
            runCatching { fileSystem.delete(injectorTmp, mustExist = false) }
            TaggingOutcome.WriteFailed("标签处理异常：${e.message?.take(120).orEmpty()}")
        } finally {
            if (!moved) {
                runCatching { fileSystem.delete(injectorTmp, mustExist = false) }
                runCatching { fileSystem.delete(workCopy, mustExist = false) }
            }
        }
    }
}
