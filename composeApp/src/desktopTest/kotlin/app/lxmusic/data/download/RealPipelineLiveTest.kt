package app.lxmusic.data.download

import app.lxmusic.data.netease.DpapiCredentialStore
import app.lxmusic.data.netease.NeteaseMetadataClient
import app.lxmusic.data.netease.NeteaseSession
import app.lxmusic.data.netease.WeapiClient
import app.lxmusic.data.script.LocalScriptStore
import app.lxmusic.data.script.OkHttpHostHttpEngine
import app.lxmusic.data.script.QuickJsRuntimeFactory
import app.lxmusic.data.script.RateLimitService
import app.lxmusic.data.script.ScriptLoadStatus
import app.lxmusic.data.script.ScriptManager
import app.lxmusic.data.tagger.JaudiotaggerTagBackend
import app.lxmusic.data.tagger.ProcessExternalTagTools
import app.lxmusic.data.tagger.TagFormat
import app.lxmusic.data.tagger.TagVerifier
import app.lxmusic.data.tagger.TaggingPipeline
import app.lxmusic.domain.DownloadStatus
import app.lxmusic.domain.LxQuality
import app.lxmusic.domain.SourceChoice
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * 真实联网端到端（仅 -Dlx.live=true 时运行）：
 * 真实社区脚本加载 → 真实脚本返回 musicUrl → 本地 HTTP 下载 → 文件级校验 → 标签写入 → 独立核验。
 * 不打印任何 Cookie/凭据。
 */
class RealPipelineLiveTest {
    private val fs = FileSystem.SYSTEM

