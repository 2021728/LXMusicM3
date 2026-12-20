package app.lxmusic.data.download

import app.lxmusic.data.script.LxHttpDefaults
import app.lxmusic.data.script.LxScriptException
import app.lxmusic.data.tagger.CoverArt
import app.lxmusic.data.tagger.JaudiotaggerTagBackend
import app.lxmusic.data.tagger.TagFormat
import app.lxmusic.data.tagger.TagVerifier
import app.lxmusic.data.tagger.TaggingPipeline
import app.lxmusic.domain.DownloadStatus
import app.lxmusic.domain.LxQuality
import app.lxmusic.domain.Song
import app.lxmusic.domain.SourceChoice
import app.lxmusic.domain.TagMismatchPolicy
import app.lxmusic.fixtures.AudioFixtures
import app.lxmusic.fixtures.LocalHttpServer
import app.lxmusic.fixtures.respondBytes
import app.lxmusic.fixtures.respondStatus
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadEngineTest {
    private val fs = FileSystem.SYSTEM

    private fun tempRoot(): Path {
        val dir = Files.createTempDirectory("lx-dl-test").toAbsolutePath().toString().toPath()
        fs.createDirectories(dir / "tmp")
        fs.createDirectories(dir / "out")
        return dir
    }

    private fun song(
        uid: String = "3468201620",
        title: String = "测试歌曲",
        artists: List<String> = listOf("歌手甲", "歌手乙"),
        album: String = "测试专辑",
        durationMs: Long? = 1044,
        coverUrl: String? = null,
    ): Song = Song(
        uid = uid,
        title = title,
        artists = artists,
        album = album,
        albumArtist = artists.first(),
        durationMs = durationMs,
        coverUrl = coverUrl,
        lyrics = null,
        musicInfo = buildJsonObject {
            put("songmid", uid)
            put("name", title)
        },
    )

    private fun config(
        root: Path,
        preferred: List<LxQuality> = listOf(LxQuality.FLAC24, LxQuality.FLAC, LxQuality.Q320, LxQuality.Q128),
        policy: TagMismatchPolicy = TagMismatchPolicy.FALLBACK_NEXT,
        retryCount: Int = 1,
        resolveTimeoutMs: Long = 3_000,
        verifyAction: String = "MANUAL",
        keepFailedTemp: Boolean = false,
        strictVerify: Boolean = true,
        coverSize: Int? = 640,
    ) = DownloadEngineConfig(
        preferredOrder = preferred,
        mismatchPolicy = policy,
        namingTemplate = "{artists} - {title} [{quality}]",
        mp3Separator = "/",
        writeLyrics = true,
        coverSize = coverSize,
        strictVerify = strictVerify,
        retryCount = retryCount,
        resolveTimeoutMs = resolveTimeoutMs,
        verifyFailureAction = verifyAction,
        keepFailedTemp = keepFailedTemp,
        outputDir = root / "out",
        tempDir = root / "tmp",
    )

    private fun engine(
        resolver: MusicUrlResolver,
    ): DownloadEngine {
        val tagger = TaggingPipeline(
            JaudiotaggerTagBackend(),
            TagVerifier(externalTools = null, fileSystem = fs),
            fs,
        )
        return DownloadEngine(resolver, OkHttpAudioFetcher(), OkHttpCoverFetcher(), tagger, fs)
    }

    private fun Map<String, List<String>>.firstIgnoreCase(name: String): String? =
        entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

    @Test
    fun normal320kDownloadTagsCoverLyricsAndRequestsHaveNoCookieWithUnifiedUa() = runBlocking {
        val cover = CoverArt(AudioFixtures.fakeJpeg(seed = 5, size = 1200), "image/jpeg")
        val mp3 = AudioFixtures.mp3(320, 40)
        LocalHttpServer { ex ->
            when (ex.requestURI.path) {
                "/audio/320.mp3" -> ex.respondBytes(mp3, contentType = "audio/mpeg")
                "/cover.jpg" -> ex.respondBytes(cover.bytes, contentType = "image/jpeg")
                else -> ex.respondStatus(404)
            }
        }.use { server ->
            val root = tempRoot()
            val resolver = MusicUrlResolver { _, _, quality, _, _ ->
                if (quality == LxQuality.Q320) Result.success(server.url("/audio/320.mp3")) else Result.failure(LxScriptException("no"))
            }
            val result = engine(resolver).execute(
                song = song(coverUrl = server.url("/cover.jpg")),
                sources = listOf(SourceChoice("s1", "wy", "网易云", setOf(LxQuality.Q320))),
                config = config(root, preferred = listOf(LxQuality.Q320)),
                lyricProvider = { "[00:00.00]测试歌词第一行\n[00:03.00]第二行" },
            )
            assertEquals(DownloadStatus.SUCCESS, result.status, "warning=${result.warning} attempts=${result.attempts}")
            assertEquals("320k", result.quality)
            val finalPath = assertNotNull(result.file).toPath()
            assertEquals("歌手甲, 歌手乙 - 测试歌曲 [320k].mp3", finalPath.name)
            assertTrue(fs.exists(finalPath))
            val bytes = fs.read(finalPath) { readByteArray() }
            val rb = TagFormat.readId3(bytes)!!
            assertEquals("测试歌曲", rb.title)
            assertEquals(listOf("歌手甲", "歌手乙"), rb.artists)
            assertEquals(1, rb.artistEntryTexts.size)
            assertEquals("歌手甲/歌手乙", rb.artistEntryTexts[0])
            assertEquals("歌手甲", rb.albumArtist)
            assertTrue(rb.lyrics!!.contains("[00:00.00]测试歌词第一行"))
            assertEquals(1, rb.pictures.size)
            assertContentEquals(cover.bytes, rb.pictures[0].data)
            assertNull(result.metadataWarning)

            // 请求头断言：音频与封面请求均不带 Cookie，统一 UA
            val audioReq = server.requests.first { it.path == "/audio/320.mp3" }
            assertNull(audioReq.headers.firstIgnoreCase("Cookie"), "audio request must not carry any cookie")
            assertEquals(LxHttpDefaults.USER_AGENT, audioReq.headers.firstIgnoreCase("User-Agent"))
            val coverReq = server.requests.first { it.path == "/cover.jpg" }
            assertNull(coverReq.headers.firstIgnoreCase("Cookie"))
            assertEquals(LxHttpDefaults.USER_AGENT, coverReq.headers.firstIgnoreCase("User-Agent"))

            // 无 .part/.tmp 残留
            assertTrue(fs.list(root / "tmp").isEmpty(), "tmp should be clean: ${fs.list(root / "tmp")}")
            assertTrue(fs.list(root / "out").none { it.name.endsWith(".tmp") })
        }
    }

    @Test
    fun htmlErrorPageAt320kFallsBackTo128k() = runBlocking {
        val html = ("<!DOCTYPE html><html><body><h1>403 Forbidden</h1></body></html>" + " ".repeat(20000)).encodeToByteArray()
        val mp3_128 = AudioFixtures.mp3(128, 80)
        LocalHttpServer { ex ->
            when (ex.requestURI.path) {
                "/320" -> ex.respondBytes(html, contentType = "text/html; charset=utf-8")
                "/128" -> ex.respondBytes(mp3_128, contentType = "audio/mpeg")
                else -> ex.respondStatus(404)
            }
        }.use { server ->
            val root = tempRoot()
            val resolver = MusicUrlResolver { _, _, quality, _, _ ->
                Result.success(server.url(if (quality == LxQuality.Q320) "/320" else "/128"))
            }
            val result = engine(resolver).execute(
                song = song(durationMs = 2089),
                sources = listOf(SourceChoice("s1", "wy", "网易云", setOf(LxQuality.Q320, LxQuality.Q128))),
                config = config(root, preferred = listOf(LxQuality.Q320, LxQuality.Q128)),
            )
            assertEquals(DownloadStatus.FALLBACK_USED, result.status, "warning=${result.warning} attempts=${result.attempts}")
            assertEquals("128k", result.quality)
            assertNotNull(result.file)
            val failed320 = result.attempts.filter { it.quality == "320k" && !it.ok }
            assertTrue(failed320.any { it.stage == "DOWNLOAD" && it.reason.contains("Content-Type") }, "attempts=$failed320")
            assertTrue(result.attempts.any { it.quality == "128k" && it.stage == "VALIDATE" && it.ok })
            assertEquals(1, server.requests.count { it.path == "/320" }, "HTML/4xx must not retry, go next quality directly")
            assertEquals(1, server.requests.count { it.path == "/128" })
        }
    }

    @Test
    fun http403And5xxRetryAndTimeoutSemantics() = runBlocking {
        val mp3_128 = AudioFixtures.mp3(128, 80)
        val flakyCalls = java.util.concurrent.atomic.AtomicInteger(0)
        LocalHttpServer { ex ->
            when (ex.requestURI.path) {
                "/flac24" -> ex.respondStatus(403)
                "/flac" -> ex.respondStatus(500)
                "/flaky320" -> {
                    if (flakyCalls.incrementAndGet() == 1) ex.respondStatus(500)
                    else ex.respondBytes(AudioFixtures.mp3(320, 40), contentType = "audio/mpeg")
                }
                "/slow" -> {
                    Thread.sleep(2500)
                    runCatching { ex.respondBytes(AudioFixtures.mp3(320, 40), contentType = "audio/mpeg") }
                }
                "/128" -> ex.respondBytes(mp3_128, contentType = "audio/mpeg")
                else -> ex.respondStatus(404)
            }
        }.use { server ->
            // 1) 403 不重试；5xx 同档重试一次后仍失败换档
            val root = tempRoot()
            val resolver = MusicUrlResolver { _, _, quality, _, _ ->
                Result.success(
                    server.url(
                        when (quality) {
                            LxQuality.FLAC24 -> "/flac24"
                            LxQuality.FLAC -> "/flac"
                            LxQuality.Q128 -> "/128"
                            else -> "/128"
                        },
                    ),
                )
            }
            val result = engine(resolver).execute(
                song = song(durationMs = 2089),
                sources = listOf(SourceChoice("s1", "wy", "网易云", setOf(LxQuality.FLAC24, LxQuality.FLAC, LxQuality.Q128))),
                config = config(root, preferred = listOf(LxQuality.FLAC24, LxQuality.FLAC, LxQuality.Q128), retryCount = 1),
            )
            assertEquals(DownloadStatus.FALLBACK_USED, result.status, "attempts=${result.attempts}")
            assertEquals("128k", result.quality)
            assertEquals(1, server.requests.count { it.path == "/flac24" }, "403 must not retry")
            assertEquals(2, server.requests.count { it.path == "/flac" }, "500 retried once (total 2)")
            assertEquals(1, server.requests.count { it.path == "/128" })

            // 2) 5xx 后重试成功，留在原档位
            val root2 = tempRoot()
            val resolver2 = MusicUrlResolver { _, _, _, _, _ -> Result.success(server.url("/flaky320")) }
            val retried = engine(resolver2).execute(
                song = song(durationMs = 1044),
                sources = listOf(SourceChoice("s1", "wy", "网易云", setOf(LxQuality.Q320))),
                config = config(root2, preferred = listOf(LxQuality.Q320), retryCount = 1),
            )
            assertEquals(DownloadStatus.SUCCESS, retried.status, "attempts=${retried.attempts}")
            assertEquals("320k", retried.quality)
            assertEquals(2, server.requests.count { it.path == "/flaky320" })

            // 3) 超时直接换档，不重试（超时阈值 1000ms）
            val root3 = tempRoot()
            val resolver3 = MusicUrlResolver { _, _, quality, _, _ ->
                Result.success(server.url(if (quality == LxQuality.Q320) "/slow" else "/128"))
            }
            val timed = engine(resolver3).execute(
                song = song(durationMs = 2089),
                sources = listOf(SourceChoice("s1", "wy", "网易云", setOf(LxQuality.Q320, LxQuality.Q128))),
                config = config(root3, preferred = listOf(LxQuality.Q320, LxQuality.Q128), resolveTimeoutMs = 1000, retryCount = 1),
            )
            assertEquals(DownloadStatus.FALLBACK_USED, timed.status, "attempts=${timed.attempts}")
            assertEquals("128k", timed.quality)
            assertTrue(timed.attempts.any { it.quality == "320k" && !it.ok && it.reason.contains("超时") }, "attempts=${timed.attempts}")
            assertEquals(1, server.requests.count { it.path == "/slow" }, "timeout must not retry same quality")
        }
    }

    @Test
    fun mismatchPolicyThreeWaysForFlac16DeclaredAsFlac24() = runBlocking {
        val flac16 = AudioFixtures.flac(bitsPerSample = 16, totalSamples = 44100L * 3)
        LocalHttpServer { ex ->
            when (ex.requestURI.path) {
                "/flac24-16bit" -> ex.respondBytes(flac16, contentType = "audio/flac")
                "/flac-16bit" -> ex.respondBytes(flac16, contentType = "audio/flac")
                else -> ex.respondStatus(404)
            }
        }.use { server ->
            val resolver = MusicUrlResolver { _, _, quality, _, _ ->
                Result.success(server.url(if (quality == LxQuality.FLAC24) "/flac24-16bit" else "/flac-16bit"))
            }
            val song = song(durationMs = 3000)

            // FALLBACK_NEXT：FLAC24 实际 16bit → 换到 FLAC 成功
            val root1 = tempRoot()
            val r1 = engine(resolver).execute(
                song,
                listOf(SourceChoice("s1", "wy", "网易云", setOf(LxQuality.FLAC24, LxQuality.FLAC))),
                config(root1, preferred = listOf(LxQuality.FLAC24, LxQuality.FLAC), policy = TagMismatchPolicy.FALLBACK_NEXT),
            )
            assertEquals(DownloadStatus.FALLBACK_USED, r1.status, "attempts=${r1.attempts}")
            assertEquals("flac", r1.quality)
            assertTrue(r1.attempts.any { it.quality == "flac24bit" && !it.ok && it.reason.contains("MISMATCH") && it.reason.contains("16bit") })

            // KEEP_WITH_WARNING：保留文件并带警告
            val root2 = tempRoot()
            val r2 = engine(resolver).execute(
                song,
                listOf(SourceChoice("s1", "wy", "网易云", setOf(LxQuality.FLAC24))),
                config(root2, preferred = listOf(LxQuality.FLAC24), policy = TagMismatchPolicy.KEEP_WITH_WARNING),
            )
            assertEquals(DownloadStatus.SUCCESS, r2.status, "warning=${r2.warning}")
            assertNotNull(r2.warning)
            assertTrue(r2.warning!!.contains("不一致"), r2.warning)
            assertTrue(fs.exists(r2.file!!.toPath()))

            // ABORT：终止下载，不产出文件
            val root3 = tempRoot()
            val r3 = engine(resolver).execute(
                song,
                listOf(SourceChoice("s1", "wy", "网易云", setOf(LxQuality.FLAC24, LxQuality.FLAC))),
                config(root3, preferred = listOf(LxQuality.FLAC24, LxQuality.FLAC), policy = TagMismatchPolicy.ABORT),
            )
            assertEquals(DownloadStatus.AUDIO_FAILED, r3.status)
            assertTrue(r3.warning!!.contains("终止"), r3.warning)
            assertNull(r3.file)
            assertTrue(fs.list(root3 / "out").isEmpty())
        }
    }

    @Test
    fun mp3Declared320kActual128kIsDetectedAndFallsBackTo128k() = runBlocking {
        val mp3_128 = AudioFixtures.mp3(128, 80)
        LocalHttpServer { ex ->
            when (ex.requestURI.path) {
                "/fake320" -> ex.respondBytes(mp3_128, contentType = "audio/mpeg")
                "/real128" -> ex.respondBytes(mp3_128, contentType = "audio/mpeg")
                else -> ex.respondStatus(404)
            }
        }.use { server ->
            val root = tempRoot()
            val resolver = MusicUrlResolver { _, _, quality, _, _ ->
                Result.success(server.url(if (quality == LxQuality.Q320) "/fake320" else "/real128"))
            }
            val result = engine(resolver).execute(
                song(durationMs = 2089),
                listOf(SourceChoice("s1", "wy", "网易云", setOf(LxQuality.Q320, LxQuality.Q128))),
                config(root, preferred = listOf(LxQuality.Q320, LxQuality.Q128)),
            )
            assertEquals(DownloadStatus.FALLBACK_USED, result.status, "attempts=${result.attempts}")
            assertEquals("128k", result.quality)
            assertTrue(
                result.attempts.any { it.quality == "320k" && !it.ok && it.reason.contains("128kbps") },
                "expected bitrate mismatch, attempts=${result.attempts}",
            )
        }
    }

    @Test
    fun allExhaustedAndMetadataWarningIsSeparateFromAudioFailure() = runBlocking {
        // 1) 全部 403 → ALL_EXHAUSTED
        LocalHttpServer { ex -> ex.respondStatus(403) }.use { server ->
            val root = tempRoot()
            val resolver = MusicUrlResolver { _, _, _, _, _ -> Result.success(server.url("/forbidden")) }
            val result = engine(resolver).execute(
                song(),
                listOf(SourceChoice("s1", "wy", "网易云", setOf(LxQuality.Q320, LxQuality.Q128))),
                config(root, preferred = listOf(LxQuality.Q320, LxQuality.Q128)),
            )
            assertEquals(DownloadStatus.ALL_EXHAUSTED, result.status)
            assertEquals(4, result.attempts.size, "each quality: 1 resolve ok + 1 download fail -> ${result.attempts}")
            assertNull(result.file)
            assertTrue(fs.list(root / "out").isEmpty())
            assertTrue(fs.list(root / "tmp").isEmpty(), "failed temp cleaned when keepFailedTemp=false")
        }

        // 2) 封面/歌词元数据失败 → 独立 metadataWarning，不影响音频下载与基础标签
        val mp3_128 = AudioFixtures.mp3(128, 80)
        LocalHttpServer { ex ->
            when (ex.requestURI.path) {
                "/audio" -> ex.respondBytes(mp3_128, contentType = "audio/mpeg")
                "/cover" -> ex.respondStatus(404)
                else -> ex.respondStatus(404)
            }
        }.use { server ->
            val root = tempRoot()
            val resolver = MusicUrlResolver { _, _, _, _, _ -> Result.success(server.url("/audio")) }
            val result = engine(resolver).execute(
                song(durationMs = 2089, coverUrl = server.url("/cover")),
                listOf(SourceChoice("s1", "wy", "网易云", setOf(LxQuality.Q128))),
                config(root, preferred = listOf(LxQuality.Q128)),
                lyricProvider = { throw IllegalStateException("歌词接口不可用") },
            )
            assertEquals(DownloadStatus.SUCCESS, result.status, "warning=${result.warning}")
            assertNull(result.warning, "audio download itself succeeded; no audio warning")
            val meta = assertNotNull(result.metadataWarning, "metadata failure must be reported separately")
            assertTrue(meta.contains("歌词获取失败") && meta.contains("封面获取失败"), meta)
            val finalBytes = fs.read(result.file!!.toPath()) { readByteArray() }
            val rb = TagFormat.readId3(finalBytes)!!
            assertTrue(rb.pictures.isEmpty())
            assertEquals("测试歌曲", rb.title)
            assertEquals(listOf("歌手甲", "歌手乙"), rb.artists)
        }
    }

    @Test
    fun rateLimitedSourceFallsOverToNextEnabledSource() = runBlocking {
        LocalHttpServer { ex ->
            when (ex.requestURI.path) {
                "/ok" -> ex.respondBytes(AudioFixtures.mp3(128, 80), contentType = "audio/mpeg")
                else -> ex.respondStatus(404)
            }
        }.use { server ->
            val root = tempRoot()
            val resolver = MusicUrlResolver { scriptId, sourceKey, _, _, _ ->
                when (scriptId) {
                    "scriptA" -> Result.failure(LxScriptException("RATE_LIMITED", "RATE_LIMITED"))
                    else -> Result.success(server.url("/ok"))
                }
            }
            val result = engine(resolver).execute(
                song(durationMs = 2089),
                listOf(
                    SourceChoice("scriptA", "wy", "网易云A", setOf(LxQuality.Q128)),
                    SourceChoice("scriptB", "tx", "QQ音乐", setOf(LxQuality.Q128)),
                ),
                config(root, preferred = listOf(LxQuality.Q128)),
            )
            assertEquals(DownloadStatus.FALLBACK_USED, result.status, "attempts=${result.attempts}")
            assertEquals("tx", result.sourceKey)
            assertEquals("scriptB", result.scriptId)
            assertTrue(result.attempts.any { it.sourceKey == "wy" && it.stage == "RESOLVE" && it.reason.contains("RATE_LIMITED") })
            // 换源后只有第二个源真正下载
            assertTrue(server.requests.count { it.path == "/ok" } == 1)
        }
    }

    @Test
    fun resumesPartialDownloadWithHttpRange206() = runBlocking {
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
            val uid = "3468201620"
            // 模拟上次中断遗留的断点：固定命名的 .part 包含前半段音频
            fs.write(root / "tmp" / "dl-$uid-320k.part") { write(mp3, 0, split) }
            val resolver = MusicUrlResolver { _, _, _, _, _ -> Result.success(server.url("/audio")) }
            val result = engine(resolver).execute(
                song(uid = uid, durationMs = 1044),
                listOf(SourceChoice("s1", "wy", "网易云", setOf(LxQuality.Q320))),
                config(root, preferred = listOf(LxQuality.Q320)),
            )
            assertEquals(DownloadStatus.SUCCESS, result.status, "warning=${result.warning} attempts=${result.attempts}")
            assertTrue(
                result.attempts.any { it.stage == "DOWNLOAD" && it.ok && it.httpStatus == 206 && it.reason.contains("断点续传") && it.reason.contains("$split") },
                "attempts=${result.attempts}",
            )
            val req = server.requests.first { it.path == "/audio" }
            assertEquals("bytes=$split-", req.header("Range"))
            assertNull(req.header("Cookie"), "audio resume request must not carry cookie")
            assertEquals(LxHttpDefaults.USER_AGENT, req.header("User-Agent"))
            val out = fs.read(result.file!!.toPath()) { readByteArray() }
            assertEquals("测试歌曲", TagFormat.readId3(out)!!.title)
            // 成功后立即清理临时目录
            assertTrue(fs.list(root / "tmp").isEmpty(), "temp must be cleaned after success: ${fs.list(root / "tmp")}")
        }
    }

    @Test
    fun serverIgnoringRangeFallsBackToFullOverwrite() = runBlocking {
        val mp3 = AudioFixtures.mp3(320, 40)
        val split = mp3.size / 2
        LocalHttpServer { ex ->
            when (ex.requestURI.path) {
                "/audio" -> ex.respondBytes(mp3, contentType = "audio/mpeg") // 忽略 Range，始终返回 200 完整内容
                else -> ex.respondStatus(404)
            }
        }.use { server ->
            val root = tempRoot()
            val uid = "3468201620"
            fs.write(root / "tmp" / "dl-$uid-320k.part") { write(mp3, 0, split) }
            val resolver = MusicUrlResolver { _, _, _, _, _ -> Result.success(server.url("/audio")) }
            val result = engine(resolver).execute(
                song(uid = uid, durationMs = 1044),
                listOf(SourceChoice("s1", "wy", "网易云", setOf(LxQuality.Q320))),
                config(root, preferred = listOf(LxQuality.Q320)),
            )
            assertEquals(DownloadStatus.SUCCESS, result.status, "warning=${result.warning} attempts=${result.attempts}")
            val req = server.requests.first { it.path == "/audio" }
            assertEquals("bytes=$split-", req.header("Range"))
            assertTrue(result.attempts.none { it.stage == "DOWNLOAD" && it.ok && it.reason.contains("断点续传") }, "server ignored range, fresh full download expected")
            assertTrue(fs.exists(result.file!!.toPath()))
            assertTrue(fs.list(root / "tmp").isEmpty())
        }
    }

    @Test
    fun interruptedStreamKeepsPartialAndAutoRetriesWithRange() = runBlocking {
        val mp3 = AudioFixtures.mp3(320, 40)
        val split = mp3.size / 2
        LocalHttpServer { ex ->
            when (ex.requestURI.path) {
                "/audio" -> {
                    val range = ex.requestHeaders.getFirst("Range")
                    if (range != null && range.startsWith("bytes=")) {
                        val start = range.removePrefix("bytes=").substringBefore('-').toIntOrNull() ?: 0
                        ex.respondBytes(
                            mp3.copyOfRange(start, mp3.size),
                            status = 206,
                            contentType = "audio/mpeg",
                            extraHeaders = mapOf("Content-Range" to "bytes $start-${mp3.size - 1}/${mp3.size}"),
                        )
                    } else {
                        // 第一次：声明完整 Content-Length，只发送一半后强制断开连接
                        ex.responseHeaders.set("Content-Type", "audio/mpeg")
                        ex.responseHeaders.set("Content-Length", mp3.size.toString())
                        ex.sendResponseHeaders(200, mp3.size.toLong())
                        ex.responseBody.write(mp3, 0, split)
                        ex.responseBody.flush()
                        ex.close()
                    }
                }
                else -> ex.respondStatus(404)
            }
        }.use { server ->
            val root = tempRoot()
            val resolver = MusicUrlResolver { _, _, _, _, _ -> Result.success(server.url("/audio")) }
            val result = engine(resolver).execute(
                song(uid = "3468201620", durationMs = 1044),
                listOf(SourceChoice("s1", "wy", "网易云", setOf(LxQuality.Q320))),
                config(root, preferred = listOf(LxQuality.Q320), retryCount = 1),
            )
            assertEquals(DownloadStatus.SUCCESS, result.status, "warning=${result.warning} attempts=${result.attempts}")
            val audioReqs = server.requests.filter { it.path == "/audio" }
            assertEquals(2, audioReqs.size, "expected one interrupted attempt + one resumed retry")
            assertNull(audioReqs[0].header("Range"))
            val range = audioReqs[1].header("Range")
            assertTrue(range != null && range.startsWith("bytes=") && !range.startsWith("bytes=0-"), "retry must resume with Range, got $range")
            assertTrue(
                result.attempts.any { it.stage == "DOWNLOAD" && !it.ok && it.reason.contains("断点") },
                "attempts=${result.attempts}",
            )
            assertTrue(
                result.attempts.any { it.stage == "DOWNLOAD" && it.ok && it.httpStatus == 206 && it.reason.contains("断点续传") },
                "attempts=${result.attempts}",
            )
            assertTrue(fs.exists(result.file!!.toPath()))
            assertTrue(fs.list(root / "tmp").isEmpty(), "temp must be cleaned after success: ${fs.list(root / "tmp")}")
        }
    }
}
