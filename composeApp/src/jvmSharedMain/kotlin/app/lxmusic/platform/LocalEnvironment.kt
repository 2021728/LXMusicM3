package app.lxmusic.platform

import app.lxmusic.data.download.DownloadController
import app.lxmusic.data.download.NoopOutputExporter
import app.lxmusic.data.download.OkHttpAudioFetcher
import app.lxmusic.data.download.OkHttpCoverFetcher
import app.lxmusic.data.download.OutputExporter
import app.lxmusic.data.netease.CredentialStore
import app.lxmusic.data.netease.NeteaseController
import app.lxmusic.data.netease.ZxingQrEncoder
import app.lxmusic.data.script.LxHttpDefaults
import app.lxmusic.data.script.OkHttpHostHttpEngine
import app.lxmusic.data.script.LocalScriptStore
import app.lxmusic.data.script.QuickJsRuntimeFactory
import app.lxmusic.data.script.RateLimitService
import app.lxmusic.data.script.ScriptManager
import app.lxmusic.data.tagger.JaudiotaggerTagBackend
import app.lxmusic.data.tagger.ProcessExternalTagTools
import app.lxmusic.data.tagger.TagVerifier
import app.lxmusic.data.tagger.TaggingPipeline
import app.lxmusic.settings.SettingKeys
import app.lxmusic.settings.SettingsRepository
import okio.FileSystem
import okio.Path

/**
 * 两端共用的本地脚本管理器（仅 rootDir 与日志出口由平台提供）。
 */
fun createLocalScriptManager(
    rootDir: Path,
    logSink: (String) -> Unit = { println(it) },
): ScriptManager {
    val rateLimits = RateLimitService()
    val store = LocalScriptStore(rootDir)
    val httpEngine = OkHttpHostHttpEngine()
    val factory = QuickJsRuntimeFactory(rateLimits, httpEngine, logSink)
    return ScriptManager(store, factory, rateLimits, logSink)
}

/** 两端共用网易云控制器装配；UA / 轮询间隔实时读取设置，凭据存储与日志出口由平台提供。 */
fun createLocalNeteaseController(
    credentialStore: CredentialStore,
    settings: SettingsRepository? = null,
    logSink: (String) -> Unit = { println(it) },
): NeteaseController = NeteaseController(
    http = OkHttpHostHttpEngine(),
    credentialStore = credentialStore,
    qrEncoder = ZxingQrEncoder(),
    logSink = logSink,
    userAgentProvider = {
        settings?.string(SettingKeys.NETEASE_UA).orEmpty().ifBlank { LxHttpDefaults.USER_AGENT }
    },
    pollIntervalProvider = {
        settings?.long(SettingKeys.NETEASE_POLL_MS, 1200L) ?: 1200L
    },
)

/** 两端共用下载控制器装配：音频/封面抓取、标签后端、核验器与历史目录。 */
fun createLocalDownloadController(
    scriptManager: ScriptManager,
    netease: NeteaseController,
    settings: SettingsRepository,
    dataDir: Path,
    defaultOutputDir: Path,
    defaultTempDir: Path,
    exporter: OutputExporter = NoopOutputExporter,
    logSink: (String) -> Unit = { println(it) },
): DownloadController {
    val fs = FileSystem.SYSTEM
    val tagger = TaggingPipeline(
        JaudiotaggerTagBackend(),
        TagVerifier(externalTools = ProcessExternalTagTools(), fileSystem = fs),
        fs,
        logSink,
    )
    return DownloadController(
        resolver = scriptManager,
        settings = settings,
        scripts = scriptManager.state,
        fetcher = OkHttpAudioFetcher(),
        coverFetcher = OkHttpCoverFetcher(),
        tagger = tagger,
        exporter = exporter,
        lyricProvider = { id -> netease.loadLyrics(id).getOrNull()?.lrc },
        defaultOutputDir = defaultOutputDir,
        defaultTempDir = defaultTempDir,
        dataDir = dataDir,
        clock = { System.currentTimeMillis() },
        log = logSink,
        fileSystem = fs,
    )
}
