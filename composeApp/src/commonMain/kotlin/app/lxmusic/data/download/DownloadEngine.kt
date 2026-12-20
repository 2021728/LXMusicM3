package app.lxmusic.data.download

import app.lxmusic.data.script.LxScriptException
import app.lxmusic.data.tagger.CoverArt
import app.lxmusic.data.tagger.TagPayload
import app.lxmusic.data.tagger.TaggingOutcome
import app.lxmusic.data.tagger.TaggingPipeline
import app.lxmusic.domain.AttemptRecord
import app.lxmusic.domain.DownloadProgress
import app.lxmusic.domain.DownloadResult
import app.lxmusic.domain.DownloadStage
import app.lxmusic.domain.DownloadStatus
import app.lxmusic.domain.LxQuality
import app.lxmusic.domain.Song
import app.lxmusic.domain.SourceChoice
import app.lxmusic.domain.TagMismatchPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import okio.FileSystem
import okio.Path

fun interface MusicUrlResolver {
    suspend fun resolveMusicUrl(
        scriptId: String,
        sourceKey: String,
        quality: LxQuality,
        musicInfo: JsonElement,
        timeoutMs: Long,
    ): Result<String>
}

data class DownloadEngineConfig(
    val preferredOrder: List<LxQuality>,
    val mismatchPolicy: TagMismatchPolicy = TagMismatchPolicy.FALLBACK_NEXT,
    val namingTemplate: String = "{artists} - {title} [{quality}]",
    val mp3Separator: String = "/",
    val writeLyrics: Boolean = true,
    val coverSize: Int? = 640,
    val strictVerify: Boolean = true,
    val retryCount: Int = 1,
    val resolveTimeoutMs: Long = 60_000,
    val verifyFailureAction: String = "MANUAL",
    val keepFailedTemp: Boolean = false,
    val outputDir: Path,
    val tempDir: Path,
)

/**
 * 音质回退下载引擎（commonMain）：
 * 启用源按用户顺序 → 偏好顺序 ∩ 源有效档位 → 逐档取址/预检/流式下载/文件级校验 → 标签事务写入与独立核验。
 * 音频 URL 仅通过注入的 [MusicUrlResolver]（洛雪脚本）获得；本引擎没有任何网易云音频接口或 VIP 判断。
 */
