package app.lxmusic.data.download

import app.lxmusic.data.script.LogRedactor
import app.lxmusic.data.script.ScriptsUiState
import app.lxmusic.data.tagger.CoverArt
import app.lxmusic.data.tagger.TagPayload
import app.lxmusic.data.tagger.TaggingOutcome
import app.lxmusic.data.tagger.TaggingPipeline
import app.lxmusic.domain.AttemptRecord
import app.lxmusic.domain.DownloadResult
import app.lxmusic.domain.DownloadStage
import app.lxmusic.domain.DownloadStatus
import app.lxmusic.domain.LxQuality
import app.lxmusic.domain.ResumeSource
import app.lxmusic.domain.ResumeState
import app.lxmusic.domain.Song
import app.lxmusic.domain.SourceChoice
import app.lxmusic.domain.TagMismatchPolicy
import app.lxmusic.settings.SettingKeys
import app.lxmusic.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

@Serializable
data class DownloadTaskState(
    val id: String,
    val songUid: String,
    val title: String,
    val artists: List<String>,
    val album: String,
    val status: DownloadStatus,
    val stage: String = "",
    val quality: String? = null,
    val sourceKey: String? = null,
    val progressBytes: Long = 0L,
    val totalBytes: Long? = null,
    val warning: String? = null,
    val metadataWarning: String? = null,
    val fileName: String? = null,
    val filePath: String? = null,
    val retainedTempPath: String? = null,
    val verifyReport: String? = null,
    val attempts: List<AttemptRecord> = emptyList(),
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val historyOnly: Boolean = false,
    /** 断点续传上下文：任务下载中/中断/可续传失败时保存，成功后清空。 */
    val resumeState: ResumeState? = null,
)

@Serializable
private data class SavedHistory(val tasks: List<DownloadTaskState> = emptyList())

data class DownloadsUiState(
    val tasks: List<DownloadTaskState> = emptyList(),
    val runningCount: Int = 0,
)

private data class TaskRuntime(
    val song: Song,
    val sources: List<SourceChoice>,
    val preferredOrder: List<LxQuality>,
) {
    fun toResumeState(): ResumeState = ResumeState(
        song = song,
        preferredOrder = preferredOrder.map { it.lxKey },
        sources = sources.map { s ->
            ResumeSource(
                scriptId = s.scriptId,
                sourceKey = s.sourceKey,
                name = s.name,
                qualities = s.effectiveQualities.map { it.lxKey },
            )
        },
    )
}

private fun ResumeState.toRuntime(): TaskRuntime? {
    val order = preferredOrder.mapNotNull { LxQuality.fromLxKey(it) }.distinct()
    val choices = sources.map { s ->
        SourceChoice(
            scriptId = s.scriptId,
            sourceKey = s.sourceKey,
            name = s.name,
            effectiveQualities = s.qualities.mapNotNull { LxQuality.fromLxKey(it) }.toSet(),
        )
    }.filter { it.effectiveQualities.isNotEmpty() }
    if (order.isEmpty() || choices.isEmpty()) return null
    return TaskRuntime(song, choices, order)
}

/**
 * 下载任务控制器：排队/并发、进度、结果与轻量历史持久化（不做断点续传）。
 * 元数据提示（metadataWarning）与音频下载失败（status/warning）始终分开保存与展示。
 */
