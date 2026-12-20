package app.lxmusic.data.download

import app.lxmusic.data.script.ScriptsUiState
import app.lxmusic.data.tagger.CoverArt
import app.lxmusic.data.tagger.JaudiotaggerTagBackend
import app.lxmusic.data.tagger.TagBackend
import app.lxmusic.data.tagger.TagFormat
import app.lxmusic.data.tagger.TagPayload
import app.lxmusic.data.tagger.TagReadback
import app.lxmusic.data.tagger.TagVerifier
import app.lxmusic.data.tagger.TaggingPipeline
import app.lxmusic.domain.DownloadStatus
import app.lxmusic.domain.LxQuality
import app.lxmusic.domain.Song
import app.lxmusic.domain.SourceChoice
import app.lxmusic.fixtures.AudioFixtures
import app.lxmusic.fixtures.LocalHttpServer
import app.lxmusic.fixtures.respondBytes
import app.lxmusic.fixtures.respondStatus
import app.lxmusic.settings.InMemorySettingsStore
import app.lxmusic.settings.SettingKeys
import app.lxmusic.settings.SettingsRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadControllerTest {
    private val fs = FileSystem.SYSTEM

    private fun tempRoot(): Path {
        val dir = Files.createTempDirectory("lx-ctrl-test").toAbsolutePath().toString().toPath()
        fs.createDirectories(dir / "tmp"); fs.createDirectories(dir / "out"); fs.createDirectories(dir / "data")
        return dir
    }

    private fun song(uid: String = "10001", title: String = "控制器测试曲", artists: List<String> = listOf("甲", "乙"), durationMs: Long? = 1044, coverUrl: String? = null): Song =
        Song(
            uid = uid, title = title, artists = artists, album = "测试专辑", albumArtist = artists.first(),
            durationMs = durationMs, coverUrl = coverUrl, lyrics = null,
            musicInfo = buildJsonObject { put("songmid", uid); put("name", title) },
        )

    private suspend fun settings(configure: suspend SettingsRepository.() -> Unit = {}): SettingsRepository {
        val repo = SettingsRepository(InMemorySettingsStore())
        repo.initialize()
        repo.configure()
        return repo
    }

    private fun pipeline(backend: TagBackend = JaudiotaggerTagBackend()): TaggingPipeline =
        TaggingPipeline(backend, TagVerifier(externalTools = null, fileSystem = fs), fs)

    private fun controller(
        root: Path,
        resolver: MusicUrlResolver,
        settings: SettingsRepository,
        tagger: TaggingPipeline = pipeline(),
        exporter: OutputExporter = NoopOutputExporter,
    ): DownloadController = DownloadController(
        resolver = resolver,
        settings = settings,
        scripts = MutableStateFlow(ScriptsUiState()),
        fetcher = OkHttpAudioFetcher(),
        coverFetcher = OkHttpCoverFetcher(),
        tagger = tagger,
        exporter = exporter,
        lyricProvider = { "[00:00.00]控制器测试歌词第一行" },
        defaultOutputDir = root / "out",
        defaultTempDir = root / "tmp",
        dataDir = root / "data",
        clock = { System.currentTimeMillis() },
        log = {},
        fileSystem = fs,
    )

    private suspend fun awaitTask(
        controller: DownloadController,
        id: String,
        timeoutMs: Long = 20_000,
        predicate: (DownloadTaskState) -> Boolean,
    ): DownloadTaskState {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val task = controller.state.value.tasks.firstOrNull { it.id == id }
            if (task != null && predicate(task)) return task
            delay(40)
        }
        error("timeout waiting for task $id; current=${controller.state.value.tasks.firstOrNull { it.id == id }}")
    }

    private class CountingExporter(private val result: (String) -> Result<String?>) : OutputExporter {
        val calls = mutableListOf<Triple<String, String, String>>()
        override suspend fun export(localFile: Path, fileName: String, mimeType: String): Result<String?> {
            calls.add(Triple(localFile.toString(), fileName, mimeType))
            return result(fileName)
        }
    }

    @Test
    fun enqueueDownloadsTagsExportsAndPersistsHistory() = runBlocking {
        val mp3 = AudioFixtures.mp3(320, 40)
        val cover = CoverArt(AudioFixtures.fakeJpeg(seed = 3, size = 1000), "image/jpeg")
        LocalHttpServer { ex ->
            when (ex.requestURI.path) {
                "/audio" -> ex.respondBytes(mp3, contentType = "audio/mpeg")
                "/cover" -> ex.respondBytes(cover.bytes, contentType = "image/jpeg")
                else -> ex.respondStatus(404)
            }
        }.use { server ->
            val root = tempRoot()
            val repo = settings()
            val exporter = CountingExporter { name -> Result.success("content://saf/$name") }
            val ctrl = controller(root, MusicUrlResolver { _, _, _, _, _ -> Result.success(server.url("/audio")) }, repo, exporter = exporter)
            val id = ctrl.enqueue(song(coverUrl = server.url("/cover")), sourceChoices = listOf(SourceChoice("s1", "wy", "网易云", setOf(LxQuality.Q320))))
            val task = awaitTask(ctrl, id) { it.status.isTerminal }
            assertEquals(DownloadStatus.SUCCESS, task.status, "warning=${task.warning} attempts=${task.attempts}")
            assertEquals("320k", task.quality)
            assertEquals("wy", task.sourceKey)
            assertEquals(1, task.attempts.count { it.stage == "RESOLVE" && it.ok })
            assertNull(task.warning)
            assertNull(task.metadataWarning)
            assertEquals("content://saf/甲, 乙 - 控制器测试曲 [320k].mp3", task.filePath)
            assertEquals("甲, 乙 - 控制器测试曲 [320k].mp3", task.fileName)
            assertEquals(1, exporter.calls.size)
            // 真实文件已落盘且标签齐全
            val outFile = root / "out" / task.fileName!!
            assertTrue(fs.exists(outFile))
            val rb = TagFormat.readId3(fs.read(outFile) { readByteArray() })!!
            assertEquals("控制器测试曲", rb.title)
            assertEquals(listOf("甲", "乙"), rb.artists)
            assertTrue(rb.lyrics!!.contains("控制器测试歌词"))
            assertEquals(1, rb.pictures.size)

            // 任务历史已持久化；新控制器恢复为 historyOnly（不可重试）
            val history = root / "data" / "download-history.json"
            var exists = false
            repeat(50) { if (fs.exists(history)) exists = true; if (!exists) delay(40) }
            assertTrue(exists, "history file must be persisted")
            val ctrl2 = controller(root, MusicUrlResolver { _, _, _, _, _ -> Result.failure(IllegalStateException("unused")) }, repo)
            ctrl2.initialize()
            val restored = ctrl2.state.value.tasks.firstOrNull { it.id == id }
            assertNotNull(restored)
            assertEquals(DownloadStatus.SUCCESS, restored.status)
            assertTrue(restored.historyOnly)
            assertEquals(task.filePath, restored.filePath)
            ctrl.close(); ctrl2.close()
        }
    }

    @Test
    fun tagVerifyFailureKeepsOriginalAndRetrySucceedsOrDowngradesToBasic() = runBlocking {
        val mp3 = AudioFixtures.mp3(320, 40)
        val cover = CoverArt(AudioFixtures.fakeJpeg(seed = 5, size = 900), "image/jpeg")
        LocalHttpServer { ex ->
            when (ex.requestURI.path) {
                "/audio" -> ex.respondBytes(mp3, contentType = "audio/mpeg")
                "/cover" -> ex.respondBytes(cover.bytes, contentType = "image/jpeg")
                else -> ex.respondStatus(404)
            }
        }.use { server ->
            val resolver = MusicUrlResolver { _, _, _, _, _ -> Result.success(server.url("/audio")) }
            val songs = song(coverUrl = server.url("/cover"))
            val source = listOf(SourceChoice("s1", "wy", "网易云", setOf(LxQuality.Q320)))

            // ---- 1) 首次写入错误 → TAG_VERIFY_FAILED，保留原始下载文件；retryTagging(false) 重试成功
            val root = tempRoot()
            val real = JaudiotaggerTagBackend()
            val faultyOnce = object : TagBackend {
                val calls = AtomicInteger(0)
                override suspend fun write(file: Path, payload: TagPayload, mp3Separator: String, writeLyrics: Boolean) {
                    if (calls.incrementAndGet() == 1) real.write(file, payload.copy(title = "WRONG"), mp3Separator, writeLyrics)
                    else real.write(file, payload, mp3Separator, writeLyrics)
                }
                override suspend fun readBack(file: Path, mp3Separator: String): TagReadback = real.readBack(file, mp3Separator)
            }
            val ctrl = controller(root, resolver, settings(), pipeline(faultyOnce))
            val id = ctrl.enqueue(songs, sourceChoices = source)
            val failed = awaitTask(ctrl, id) { it.status.isTerminal }
            assertEquals(DownloadStatus.TAG_VERIFY_FAILED, failed.status, "warning=${failed.warning}")
            assertNotNull(failed.retainedTempPath)
            val retained = failed.retainedTempPath!!.toPath()
            assertTrue(fs.exists(retained), "original download file must be retained")
            assertContentEquals(mp3, fs.read(retained) { readByteArray() }, "retained original must be byte-identical")
            assertTrue(fs.list(root / "out").isEmpty(), "nothing written to output on verify failure")
            assertTrue(fs.list(root / "tmp").none { it.name.endsWith(".tmp") }, "no .tmp leftovers")

            ctrl.retryTagging(id, basicOnly = false)
            val retried = awaitTask(ctrl, id) { it.status == DownloadStatus.FALLBACK_USED || (it.status == DownloadStatus.TAG_VERIFY_FAILED && it.updatedAt != failed.updatedAt) }
            assertEquals(DownloadStatus.FALLBACK_USED, retried.status, "warning=${retried.warning}")
            assertTrue(retried.warning!!.contains("重试标签后核验通过"), retried.warning!!)
            assertNotNull(retried.filePath)
            assertFalse(fs.exists(retained), "original temp removed only after verification passes")
            val finalFile = root / "out" / retried.fileName!!
            assertTrue(fs.exists(finalFile))
            val okRb = TagFormat.readId3(fs.read(finalFile) { readByteArray() })!!
            assertEquals("控制器测试曲", okRb.title)
            assertEquals(listOf("甲", "乙"), okRb.artists)
            assertEquals(1, okRb.pictures.size)
            ctrl.close()

            // ---- 2) 完整标签始终失败但基础标签可过 → 降级为仅基础标签，仍核验通过
            val root2 = tempRoot()
            val basicOnlyBackend = object : TagBackend {
                override suspend fun write(file: Path, payload: TagPayload, mp3Separator: String, writeLyrics: Boolean) {
                    if (payload.cover != null || payload.lyrics != null) {
                        real.write(file, payload.copy(title = "BROKEN-FULL"), mp3Separator, writeLyrics)
                    } else {
                        real.write(file, payload, mp3Separator, writeLyrics = false)
                    }
                }
                override suspend fun readBack(file: Path, mp3Separator: String): TagReadback = real.readBack(file, mp3Separator)
            }
            val ctrl2 = controller(root2, resolver, settings(), pipeline(basicOnlyBackend))
            val id2 = ctrl2.enqueue(songs, sourceChoices = source)
            val failed2 = awaitTask(ctrl2, id2) { it.status.isTerminal }
            assertEquals(DownloadStatus.TAG_VERIFY_FAILED, failed2.status)
            val retained2 = failed2.retainedTempPath!!.toPath()
            assertContentEquals(mp3, fs.read(retained2) { readByteArray() })
            ctrl2.retryTagging(id2, basicOnly = true)
            val basic = awaitTask(ctrl2, id2) { it.status == DownloadStatus.FALLBACK_USED || (it.status == DownloadStatus.TAG_VERIFY_FAILED && it.updatedAt != failed2.updatedAt) }
            assertEquals(DownloadStatus.FALLBACK_USED, basic.status, "warning=${basic.warning}")
            assertTrue(basic.warning!!.contains("降级为仅基础标签"), basic.warning!!)
            val basicFile = root2 / "out" / basic.fileName!!
            val basicRb = TagFormat.readId3(fs.read(basicFile) { readByteArray() })!!
            assertEquals("控制器测试曲", basicRb.title)
            assertEquals(listOf("甲", "乙"), basicRb.artists)
            assertEquals("测试专辑", basicRb.album)
            assertTrue(basicRb.pictures.isEmpty(), "basic-only tags must not contain cover")
            assertNull(basicRb.lyrics, "basic-only tags must not contain lyrics")
            assertTrue(basic.verifyReport!!.contains("核验通过"), basic.verifyReport!!)
            ctrl2.close()
        }
    }

    @Test
    fun failedAudioCanBeRetriedAndExporterFailureKeepsLocalFileWithWarning() = runBlocking {
        val mp3 = AudioFixtures.mp3(128, 80)
        val failAudio = AtomicBoolean(true)
        LocalHttpServer { ex ->
            when (ex.requestURI.path) {
                "/audio" -> if (failAudio.get()) ex.respondStatus(403) else ex.respondBytes(mp3, contentType = "audio/mpeg")
                else -> ex.respondStatus(404)
            }
        }.use { server ->
            val root = tempRoot()
            val repo = settings()
            val exporter = CountingExporter { Result.failure(IOException("SAF 权限已失效")) }
            val ctrl = controller(root, MusicUrlResolver { _, _, _, _, _ -> Result.success(server.url("/audio")) }, repo, exporter = exporter)
            val id = ctrl.enqueue(song(durationMs = 2089), sourceChoices = listOf(SourceChoice("s1", "wy", "网易云", setOf(LxQuality.Q128))))
            val failed = awaitTask(ctrl, id) { it.status.isTerminal }
            assertEquals(DownloadStatus.ALL_EXHAUSTED, failed.status)
            assertTrue(failed.attempts.any { it.stage == "DOWNLOAD" && it.httpStatus == 403 })
            assertNull(failed.filePath)

            failAudio.set(false)
            ctrl.retryTask(id)
            val retried = awaitTask(ctrl, id) { it.status == DownloadStatus.SUCCESS || it.status == DownloadStatus.FALLBACK_USED }
            assertEquals(DownloadStatus.SUCCESS, retried.status, "warning=${retried.warning}")
            assertNotNull(retried.filePath)
            assertTrue(retried.filePath!!.startsWith(root.toString()), "export failed, keep local path: ${retried.filePath}")
            assertTrue(retried.warning!!.contains("导出到所选目录失败"), retried.warning!!)
            assertTrue(fs.exists(root / "out" / retried.fileName!!))
            ctrl.close()
        }
    }

    @Test
    fun enqueueManyAddsAllSongsOnceAndRunsInPlaylistOrder() = runBlocking {
        val root = tempRoot()
        val repo = settings { assertTrue(setLong(SettingKeys.CONCURRENCY, 1).isSuccess) }
        val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
        val ctrl = controller(
            root,
            MusicUrlResolver { _, _, _, info, _ ->
                val uid = ((info as kotlinx.serialization.json.JsonObject)["songmid"] as kotlinx.serialization.json.JsonPrimitive).content
                if (!seen.contains(uid)) seen.add(uid)
                Result.failure(RuntimeException("no url for test"))
            },
            repo,
        )
        val songs = listOf(song("u1", "第一首"), song("u2", "第二首"), song("u3", "第三首"))
        val ids = ctrl.enqueueMany(
            songs,
            preferredOrder = listOf(LxQuality.Q320),
            sourceChoices = listOf(SourceChoice("s1", "wy", "网易云", setOf(LxQuality.Q320))),
        )
        assertEquals(3, ids.size)
        // tasks 列表头部最新：批量入队按传入顺序执行，因此列表里是倒序
        assertEquals(setOf("u1", "u2", "u3"), ctrl.state.value.tasks.map { it.songUid }.toSet())
        assertEquals(listOf("u3", "u2", "u1"), ctrl.state.value.tasks.map { it.songUid })
        for (id in ids) awaitTask(ctrl, id) { it.status.isTerminal }
        assertEquals(listOf("u1", "u2", "u3"), seen.toList())
        ctrl.close()
    }

    @Test
    fun interruptedTaskRestoresFromHistoryAndResumesWithRangeThenCleansTemp() = runBlocking {
        val mp3 = AudioFixtures.mp3(320, 40)
        val split = mp3.size / 2
        LocalHttpServer { ex ->
            when (ex.requestURI.path) {
                "/audio" -> {
                    val range = ex.requestHeaders.getFirst("Range")
                    if (range == "bytes=$split-") {
                        ex.respondBytes(
                            mp3.copyOfRange(split, mp3.size),
                            status = 206,
                            contentType = "audio/mpeg",
                            extraHeaders = mapOf("Content-Range" to "bytes $split-${mp3.size - 1}/${mp3.size}"),
                        )
                    } else {
                        ex.respondBytes(mp3, contentType = "audio/mpeg")
                    }
                }
                else -> ex.respondStatus(404)
            }
        }.use { server ->
            val root = tempRoot()
            val taskId = "dl-resume-task1"
            // 模拟应用在下载中途被杀：历史里是未终态任务 + 续传上下文，磁盘上保留一半 .part
            val history = root / "data" / "download-history.json"
            val historyJson = """
                {"tasks":[{"id":"$taskId","songUid":"10001","title":"控制器测试曲","artists":["甲","乙"],"album":"测试专辑",
                "status":"DOWNLOADING","stage":"下载中","progressBytes":$split,"totalBytes":${mp3.size},
                "resumeState":{"song":{"uid":"10001","title":"控制器测试曲","artists":["甲","乙"],"album":"测试专辑","albumArtist":"甲",
                "durationMs":1044,"musicInfo":{"songmid":"10001","name":"控制器测试曲"}},
                "preferredOrder":["320k"],
                "sources":[{"scriptId":"s1","sourceKey":"wy","name":"网易云","qualities":["320k"]}]}}]}
            """.trimIndent()
            fs.write(history) { writeUtf8(historyJson) }
            val partDir = root / "tmp" / taskId
            fs.createDirectories(partDir)
            fs.write(partDir / "dl-10001-320k.part") { write(mp3, 0, split) }
            // 历史文件里的路径使用默认 tmp；保留文件路径一致
            val repo = settings()
            val ctrl = controller(root, MusicUrlResolver { _, _, _, _, _ -> Result.success(server.url("/audio")) }, repo)
            ctrl.initialize()
            val restored = ctrl.state.value.tasks.firstOrNull { it.id == taskId }
            assertNotNull(restored)
            assertEquals(DownloadStatus.CANCELLED, restored.status)
            assertFalse(restored.historyOnly, "interrupted task with resume state must stay resumable")
            assertNotNull(restored.resumeState)
            assertTrue(restored.warning!!.contains("断点"), "warning=${restored.warning}")

            ctrl.retryTask(taskId)
            val done = awaitTask(ctrl, taskId) { it.status == DownloadStatus.SUCCESS || it.status == DownloadStatus.FALLBACK_USED }
            assertEquals(DownloadStatus.SUCCESS, done.status, "warning=${done.warning} attempts=${done.attempts}")
            val audioReqs = server.requests.filter { it.path == "/audio" }
            assertEquals("bytes=$split-", audioReqs.first().header("Range"))
            assertTrue(done.attempts.any { it.stage == "DOWNLOAD" && it.ok && it.httpStatus == 206 && it.reason.contains("断点续传") }, "attempts=${done.attempts}")
            assertNull(done.resumeState, "resume state must be cleared after success")
            assertTrue(done.filePath != null && fs.exists(done.filePath!!.toPath()))
            // 任务成功后立即清理任务临时目录
            var tempClean = false
            repeat(60) {
                if (!fs.exists(partDir)) tempClean = true
                if (!tempClean) delay(30)
            }
            assertTrue(tempClean && fs.list(root / "tmp").isEmpty(), "task temp dir must be removed after success: ${fs.list(root / "tmp")}")
            ctrl.close()
        }
    }
}