class DownloadEngine(
    private val resolver: MusicUrlResolver,
    private val fetcher: AudioFetcher,
    private val coverFetcher: CoverFetcher,
    private val tagger: TaggingPipeline,
    private val fileSystem: FileSystem = FileSystem.SYSTEM,
    private val log: (String) -> Unit = {},
) {
    suspend fun execute(
        song: Song,
        sources: List<SourceChoice>,
        config: DownloadEngineConfig,
        lyricProvider: suspend (Long) -> String? = { null },
        onProgress: (DownloadProgress) -> Unit = {},
    ): DownloadResult {
        val attempts = ArrayList<AttemptRecord>()
        val metadataWarnings = ArrayList<String>()

        // ---------------- 元数据补充（失败只作为独立提示，不影响音频下载与基础标签）
        var lyrics: String? = song.lyrics
        if (config.writeLyrics && lyrics.isNullOrBlank()) {
            val id = song.uid.toLongOrNull()
            if (id != null) {
                try {
                    val fetched = lyricProvider(id)
                    if (!fetched.isNullOrBlank()) lyrics = fetched
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    metadataWarnings.add("歌词获取失败：${e.message?.take(100).orEmpty()}")
                }
            }
        }
        var cover: CoverArt? = null
        val coverUrl = song.coverUrl
        if (!coverUrl.isNullOrBlank()) {
            val sized = CoverUrlSizer.apply(coverUrl, config.coverSize)
            coverFetcher.fetch(sized).fold(
                onSuccess = { cover = it },
                onFailure = { e ->
                    if (e is CancellationException) throw e
                    metadataWarnings.add("封面获取失败：${e.message?.take(100).orEmpty()}")
                },
            )
        }
        val metadataWarning = metadataWarnings.takeIf { it.isNotEmpty() }?.joinToString("；")

        val safeArtists = song.artists.map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf("未知艺术家") }
        val payload = TagPayload(
            title = song.title.trim().ifBlank { "未知标题" },
            artists = safeArtists,
            album = song.album.trim(),
            albumArtist = song.albumArtist?.trim()?.takeIf { it.isNotEmpty() } ?: safeArtists.first(),
            lyrics = lyrics,
            cover = cover,
        )

        if (sources.isEmpty()) {
            return DownloadResult(
                status = DownloadStatus.ALL_EXHAUSTED,
                warning = "没有启用的音源，无法下载",
                metadataWarning = metadataWarning,
                attempts = attempts,
            )
        }

        try {
            fileSystem.createDirectories(config.tempDir)
            fileSystem.createDirectories(config.outputDir)
        } catch (e: Throwable) {
            return DownloadResult(
                status = DownloadStatus.AUDIO_FAILED,
                warning = "无法创建下载目录：${e.message?.take(120).orEmpty()}",
                metadataWarning = metadataWarning,
                attempts = attempts,
            )
        }

        var effectiveWarning: String? = null
        var sawRateLimited = false
        var executedAnyChain = false
        /** 网络/超时中断后仍留在磁碟上的断点文件；任务终态为 ALL_EXHAUSTED 时据此标记可续传。 */
        var resumablePartialPath: Path? = null

        for ((sourceIndex, source) in sources.withIndex()) {
            val chain = config.preferredOrder.filter { it in source.effectiveQualities }.distinct()
            if (chain.isEmpty()) {
                attempts.add(
                    AttemptRecord(
                        sourceKey = source.sourceKey,
                        scriptId = source.scriptId,
                        stage = "CHAIN",
                        ok = false,
                        reason = "该音源有效档位与偏好顺序无交集",
                    ),
                )
                continue
            }
            executedAnyChain = true
            for ((qualityIndex, quality) in chain.withIndex()) {
                onProgress(DownloadProgress(DownloadStage.RESOLVE, quality, source.sourceKey, message = "正在向脚本请求 ${quality.lxKey} 地址…"))

                // ---------------- 1) 脚本取址（60s 可配）
                val urlResult = try {
                    resolver.resolveMusicUrl(
                        scriptId = source.scriptId,
                        sourceKey = source.sourceKey,
                        quality = quality,
                        musicInfo = song.musicInfo,
                        timeoutMs = config.resolveTimeoutMs,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Result.failure(e)
                }
                val url = urlResult.getOrNull()?.trim().orEmpty()
                if (urlResult.isFailure || url.isEmpty()) {
                    val error = urlResult.exceptionOrNull()
                    val code = (error as? LxScriptException)?.code.orEmpty()
                    val message = error?.message?.take(160).orEmpty()
                    val rateLimited = code == "RATE_LIMITED" || message.contains("RATE_LIMITED")
                    if (rateLimited) sawRateLimited = true
                    val kindLabel = when {
                        rateLimited -> "RATE_LIMITED"
                        code.contains("TIMEOUT", true) || message.contains("TIMEOUT", true) || message.contains("超时") -> "TIMEOUT"
                        url.isEmpty() && urlResult.isSuccess -> "EMPTY_URL"
                        else -> "SCRIPT_ERROR"
                    }
                    attempts.add(
                        AttemptRecord(
                            sourceKey = source.sourceKey,
                            scriptId = source.scriptId,
                            quality = quality.lxKey,
                            stage = "RESOLVE",
                            ok = false,
                            reason = "$kindLabel：${message.ifBlank { "脚本未返回 musicUrl" }}",
                        ),
                    )
                    continue
                }
                attempts.add(
                    AttemptRecord(
                        sourceKey = source.sourceKey,
                        scriptId = source.scriptId,
                        quality = quality.lxKey,
                        stage = "RESOLVE",
                        ok = true,
                        reason = "musicUrl 已返回",
                    ),
                )

                // ---------------- 2) 预检 + 流式下载（支持断点续传；同档网络/5xx 重试一次；超时/4xx 直接换档）
                val tempFile = config.tempDir / tempFileName(song.uid, quality)
                var retry = 0
                var downloaded = false
                while (true) {
                    var transfer: AudioTransfer? = null
                    try {
                        val existingBytes = runCatching {
                            if (fileSystem.exists(tempFile)) fileSystem.metadata(tempFile).size ?: 0L else 0L
                        }.getOrDefault(0L)
                        onProgress(
                            DownloadProgress(
                                DownloadStage.DOWNLOAD,
                                quality,
                                source.sourceKey,
                                bytesWritten = existingBytes,
                                message = if (existingBytes > 0) "检测到断点，正在续传（已有 $existingBytes 字节）…" else "正在连接音频地址…",
                            ),
                        )
                        transfer = fetcher.open(url, config.resolveTimeoutMs, rangeStart = existingBytes)
                        val total = transfer.contentLength
                        val resumedFrom = transfer.resumedFrom
                        val written = transfer.saveTo(tempFile) { bytes, totalBytes ->
                            onProgress(DownloadProgress(DownloadStage.DOWNLOAD, quality, source.sourceKey, bytes, totalBytes ?: total))
                        }
                        downloaded = true
                        attempts.add(
                            AttemptRecord(
                                sourceKey = source.sourceKey,
                                scriptId = source.scriptId,
                                quality = quality.lxKey,
                                stage = "DOWNLOAD",
                                ok = true,
                                reason = if (resumedFrom > 0) "断点续传：复用 $resumedFrom 字节，共 $written 字节" else "已下载 $written 字节",
                                httpStatus = transfer.statusCode,
                                contentType = transfer.contentType,
                                host = transfer.host,
                            ),
                        )
                        break
                    } catch (e: CancellationException) {
                        // 取消时保留已写入的断点文件，重启/重试后可通过 Range 继续
                        throw e
                    } catch (e: AudioFetchException) {
                        val hasPartial = runCatching {
                            fileSystem.exists(tempFile) && (fileSystem.metadata(tempFile).size ?: 0L) > 0
                        }.getOrDefault(false)
                        val retryable = e.kind == FetchErrorKind.NETWORK ||
                            (e.kind == FetchErrorKind.HTTP && (e.httpStatus ?: 0) >= 500)
                        val resumableKind = e.kind == FetchErrorKind.NETWORK || e.kind == FetchErrorKind.TIMEOUT || retryable
                        if (resumableKind && hasPartial) {
                            resumablePartialPath = tempFile
                        } else if (!resumableKind) {
                            runCatching { fileSystem.delete(tempFile, mustExist = false) }
                        }
                        attempts.add(
                            AttemptRecord(
                                sourceKey = source.sourceKey,
                                scriptId = source.scriptId,
                                quality = quality.lxKey,
                                stage = "DOWNLOAD",
                                ok = false,
                                reason = e.message ?: e.kind.name,
                                httpStatus = e.httpStatus,
                                contentType = e.contentType,
                                host = e.host,
                            ),
                        )
                        if (retryable && retry < config.retryCount) {
                            retry++
                            log("[download] retry ${source.sourceKey}/${quality.lxKey} ($retry/${config.retryCount}) after ${e.kind}${if (hasPartial) " (resume)" else ""}")
                            continue
                        }
                        break
                    } catch (e: Throwable) {
                        runCatching { fileSystem.delete(tempFile, mustExist = false) }
                        attempts.add(
                            AttemptRecord(
                                sourceKey = source.sourceKey,
                                scriptId = source.scriptId,
                                quality = quality.lxKey,
                                stage = "DOWNLOAD",
                                ok = false,
                                reason = "下载异常：${e.message?.take(120).orEmpty()}",
                            ),
                        )
                        break
                    } finally {
                        runCatching { transfer?.close() }
                    }
                }
                if (!downloaded) continue

                // ---------------- 3) 文件级校验（不可省略的兜底）
                onProgress(DownloadProgress(DownloadStage.VALIDATE, quality, source.sourceKey, message = "正在校验文件格式与档位…"))
                val bytes = try {
                    withContext(Dispatchers.Default) { fileSystem.read(tempFile) { readByteArray() } }
                } catch (e: Throwable) {
                    runCatching { fileSystem.delete(tempFile, mustExist = false) }
                    attempts.add(
                        AttemptRecord(source.sourceKey, source.scriptId, quality.lxKey, "VALIDATE", false, "读取下载文件失败：${e.message?.take(80).orEmpty()}"),
                    )
                    continue
                }
                val validation = AudioValidator.validate(bytes, quality, song.durationMs)
                when (validation) {
                    is AudioValidation.Invalid -> {
                        attempts.add(
                            AttemptRecord(source.sourceKey, source.scriptId, quality.lxKey, "VALIDATE", false, "INVALID：${validation.reason}"),
                        )
                        deleteIfNotKept(tempFile, config.keepFailedTemp)
                        continue
                    }
                    is AudioValidation.Mismatch -> {
                        val reason = validation.reason
                        attempts.add(
                            AttemptRecord(source.sourceKey, source.scriptId, quality.lxKey, "VALIDATE", false, "MISMATCH：$reason"),
                        )
                        when (config.mismatchPolicy) {
                            TagMismatchPolicy.FALLBACK_NEXT -> {
                                deleteIfNotKept(tempFile, config.keepFailedTemp)
                                continue
                            }
                            TagMismatchPolicy.ABORT -> {
                                deleteIfNotKept(tempFile, config.keepFailedTemp)
                                return DownloadResult(
                                    status = DownloadStatus.AUDIO_FAILED,
                                    quality = null,
                                    sourceKey = null,
                                    warning = "声明与文件格式不一致，已按设置终止下载：$reason",
                                    metadataWarning = metadataWarning,
                                    attempts = attempts,
                                )
                            }
                            TagMismatchPolicy.KEEP_WITH_WARNING -> {
                                effectiveWarning = "声明与文件格式不一致（已按设置保留并标记警告）：$reason"
                            }
                        }
                    }
                    is AudioValidation.Valid -> {
                        val a = validation.audio
                        val desc = buildString {
                            append(a.container.name)
                            a.bitrateKbps?.let { append(" · ${it}kbps") }
                            a.bitDepth?.let { append(" · ${it}bit") }
                            a.sampleRate?.let { append(" · ${it}Hz") }
                            a.durationMs?.let { append(" · ${it / 1000}s") }
                        }
                        attempts.add(
                            AttemptRecord(source.sourceKey, source.scriptId, quality.lxKey, "VALIDATE", true, desc),
                        )
                    }
                }

                // ---------------- 4) 事务性标签写入 + 独立核验
                val baseName = NamingTemplate.render(config.namingTemplate, song, quality, source.sourceKey)
                val placed = tagAttempt(
                    tempFile = tempFile,
                    config = config,
                    baseName = baseName,
                    payload = payload,
                    deleteOriginalOnSuccess = false,
                )
                when (placed) {
                    is TaggingOutcome.Success -> {
                        runCatching { fileSystem.delete(tempFile, mustExist = false) }
                        val fallbackUsed = sourceIndex > 0 || qualityIndex > 0
                        return DownloadResult(
                            file = placed.finalFile.toString(),
                            quality = quality.lxKey,
                            sourceKey = source.sourceKey,
                            scriptId = source.scriptId,
                            status = if (fallbackUsed) DownloadStatus.FALLBACK_USED else DownloadStatus.SUCCESS,
                            warning = effectiveWarning,
                            metadataWarning = metadataWarning,
                            attempts = attempts,
                            verifyReport = placed.report.summary(),
                        )
                    }
                    is TaggingOutcome.VerifyFailed -> {
                        attempts.add(
                            AttemptRecord(source.sourceKey, source.scriptId, quality.lxKey, "VERIFY", false, placed.reason),
                        )
                        val finalOutcome = when (config.verifyFailureAction) {
                            "DOWNGRADE_BASIC" -> {
                                attempts.add(
                                    AttemptRecord(source.sourceKey, source.scriptId, quality.lxKey, "TAG", true, "核验失败后降级为仅基础标签（标题+艺术家+专辑）"),
                                )
                                val second = tagAttempt(
                                    tempFile = tempFile,
                                    config = config,
                                    baseName = baseName,
                                    payload = payload.basicOnly(),
                                    deleteOriginalOnSuccess = false,
                                    writeLyricsOverride = false,
                                )
                                if (second is TaggingOutcome.Success) {
                                    runCatching { fileSystem.delete(tempFile, mustExist = false) }
                                    return DownloadResult(
                                        file = second.finalFile.toString(),
                                        quality = quality.lxKey,
                                        sourceKey = source.sourceKey,
                                        scriptId = source.scriptId,
                                        status = DownloadStatus.FALLBACK_USED,
                                        warning = listOfNotNull(
                                            effectiveWarning,
                                            "完整标签核验失败，已降级为仅基础标签并通过核验",
                                        ).joinToString("；"),
                                        metadataWarning = metadataWarning,
                                        attempts = attempts,
                                        verifyReport = second.report.summary(),
                                    )
                                }
                                null
                            }
                            "RETRY" -> {
                                val second = tagAttempt(
                                    tempFile = tempFile,
                                    config = config,
                                    baseName = baseName,
                                    payload = payload,
                                    deleteOriginalOnSuccess = false,
                                )
                                if (second is TaggingOutcome.Success) {
                                    runCatching { fileSystem.delete(tempFile, mustExist = false) }
                                    return DownloadResult(
                                        file = second.finalFile.toString(),
                                        quality = quality.lxKey,
                                        sourceKey = source.sourceKey,
                                        scriptId = source.scriptId,
                                        status = if (sourceIndex > 0 || qualityIndex > 0) DownloadStatus.FALLBACK_USED else DownloadStatus.SUCCESS,
                                        warning = listOfNotNull(effectiveWarning, "标签核验首次失败，自动重试后通过").joinToString("；"),
                                        metadataWarning = metadataWarning,
                                        attempts = attempts,
                                        verifyReport = second.report.summary(),
                                    )
                                }
                                null
                            }
                            else -> null
                        }
                        if (finalOutcome == null) {
                            return DownloadResult(
                                file = null,
                                retainedTempPath = tempFile.toString(),
                                quality = quality.lxKey,
                                sourceKey = source.sourceKey,
                                scriptId = source.scriptId,
                                status = DownloadStatus.TAG_VERIFY_FAILED,
                                warning = "标签核验失败，已保留原始下载文件：${placed.reason}",
                                metadataWarning = metadataWarning,
                                attempts = attempts,
                                verifyReport = placed.report.summary(),
                            )
                        }
                        continue
                    }
                    is TaggingOutcome.WriteFailed -> {
                        attempts.add(
                            AttemptRecord(source.sourceKey, source.scriptId, quality.lxKey, "TAG", false, placed.reason),
                        )
                        return DownloadResult(
                            file = null,
                            retainedTempPath = tempFile.toString(),
                            quality = quality.lxKey,
                            sourceKey = source.sourceKey,
                            scriptId = source.scriptId,
                            status = DownloadStatus.TAG_VERIFY_FAILED,
                            warning = "标签写入失败，已保留原始下载文件：${placed.reason}",
                            metadataWarning = metadataWarning,
                            attempts = attempts,
                        )
                    }
                }
            }
        }

        val resumable = resumablePartialPath?.let { runCatching { fileSystem.exists(it) }.getOrDefault(false) } == true
        return DownloadResult(
            status = DownloadStatus.ALL_EXHAUSTED,
            warning = buildString {
                append(if (executedAnyChain) "所有启用音源的候选档位均已尝试失败" else "启用音源没有可用的档位")
                if (sawRateLimited) append("（部分请求被限流 RATE_LIMITED）")
                if (resumable) append("（已保留断点，可继续下载续传）")
            },
            metadataWarning = metadataWarning,
            attempts = attempts,
            resumable = resumable,
        )
    }

    private suspend fun tagAttempt(
        tempFile: Path,
        config: DownloadEngineConfig,
        baseName: String,
        payload: TagPayload,
        deleteOriginalOnSuccess: Boolean,
        writeLyricsOverride: Boolean? = null,
    ): TaggingOutcome {
        return tagger.tagAndPlace(
            downloadedFile = tempFile,
            outputDir = config.outputDir,
            baseName = baseName,
            payload = payload,
            mp3Separator = config.mp3Separator,
            writeLyrics = writeLyricsOverride ?: config.writeLyrics,
            strictVerify = config.strictVerify,
            deleteOriginalOnSuccess = deleteOriginalOnSuccess,
        )
    }

    private suspend fun deleteIfNotKept(path: Path, keep: Boolean) {
        if (!keep) runCatching { fileSystem.delete(path, mustExist = false) }
    }

    /** 同一任务内按 uid+档位固定命名，重试/重启后可用同一 .part 发起 Range 断点续传。 */
    private fun tempFileName(uid: String, quality: LxQuality): String {
        val safeUid = uid.filter { it.isLetterOrDigit() }.take(32).ifEmpty { "song" }
        return "dl-$safeUid-${quality.lxKey}.part"
    }
}