class DownloadController(
    resolver: MusicUrlResolver,
    private val settings: SettingsRepository,
    private val scripts: StateFlow<ScriptsUiState>,
    fetcher: AudioFetcher,
    private val coverFetcher: CoverFetcher,
    private val tagger: TaggingPipeline,
    private val exporter: OutputExporter = NoopOutputExporter,
    private val lyricProvider: suspend (Long) -> String? = { null },
    private val defaultOutputDir: Path,
    private val defaultTempDir: Path,
    private val dataDir: Path,
    private val clock: () -> Long,
    private val log: (String) -> Unit = {},
    private val fileSystem: FileSystem = FileSystem.SYSTEM,
) {
    private val engine = DownloadEngine(resolver, fetcher, coverFetcher, tagger, fileSystem, log)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _state = MutableStateFlow(DownloadsUiState())
    val state: StateFlow<DownloadsUiState> = _state.asStateFlow()

    private val runtimes = LinkedHashMap<String, TaskRuntime>()
    /** 已启动但任务状态可能还停留在 QUEUED 的 id（仅调度器协程读写），用于准确计算并发并避免超发。 */
    private val launched = HashSet<String>()
    private val signal = Channel<Unit>(Channel.CONFLATED)
    private var schedulerJob: Job? = null
    private var counter = 0

    private val historyFile: Path get() = dataDir / "download-history.json"

    init {
        schedulerJob = scope.launch { schedulerLoop() }
    }

    suspend fun initialize() {
        val loaded = if (!settings.bool(SettingKeys.STORAGE_HISTORY_ENABLED, true)) {
            emptyList()
        } else {
            runCatching {
                if (fileSystem.exists(historyFile)) {
                    val text = fileSystem.read(historyFile) { readUtf8() }
                    json.decodeFromString(SavedHistory.serializer(), text).tasks
                } else emptyList()
            }.getOrElse {
                log("[download] history load failed: ${it.message?.take(120).orEmpty()}")
                emptyList()
            }
        }
        if (loaded.isNotEmpty()) {
            val normalized = loaded.map { task ->
                if (!task.status.isTerminal) {
                    val savedResume = task.resumeState
                    val runtime = savedResume?.toRuntime()
                    if (savedResume != null && runtime != null) {
                        runtimes[task.id] = runtime
                        task.copy(
                            status = DownloadStatus.CANCELLED,
                            stage = "已中断",
                            warning = "上次运行在任务完成前中断，已保留断点数据，可点击「继续下载」续传",
                            historyOnly = false,
                            resumeState = savedResume,
                        )
                    } else {
                        task.copy(
                            status = DownloadStatus.CANCELLED,
                            stage = "已中断",
                            warning = "上次运行在任务完成前中断（尚未开始下载），请重新下载",
                            historyOnly = true,
                            resumeState = null,
                        )
                    }
                } else {
                    val savedResume = task.resumeState
                    val runtime = savedResume?.toRuntime()
                    if (task.status == DownloadStatus.TAG_VERIFY_FAILED && savedResume != null && runtime != null) {
                        // 核验失败保留的原始文件在重启后仍可重试标签
                        runtimes[task.id] = runtime
                        task.copy(historyOnly = false)
                    } else {
                        task.copy(historyOnly = true, resumeState = null)
                    }
                }
            }
            _state.update { current ->
                val ids = current.tasks.map { it.id }.toSet()
                current.copy(tasks = current.tasks + normalized.filter { it.id !in ids })
            }
        }
        sweepOrphanTemp()
    }

    private fun tempRoot(): Path =
        settings.string(SettingKeys.STORAGE_TEMP_DIR).trim().takeIf { it.isNotEmpty() }?.toPath() ?: defaultTempDir

    /** 清理不属于历史任务/断点/保留文件的遗留临时文件与目录。 */
    private fun sweepOrphanTemp() {
        val base = tempRoot()
        val tasks = _state.value.tasks
        val keepIds = tasks.filter { it.resumeState != null || it.retainedTempPath != null || !it.status.isTerminal }
            .map { it.id }.toSet()
        val keepPaths = tasks.mapNotNull { it.retainedTempPath }.map { runCatching { it.toPath().normalized() }.getOrNull() }.toSet()
        runCatching {
            if (!fileSystem.exists(base)) return@runCatching
            fileSystem.list(base).forEach { entry ->
                val name = entry.name
                val ours = name.startsWith("dl-") || name.contains(".tagwork.") || name.contains(".cover.tmp") || name in keepIds
                if (!ours) return@forEach
                val normalized = runCatching { entry.normalized() }.getOrNull()
                if (normalized in keepPaths) return@forEach
                if (name in keepIds) return@forEach
                deleteTempTree(entry, keep = null)
            }
        }
    }

    /** 删除任务专属临时目录（可保留指定文件，如核验失败保留的原始下载文件）。 */
    private fun cleanupTaskTemp(taskId: String, keep: Path?) {
        val keepNorm = keep?.let { runCatching { it.normalized() }.getOrNull() }
        deleteTempTree(tempRoot() / taskId, keepNorm)
    }

    private fun deleteTempTree(path: Path, keep: Path?) {
        val normalized = runCatching { path.normalized() }.getOrNull()
        if (keep != null && normalized == keep) return
        val meta = runCatching { fileSystem.metadata(path) }.getOrNull() ?: return
        if (meta.isDirectory) {
            runCatching { fileSystem.list(path) }.getOrNull()?.forEach { child -> deleteTempTree(child, keep) }
        }
        runCatching { fileSystem.delete(path, mustExist = false) }
    }

    /** 创建下载任务并入队；preferredOrder 为空时使用设置中的偏好顺序。返回任务 id。 */
    fun enqueue(
        song: Song,
        preferredOrder: List<LxQuality>? = null,
        sourceChoices: List<SourceChoice>? = null,
    ): String = enqueueMany(listOf(song), preferredOrder, sourceChoices).single()

    /**
     * 批量入队（如一键下载歌单全部歌曲）：所有任务共享同一档位偏好顺序与启用源快照，
     * 仅触发一次状态更新与历史持久化；按传入歌曲顺序依次执行。
     */
    fun enqueueMany(
        songs: List<Song>,
        preferredOrder: List<LxQuality>? = null,
        sourceChoices: List<SourceChoice>? = null,
    ): List<String> {
        if (songs.isEmpty()) return emptyList()
        val now = clock()
        val order = (preferredOrder?.takeIf { it.isNotEmpty() } ?: settingsPreferredOrder()).distinct()
        val sources = sourceChoices ?: SourceCatalog.enabledSources(scripts.value.scripts, settings)
        val created = songs.map { song ->
            val id = nextTaskId(now)
            runtimes[id] = TaskRuntime(song, sources, order)
            DownloadTaskState(
                id = id,
                songUid = song.uid,
                title = song.title,
                artists = song.artists,
                album = song.album,
                status = DownloadStatus.QUEUED,
                stage = "排队中",
                createdAt = now,
                updatedAt = now,
            )
        }
        // tasks 列表头部为最新；调度器从尾部取最早排队的任务（FIFO），故倒序前置保证按歌曲顺序执行
        _state.update { it.copy(tasks = created.asReversed() + it.tasks) }
        persistHistory()
        signal.trySend(Unit)
        return created.map { it.id }
    }

    private fun nextTaskId(now: Long): String =
        "dl-${now.toString(36)}-${(++counter).toString(36)}-${kotlin.random.Random.nextInt(1000, 9999)}"

    private fun settingsPreferredOrder(): List<LxQuality> {
        val list = settings.stringList(SettingKeys.PREFERRED_ORDER)
            .mapNotNull { LxQuality.fromLxKey(it) }
            .distinct()
        return list.ifEmpty { listOf(LxQuality.FLAC24, LxQuality.FLAC, LxQuality.Q320, LxQuality.Q128) }
    }

    private suspend fun schedulerLoop() {
        while (true) {
            val snapshot = _state.value
            val byId = snapshot.tasks.associateBy { it.id }
            // 状态已离开 QUEUED（或任务已被移除）的 id 不再计入待启动
            launched.retainAll { id -> byId[id]?.status == DownloadStatus.QUEUED }
            val concurrency = settings.int(SettingKeys.CONCURRENCY, 2).coerceIn(1, 4)
            val running = snapshot.tasks.count { !it.status.isTerminal && it.status != DownloadStatus.QUEUED } +
                launched.count { id -> byId[id]?.status == DownloadStatus.QUEUED }
            val next = snapshot.tasks.lastOrNull { it.status == DownloadStatus.QUEUED && it.id !in launched }
            if (next != null && running < concurrency) {
                launched.add(next.id)
                scope.launch { runTask(next.id) }
                continue
            }
            withTimeoutOrNull(150) { signal.receive() }
        }
    }

    private suspend fun runTask(id: String) {
        val runtime = runtimes[id]
        val task = _state.value.tasks.firstOrNull { it.id == id }
        if (runtime == null || task == null) {
            return
        }
        try {
            updateTask(id) {
                it.copy(
                    status = DownloadStatus.RESOLVING,
                    stage = "准备中",
                    warning = null,
                    metadataWarning = null,
                    attempts = emptyList(),
                    progressBytes = 0,
                    totalBytes = null,
                    resumeState = runtime.toResumeState(),
                    updatedAt = clock(),
                )
            }
            // 立即落盘续传上下文：进程被杀/断电后重启仍可凭任务 id + .part 断点续传
            persistHistory()
            val config = buildConfig(runtime.preferredOrder, id)
            val result = engine.execute(
                song = runtime.song,
                sources = runtime.sources,
                config = config,
                lyricProvider = lyricProvider,
                onProgress = { progress ->
                    updateTask(id) { t ->
                        t.copy(
                            status = when (progress.stage) {
                                DownloadStage.RESOLVE -> DownloadStatus.RESOLVING
                                DownloadStage.DOWNLOAD -> DownloadStatus.DOWNLOADING
                                DownloadStage.VALIDATE -> DownloadStatus.VALIDATING
                                DownloadStage.TAG -> DownloadStatus.TAGGING
                                DownloadStage.VERIFY -> DownloadStatus.VERIFYING
                                DownloadStage.DONE -> t.status
                            },
                            stage = progress.message ?: progress.stage.label,
                            quality = progress.quality?.lxKey ?: t.quality,
                            sourceKey = progress.sourceKey ?: t.sourceKey,
                            progressBytes = progress.bytesWritten,
                            totalBytes = progress.totalBytes ?: t.totalBytes,
                            updatedAt = clock(),
                        )
                    }
                },
            )
            finishWithResult(id, result)
        } catch (e: CancellationException) {
            updateTask(id) {
                it.copy(
                    status = DownloadStatus.CANCELLED,
                    stage = "已取消",
                    warning = "任务已取消，已保留断点数据，可点击「继续下载」续传",
                    updatedAt = clock(),
                )
            }
            throw e
        } catch (e: Throwable) {
            log("[download] $id crashed: ${LogRedactor.safeMessage(e.message)}")
            updateTask(id) {
                it.copy(
                    status = DownloadStatus.AUDIO_FAILED,
                    stage = "失败",
                    warning = "下载异常：${e.message?.take(160).orEmpty()}",
                    resumeState = null,
                    updatedAt = clock(),
                )
            }
        } finally {
            val latest = _state.value.tasks.firstOrNull { it.id == id }
            if (latest != null && latest.status.isTerminal) {
                val keepPath = latest.retainedTempPath?.toPath()
                val keepResumeTemp = latest.resumeState != null && keepPath == null
                val keepFailedSetting = settings.bool(SettingKeys.STORAGE_KEEP_FAILED_TEMP, false) &&
                    keepPath == null &&
                    (latest.status == DownloadStatus.ALL_EXHAUSTED || latest.status == DownloadStatus.AUDIO_FAILED)
                if (!keepResumeTemp && !keepFailedSetting) {
                    cleanupTaskTemp(id, keep = keepPath)
                } else if (keepPath != null) {
                    cleanupTaskTemp(id, keep = keepPath)
                }
            }
            persistHistory()
            signal.trySend(Unit)
        }
    }

    private suspend fun finishWithResult(id: String, result: DownloadResult) {
        var finalPath = result.file
        var finalName: String? = finalPath?.let { path -> path.substringAfterLast('/').substringAfterLast('\\') }
        var warning = result.warning
        if ((result.status == DownloadStatus.SUCCESS || result.status == DownloadStatus.FALLBACK_USED) && finalPath != null) {
            val local = finalPath.toPath()
            val mime = if (result.quality == LxQuality.FLAC.lxKey || result.quality == LxQuality.FLAC24.lxKey) "audio/flac" else "audio/mpeg"
            val exportResult: Result<String?> = try {
                exporter.export(local, finalName ?: local.name, mime)
            } catch (e: Throwable) {
                Result.failure(e)
            }
            exportResult.fold(
                onSuccess = { uri -> if (!uri.isNullOrBlank()) finalPath = uri },
                onFailure = { e ->
                    warning = listOfNotNull(warning, "已保存到本地目录，但导出到所选目录失败：${e.message?.take(100).orEmpty()}").joinToString("；")
                },
            )
        }
        updateTask(id) { t ->
            t.copy(
                status = result.status,
                stage = when (result.status) {
                    DownloadStatus.SUCCESS, DownloadStatus.FALLBACK_USED -> "完成"
                    DownloadStatus.TAG_VERIFY_FAILED -> "核验失败"
                    DownloadStatus.ALL_EXHAUSTED -> "全部档位失败"
                    DownloadStatus.AUDIO_FAILED -> "音频下载失败"
                    else -> t.stage
                },
                quality = result.quality,
                sourceKey = result.sourceKey,
                warning = warning,
                metadataWarning = result.metadataWarning,
                fileName = finalName,
                filePath = finalPath,
                retainedTempPath = result.retainedTempPath,
                verifyReport = result.verifyReport,
                attempts = result.attempts,
                // 成功/非可续传失败清空续传上下文；可续传的网络失败与核验失败保留上下文
                resumeState = if ((result.status == DownloadStatus.ALL_EXHAUSTED && result.resumable) ||
                    result.status == DownloadStatus.TAG_VERIFY_FAILED
                ) t.resumeState else null,
                totalBytes = t.totalBytes ?: t.progressBytes.takeIf { p -> p > 0 },
                updatedAt = clock(),
            )
        }
        log("[download] $id -> ${result.status} quality=${result.quality ?: "-"} source=${result.sourceKey ?: "-"}")
    }

    private fun buildConfig(preferredOrder: List<LxQuality>, taskId: String): DownloadEngineConfig {
        val output = settings.string(SettingKeys.STORAGE_OUTPUT_DIR).trim().takeIf { it.isNotEmpty() }?.toPath() ?: defaultOutputDir
        // 每个任务独立临时目录：完成后可整目录清理，同时保留该任务 .part 供断点续传
        val temp = tempRoot() / taskId
        return DownloadEngineConfig(
            preferredOrder = preferredOrder,
            mismatchPolicy = runCatching { TagMismatchPolicy.valueOf(settings.string(SettingKeys.MISMATCH_POLICY, "FALLBACK_NEXT")) }
                .getOrDefault(TagMismatchPolicy.FALLBACK_NEXT),
            namingTemplate = settings.string(SettingKeys.NAMING_TEMPLATE, "{artists} - {title} [{quality}]"),
            mp3Separator = settings.string(SettingKeys.TAG_MP3_SEPARATOR, "/").ifBlank { "/" },
            writeLyrics = settings.bool(SettingKeys.TAG_WRITE_LYRICS, true),
            coverSize = settings.int(SettingKeys.NETEASE_COVER_SIZE, 640).takeIf { it > 0 },
            strictVerify = settings.bool(SettingKeys.TAG_STRICT_VERIFY, true),
            retryCount = settings.int(SettingKeys.RETRY_COUNT, 1).coerceIn(0, 3),
            resolveTimeoutMs = settings.long(SettingKeys.RESOLVE_TIMEOUT_MS, 60_000).coerceIn(5_000, 180_000),
            verifyFailureAction = settings.string(SettingKeys.TAG_VERIFY_FAILURE_ACTION, "MANUAL"),
            keepFailedTemp = settings.bool(SettingKeys.STORAGE_KEEP_FAILED_TEMP, false),
            outputDir = output,
            tempDir = temp,
        )
    }

    /** 对有运行时上下文的音频失败任务重新下载（历史恢复的任务不可重试）。 */
    fun retryTask(id: String) {
        runtimes[id] ?: return
        val task = _state.value.tasks.firstOrNull { it.id == id } ?: return
        if (!task.status.isTerminal || task.status == DownloadStatus.TAG_VERIFY_FAILED) return
        updateTask(id) {
            it.copy(
                status = DownloadStatus.QUEUED,
                stage = "排队中",
                warning = null,
                metadataWarning = null,
                attempts = emptyList(),
                progressBytes = 0,
                totalBytes = null,
                filePath = null,
                fileName = null,
                retainedTempPath = null,
                verifyReport = null,
                updatedAt = clock(),
            )
        }
        signal.trySend(Unit)
    }

    /**
     * 核验失败后的操作：基于保留的原始下载文件重试标签；basicOnly=true 表示降级为仅基础标签
     * （标题 + 艺术家 + 专辑，仍必须核验通过）。原始文件在核验通过前不会被删除或覆盖。
     */
    fun retryTagging(id: String, basicOnly: Boolean) {
        val runtime = runtimes[id] ?: return
        val task = _state.value.tasks.firstOrNull { it.id == id } ?: return
        val tempPath = task.retainedTempPath?.toPath() ?: return
        if (!fileSystem.exists(tempPath)) {
            updateTask(id) { it.copy(warning = "保留的原始下载文件已不存在，无法重试标签，请重新下载") }
            return
        }
        updateTask(id) {
            it.copy(
                status = DownloadStatus.TAGGING,
                stage = if (basicOnly) "降级为仅基础标签…" else "重试标签…",
                updatedAt = clock(),
            )
        }
        scope.launch {
            try {
                val config = buildConfig(runtime.preferredOrder, id)
                val song = runtime.song
                val lyrics = if (basicOnly) null else (song.lyrics ?: runCatching { lyricProvider(song.uid.toLongOrNull() ?: 0L) }.getOrNull())
                val cover: CoverArt? = if (basicOnly) null else song.coverUrl?.let { url ->
                    runCatching { coverFetcher.fetch(CoverUrlSizer.apply(url, config.coverSize)).getOrNull() }.getOrNull()
                }
                val artists = song.artists.map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf("未知艺术家") }
                val payload = TagPayload(
                    title = song.title.trim().ifBlank { "未知标题" },
                    artists = artists,
                    album = song.album.trim(),
                    albumArtist = song.albumArtist?.trim()?.takeIf { it.isNotEmpty() } ?: artists.first(),
                    lyrics = lyrics,
                    cover = cover,
                )
                val baseName = NamingTemplate.render(
                    config.namingTemplate,
                    song,
                    task.quality?.let { LxQuality.fromLxKey(it) },
                    task.sourceKey,
                )
                val outcome = tagger.tagAndPlace(
                    downloadedFile = tempPath,
                    outputDir = config.outputDir,
                    baseName = baseName,
                    payload = if (basicOnly) payload.basicOnly() else payload,
                    mp3Separator = config.mp3Separator,
                    writeLyrics = if (basicOnly) false else config.writeLyrics,
                    strictVerify = config.strictVerify,
                    deleteOriginalOnSuccess = false,
                )
                when (outcome) {
                    is TaggingOutcome.Success -> {
                        runCatching { fileSystem.delete(tempPath, mustExist = false) }
                        cleanupTaskTemp(id, keep = null)
                        var finalPath = outcome.finalFile.toString()
                        val mime = if (outcome.finalFile.name.endsWith(".flac")) "audio/flac" else "audio/mpeg"
                        val exported: String? = try {
                            exporter.export(outcome.finalFile, outcome.finalFile.name, mime).getOrNull()
                        } catch (e: Throwable) {
                            null
                        }
                        if (!exported.isNullOrBlank()) finalPath = exported
                        updateTask(id) {
                            it.copy(
                                status = DownloadStatus.FALLBACK_USED,
                                stage = "完成",
                                warning = if (basicOnly) "已降级为仅基础标签并通过核验" else "重试标签后核验通过",
                                filePath = finalPath,
                                fileName = outcome.finalFile.name,
                                retainedTempPath = null,
                                verifyReport = outcome.report.summary(),
                                resumeState = null,
                                updatedAt = clock(),
                            )
                        }
                    }
                    is TaggingOutcome.VerifyFailed -> {
                        cleanupTaskTemp(id, keep = tempPath)
                        updateTask(id) {
                            it.copy(
                                status = DownloadStatus.TAG_VERIFY_FAILED,
                                stage = "核验失败",
                                warning = "标签核验仍失败，已保留原始下载文件：${outcome.reason}",
                                verifyReport = outcome.report.summary(),
                                retainedTempPath = tempPath.toString(),
                                updatedAt = clock(),
                            )
                        }
                    }
                    is TaggingOutcome.WriteFailed -> {
                        cleanupTaskTemp(id, keep = tempPath)
                        updateTask(id) {
                            it.copy(
                                status = DownloadStatus.TAG_VERIFY_FAILED,
                                stage = "写标签失败",
                                warning = "写入标签失败，已保留原始下载文件：${outcome.reason}",
                                retainedTempPath = tempPath.toString(),
                                updatedAt = clock(),
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                updateTask(id) {
                    it.copy(
                        status = DownloadStatus.TAG_VERIFY_FAILED,
                        stage = "核验失败",
                        warning = "重试标签异常：${e.message?.take(120).orEmpty()}",
                        retainedTempPath = tempPath.toString(),
                        updatedAt = clock(),
                    )
                }
            } finally {
                persistHistory()
            }
        }
    }

    fun clearFinished() {
        val removed = _state.value.tasks.filter { it.status.isTerminal }
        removed.forEach { task ->
            cleanupTaskTemp(task.id, keep = null)
            runtimes.remove(task.id)
        }
        val removeIds = removed.map { it.id }.toSet()
        _state.update { s -> s.copy(tasks = s.tasks.filterNot { it.id in removeIds }, runningCount = 0) }
        persistHistory()
    }

    private fun persistHistory() {
        if (!settings.bool(SettingKeys.STORAGE_HISTORY_ENABLED, true)) return
        val snapshot = _state.value.tasks.take(200)
        scope.launch {
            runCatching {
                fileSystem.createDirectories(dataDir)
                fileSystem.write(historyFile) {
                    writeUtf8(json.encodeToString(SavedHistory.serializer(), SavedHistory(snapshot)))
                }
            }.onFailure { log("[download] history save failed: ${it.message?.take(120).orEmpty()}") }
        }
    }

    private fun updateTask(id: String, transform: (DownloadTaskState) -> DownloadTaskState) {
        _state.update { ui ->
            val tasks = ui.tasks.map { if (it.id == id) transform(it) else it }
            ui.copy(tasks = tasks, runningCount = tasks.count { !it.status.isTerminal })
        }
    }

    fun close() {
        schedulerJob?.cancel()
        scope.cancel()
        signal.close()
    }
}