    @Test
    fun realScriptDownloadTagAndVerify() = runBlocking {
        if (System.getProperty("lx.live") != "true") {
            println("SKIP RealPipelineLiveTest (set -Dlx.live=true to run)")
            return@runBlocking
        }
        val scriptFile = listOf(
            File("../test-fixtures/private-scripts/default.js"),
            File("../test-fixtures/private-scripts/gd-music-source.js"),
            File("test-fixtures/private-scripts/default.js"),
            File("test-fixtures/private-scripts/gd-music-source.js"),
        ).firstOrNull { it.isFile } ?: run {
            println("LIVE skip: no private script fixture found (cwd=${File(".").absolutePath})")
            return@runBlocking
        }
        val root = Files.createTempDirectory("lx-real-e2e").toAbsolutePath().toString().toPath()
        fs.createDirectories(root / "scripts"); fs.createDirectories(root / "out"); fs.createDirectories(root / "tmp")

        val logs = mutableListOf<String>()
        val rateLimits = RateLimitService()
        val store = LocalScriptStore(root / "scripts")
        val http = OkHttpHostHttpEngine()
        val manager = ScriptManager(
            store = store,
            runtimeFactory = QuickJsRuntimeFactory(rateLimits, http, logSink = { line -> logs.add(line) }),
            rateLimits = rateLimits,
            logSink = { line -> logs.add(line) },
        )
        manager.importScript(scriptFile.name, scriptFile.readText(Charsets.UTF_8))
        val card = manager.state.value.scripts.first()
        assertEquals(ScriptLoadStatus.READY, card.status, "script load failed: ${card.error}")
        println("LIVE script=${card.metadata.name} sources=${card.sources.joinToString { "${it.key}:${it.supportedQualities.joinToString("/") { q -> q.lxKey }}" }}")

        // 真实元数据（使用本机已保存的登录态提升完整度；不输出凭据）
        val appData = System.getenv("APPDATA")?.let { File(it, "LXMusicM3/session.cred") }
        val stored = appData?.takeIf { it.isFile }?.let { runCatching { DpapiCredentialStore(it).load() }.getOrNull() }
        val session = stored?.let { NeteaseSession.fromStored(it) }
        println("LIVE netease session=${if (session != null) "logged-in" else "anonymous"}")
        val metadata = NeteaseMetadataClient(WeapiClient(http))
        val playlist = metadata.playlistDetail(2081075687L, session)
        val song = playlist.tracks.first { it.uid == "3468201620" || it.title.contains("Whisper", ignoreCase = true) }
        println("LIVE song uid=${song.uid} title=${song.title} artists=${song.artists} durationMs=${song.durationMs} cover=${!song.coverUrl.isNullOrBlank()}")

        val sourceCard = card.sources.firstOrNull { it.key == "wy" } ?: card.sources.first()
        val source = SourceChoice(
            scriptId = card.id,
            sourceKey = sourceCard.key,
            name = sourceCard.name,
            effectiveQualities = sourceCard.supportedQualities.toSet(),
        )
        println("LIVE chosen source=${source.sourceKey} effective=${source.effectiveQualities.map { it.lxKey }}")

        val tagger = TaggingPipeline(
            JaudiotaggerTagBackend(),
            TagVerifier(externalTools = ProcessExternalTagTools(), fileSystem = fs),
            fs,
        )
        val engine = DownloadEngine(manager, OkHttpAudioFetcher(), OkHttpCoverFetcher(), tagger, fs)
        val config = DownloadEngineConfig(
            preferredOrder = listOf(LxQuality.FLAC24, LxQuality.FLAC, LxQuality.Q320, LxQuality.Q128),
            mismatchPolicy = app.lxmusic.domain.TagMismatchPolicy.FALLBACK_NEXT,
            namingTemplate = "{artists} - {title} [{quality}]",
            mp3Separator = "/",
            writeLyrics = true,
            coverSize = 640,
            strictVerify = true,
            retryCount = 1,
            resolveTimeoutMs = 60_000,
            verifyFailureAction = "MANUAL",
            keepFailedTemp = false,
            outputDir = root / "out",
            tempDir = root / "tmp",
        )
        val started = System.currentTimeMillis()
        val result = engine.execute(
            song = song,
            sources = listOf(source),
            config = config,
            lyricProvider = { id -> runCatching { metadata.lyric(id, session).lrc }.getOrNull() },
        )
        println("LIVE elapsedMs=${System.currentTimeMillis() - started}")
        println("LIVE result status=${result.status} quality=${result.quality} source=${result.sourceKey} warning=${result.warning} metadataWarning=${result.metadataWarning}")
        result.attempts.forEachIndexed { i, a ->
            println("LIVE attempt ${i + 1}: ok=${a.ok} stage=${a.stage} q=${a.quality} src=${a.sourceKey} http=${a.httpStatus} ct=${a.contentType} host=${a.host} reason=${a.reason}")
        }
        println("LIVE verifyReport=\n${result.verifyReport}")
        assertTrue(result.status == DownloadStatus.SUCCESS || result.status == DownloadStatus.FALLBACK_USED, "unexpected status=${result.status} warning=${result.warning}")

        val file = result.file!!.toPath()
        assertTrue(fs.exists(file), "final file missing: $file")
        val bytes = fs.read(file) { readByteArray() }
        val fp = TagFormat.fingerprint(bytes)!!
        val declared = LxQuality.fromLxKey(result.quality!!)!!
        val validation = AudioValidator.validate(bytes, declared, song.durationMs)
        assertIs<AudioValidation.Valid>(validation, "real file must pass validator: $validation")
        echo("\nLIVE file=${file.name} size=${bytes.size} container=${fp.container} audioBytes=${fp.audioEnd - fp.audioStart} sha256=${fp.audioSha256.take(16)}…")
        if (fp.container == app.lxmusic.data.download.AudioContainer.MP3) {
            val rb = TagFormat.readId3(bytes)!!
            println("LIVE tags mp3 title=${rb.title} artists=${rb.artistEntryTexts} albumArtist=${rb.albumArtist} lyrics=${rb.lyrics?.length ?: 0}chars pictures=${rb.pictures.size}(${rb.pictures.sumOf { it.data.size }} bytes)")
            assertEquals(song.title, rb.title)
            assertEquals(song.artists, rb.artists)
            assertEquals(1, rb.artistEntryTexts.size)
            if (song.coverUrl != null) assertTrue(rb.pictures.isNotEmpty(), "cover should be embedded (metadataWarning=${result.metadataWarning})")
            assertTrue(rb.lyrics.isNullOrBlank().not(), "lyrics should be embedded (metadataWarning=${result.metadataWarning})")
        } else {
            val rb = TagFormat.readFlac(bytes)!!
            println("LIVE tags flac title=${rb.title} artists=${rb.artistEntryTexts} albumArtist=${rb.albumArtist} lyrics=${rb.lyrics?.length ?: 0}chars pictures=${rb.pictures.size}(${rb.pictures.sumOf { it.data.size }} bytes)")
            assertEquals(song.title, rb.title)
            assertEquals(song.artists, rb.artistEntryTexts)
            if (song.coverUrl != null) assertTrue(rb.pictures.isNotEmpty(), "cover should be embedded (metadataWarning=${result.metadataWarning})")
            assertTrue(rb.lyrics.isNullOrBlank().not(), "lyrics should be embedded (metadataWarning=${result.metadataWarning})")
        }
        // L3 工具不存在时必须显式跳过
        val report = result.verifyReport.orEmpty()
        println("LIVE L3 contains skip=${report.contains("跳过")}")
        // 清理临时输出，避免遗留在系统临时目录
        runCatching { fs.deleteRecursively(root) }
        manager.close()
    }

    private fun echo(text: String) = print(text)
}
