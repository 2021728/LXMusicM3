package app.lxmusic.data.tagger

import app.lxmusic.data.download.AudioContainer
import app.lxmusic.fixtures.AudioFixtures
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TaggingPipelineTest {
    private val fs = FileSystem.SYSTEM

    private fun tempDir(): Path = Files.createTempDirectory("lx-tag-test").toAbsolutePath().toString().toPath()

    private fun payload(artists: List<String> = listOf("周杰伦", "费玉清"), cover: CoverArt? = null): TagPayload =
        TagPayload(
            title = "千里之外",
            artists = artists,
            album = "依然范特西",
            albumArtist = artists.first(),
            lyrics = "[00:00.00]屋檐如悬崖\n[00:05.00]风铃如沧海",
            cover = cover,
        )

    private fun pipeline(
        backend: TagBackend = JaudiotaggerTagBackend(),
        tools: ExternalTagTools? = FakeUnavailableTools,
    ): TaggingPipeline = TaggingPipeline(backend, TagVerifier(tools, fs), fs)

    private fun leftoverTmp(dir: Path): List<String> =
        fs.list(dir).filter { it.name.endsWith(".tmp") }.map { it.name }

    @Test
    fun mp3MultiArtistSingleTpe1CoverAndLyricsPassIndependentVerification() = runBlocking {
        val root = tempDir()
        val tmp = root / "tmp"; val out = root / "out"; val work = root / "work"
        fs.createDirectories(tmp); fs.createDirectories(out); fs.createDirectories(work)
        val original = work / "dl.mp3"
        fs.write(original) { write(AudioFixtures.mp3(320, 40)) }
        val cover = CoverArt(AudioFixtures.fakeJpeg(seed = 7, size = 1500), "image/jpeg")
        val p = payload(cover = cover)

        val outcome = pipeline().tagAndPlace(
            downloadedFile = original,
            outputDir = out,
            baseName = "周杰伦, 费玉清 - 千里之外 [320k]",
            payload = p,
            mp3Separator = "/",
            writeLyrics = true,
            strictVerify = true,
            deleteOriginalOnSuccess = true,
        )
        assertIs<TaggingOutcome.Success>(outcome, "expected success but was $outcome")
        val final = outcome.finalFile
        assertTrue(fs.exists(final))
        assertEquals("mp3", final.name.substringAfterLast('.'))
        assertFalse(fs.exists(original), "success should delete original temp download")
        assertTrue(leftoverTmp(work).isEmpty(), "no .tmp in work: ${leftoverTmp(work)}")
        assertTrue(leftoverTmp(out).isEmpty(), "no .tmp in out")

        val bytes = fs.read(final) { readByteArray() }
        val rb = TagFormat.readId3(bytes)!!
        assertEquals(AudioContainer.MP3, rb.container)
        assertEquals("千里之外", rb.title)
        assertEquals("依然范特西", rb.album)
        assertEquals("周杰伦", rb.albumArtist)
        assertEquals(1, rb.artistEntryTexts.size, "must be a single TPE1 frame")
        assertEquals("周杰伦/费玉清", rb.artistEntryTexts[0])
        assertEquals(listOf("周杰伦", "费玉清"), rb.artists)
        assertTrue(rb.lyrics!!.contains("[00:00.00]屋檐如悬崖"))
        assertEquals(1, rb.pictures.size)
        assertEquals(3, rb.pictures[0].pictureType)
        assertEquals("image/jpeg", rb.pictures[0].mimeType)
        assertContentEquals(cover.bytes, rb.pictures[0].data)

        // L1 jaudiotagger 回读
        val l1 = JaudiotaggerTagBackend().readBack(final, "/")
        assertEquals("千里之外", l1.title)
        assertEquals(listOf("周杰伦", "费玉清"), l1.artists)
        assertEquals(1, l1.artistEntryTexts.size)
        assertTrue(outcome.report.passed)
        assertTrue(outcome.report.checks.any { it.layer == "L1" && it.passed == true })
        assertTrue(outcome.report.checks.any { it.layer == "L2" && it.passed == true })
        assertTrue(outcome.report.checks.any { it.layer == "L4" && it.passed == true })
    }

    @Test
    fun flacRepeatedArtistEntriesAndCoverRoundTrip() = runBlocking {
        val root = tempDir()
        val tmp = root / "tmp"; val out = root / "out"; val work = root / "work"
        fs.createDirectories(tmp); fs.createDirectories(out); fs.createDirectories(work)
        val original = work / "dl.flac"
        fs.write(original) { write(AudioFixtures.flac(bitsPerSample = 24, totalSamples = 44100L * 3)) }
        val cover = CoverArt(AudioFixtures.fakePng(seed = 11, size = 1200), "image/png")
        val p = payload(artists = listOf("塞壬唱片-MSR", "Adam Gubman"), cover = cover)

        val outcome = pipeline().tagAndPlace(
            downloadedFile = original,
            outputDir = out,
            baseName = "flac-test",
            payload = p,
            mp3Separator = "/",
            writeLyrics = true,
            strictVerify = true,
            deleteOriginalOnSuccess = true,
        )
        assertIs<TaggingOutcome.Success>(outcome, "expected success but was $outcome")
        val bytes = fs.read(outcome.finalFile) { readByteArray() }
        val rb = TagFormat.readFlac(bytes)!!
        assertEquals("千里之外", rb.title)
        assertEquals("依然范特西", rb.album)
        assertEquals(listOf("塞壬唱片-MSR", "Adam Gubman"), rb.artistEntryTexts, "FLAC must contain one ARTIST per artist")
        assertEquals(2, rb.artistEntryTexts.size)
        assertEquals("塞壬唱片-MSR", rb.albumArtist)
        assertTrue(rb.lyrics!!.contains("[00:00.00]屋檐如悬崖"))
        assertEquals(1, rb.pictures.size)
        assertEquals(3, rb.pictures[0].pictureType)
        assertEquals("image/png", rb.pictures[0].mimeType)
        assertContentEquals(cover.bytes, rb.pictures[0].data)
        assertTrue(outcome.report.passed, outcome.report.summary())

        // jaudiotagger 回读应为两条 ARTIST（若高层不保留，测试会暴露并需要降级）
        val l1 = JaudiotaggerTagBackend().readBack(outcome.finalFile, "/")
        assertEquals(listOf("塞壬唱片-MSR", "Adam Gubman"), l1.artists)
        assertEquals(2, l1.artistEntryTexts.size)
    }

    @Test
    fun id3v24KeepsVersionAndRewritingCleansOldFieldsAndCover() = runBlocking {
        val root = tempDir()
        val out = root / "out"; val work = root / "work"
        fs.createDirectories(out); fs.createDirectories(work)
        val v24Input = work / "v24.mp3"
        fs.write(v24Input) { write(AudioFixtures.mp3(320, 40, id3v2Major = 4)) }
        val cover1 = CoverArt(AudioFixtures.fakeJpeg(seed = 3, size = 900), "image/jpeg")
        val first = pipeline().tagAndPlace(
            v24Input, out, "first", payload(artists = listOf("A", "B"), cover = cover1), "/", true, true, deleteOriginalOnSuccess = false,
        )
        assertIs<TaggingOutcome.Success>(first, "$first")
        val header = TagFormat.id3Header(fs.read(first.finalFile) { readByteArray() })!!
        assertEquals(4, header.major, "existing ID3v2.4 must be kept")

        // 用已带标签和封面的文件再次写入（单艺术家、新封面）
        val secondFile = work / "second.mp3"
        fs.copy(first.finalFile, secondFile)
        val cover2 = CoverArt(AudioFixtures.fakeJpeg(seed = 9, size = 1100), "image/jpeg")
        val second = pipeline().tagAndPlace(
            secondFile, out, "second", payload(artists = listOf("独唱者"), cover = cover2), "/", true, true, deleteOriginalOnSuccess = true,
        )
        assertIs<TaggingOutcome.Success>(second, "$second")
        val bytes = fs.read(second.finalFile) { readByteArray() }
        assertEquals(4, TagFormat.id3Header(bytes)!!.major)
        val rb = TagFormat.readId3(bytes)!!
        assertEquals(1, rb.artistEntryTexts.size)
        assertEquals("独唱者", rb.artists.single())
        assertEquals(1, rb.pictures.size, "old APIC must be cleaned, not stacked")
        assertContentEquals(cover2.bytes, rb.pictures[0].data)
    }

    @Test
    fun flacRewritingCleansOldCommentsAndCover() = runBlocking {
        val root = tempDir()
        val out = root / "out"; val work = root / "work"
        fs.createDirectories(out); fs.createDirectories(work)
        val first = work / "first.flac"
        fs.write(first) { write(AudioFixtures.flac(16, totalSamples = 44100L * 3)) }
        val cover1 = CoverArt(AudioFixtures.fakePng(1, 600), "image/png")
        val o1 = pipeline().tagAndPlace(first, out, "f1", payload(artists = listOf("A", "B", "C"), cover = cover1), "/", true, true, deleteOriginalOnSuccess = false)
        assertIs<TaggingOutcome.Success>(o1, "$o1")
        val second = work / "second.flac"
        fs.copy(o1.finalFile, second)
        val cover2 = CoverArt(AudioFixtures.fakePng(2, 700), "image/png")
        val o2 = pipeline().tagAndPlace(second, out, "f2", payload(artists = listOf("新歌手"), cover = cover2), "/", true, true, deleteOriginalOnSuccess = true)
        assertIs<TaggingOutcome.Success>(o2, "$o2")
        val rb = TagFormat.readFlac(fs.read(o2.finalFile) { readByteArray() })!!
        assertEquals(listOf("新歌手"), rb.artistEntryTexts)
        assertEquals(1, rb.pictures.size)
        assertContentEquals(cover2.bytes, rb.pictures[0].data)
    }

    @Test
    fun brokenWriterIsDetectedAndOriginalFileIsUntouched() = runBlocking {
        val root = tempDir()
        val out = root / "out"; val work = root / "work"
        fs.createDirectories(out); fs.createDirectories(work)
        val original = work / "dl.mp3"
        fs.write(original) { write(AudioFixtures.mp3(320, 40)) }
        val before = fs.read(original) { readByteArray() }
        val beforeHash = TagFormat.fingerprint(before)!!.audioSha256
        val real = JaudiotaggerTagBackend()
        // 故意写错字段（标题错误、丢掉第二个艺术家）的假 Writer
        val faulty = object : TagBackend {
            override suspend fun write(file: Path, payload: TagPayload, mp3Separator: String, writeLyrics: Boolean) {
                real.write(file, payload.copy(title = "WRONG TITLE", artists = payload.artists.take(1)), mp3Separator, writeLyrics)
            }
            override suspend fun readBack(file: Path, mp3Separator: String): TagReadback = real.readBack(file, mp3Separator)
        }
        val outcome = pipeline(backend = faulty).tagAndPlace(
            original, out, "broken", payload(cover = CoverArt(AudioFixtures.fakeJpeg(), "image/jpeg")), "/", true, true, deleteOriginalOnSuccess = true,
        )
        assertIs<TaggingOutcome.VerifyFailed>(outcome)
        assertTrue(outcome.report.checks.any { it.layer == "L2" && it.passed == false })
        // 原文件字节完全未变，仍可播放/解析；临时副本清理干净
        val after = fs.read(original) { readByteArray() }
        assertContentEquals(before, after)
        assertEquals(beforeHash, TagFormat.fingerprint(after)!!.audioSha256)
        assertTrue(leftoverTmp(work).isEmpty(), "tmp leftovers: ${leftoverTmp(work)}")
        assertTrue(fs.list(out).isEmpty(), "nothing should be written to output on failure")
    }

    @Test
    fun corruptingWriterLeavingTruncatedWorkCopyKeepsOriginalIntact() = runBlocking {
        val root = tempDir()
        val out = root / "out"; val work = root / "work"
        fs.createDirectories(out); fs.createDirectories(work)
        val original = work / "dl.flac"
        fs.write(original) { write(AudioFixtures.flac(16, totalSamples = 44100L * 3)) }
        val before = fs.read(original) { readByteArray() }
        val destructive = object : TagBackend {
            override suspend fun write(file: Path, payload: TagPayload, mp3Separator: String, writeLyrics: Boolean) {
                val bytes = fs.read(file) { readByteArray() }
                fs.write(file) { write(bytes.copyOfRange(0, bytes.size - 5000)) } // 截断音频负载
            }
            override suspend fun readBack(file: Path, mp3Separator: String): TagReadback = error("cannot read")
        }
        val outcome = pipeline(backend = destructive).tagAndPlace(original, out, "broken-flac", payload(), "/", true, false, true)
        assertIs<TaggingOutcome.VerifyFailed>(outcome, "truncated work copy must fail L4 even in non-strict mode: $outcome")
        assertContentEquals(before, fs.read(original) { readByteArray() })
        assertTrue(leftoverTmp(work).isEmpty())
        assertTrue(fs.list(out).isEmpty())
    }

    @Test
    fun externalToolsSkippedOrPassedAreRecordedHonestly() = runBlocking {
        val root = tempDir()
        val out = root / "out"; val work = root / "work"
        fs.createDirectories(out); fs.createDirectories(work)
        val original = work / "dl.flac"
        fs.write(original) { write(AudioFixtures.flac(16, totalSamples = 44100L * 3)) }
        val payload = payload(artists = listOf("甲", "乙"), cover = null)

        val skipped = pipeline(tools = FakeUnavailableTools).tagAndPlace(original, out, "skip", payload, "/", true, true, false)
        assertIs<TaggingOutcome.Success>(skipped, "$skipped")
        val l3Skipped = skipped.report.checks.filter { it.layer == "L3" }
        assertTrue(l3Skipped.isNotEmpty())
        assertTrue(l3Skipped.all { it.skipped && it.passed == null }, "unavailable tools must be skipped, not passed: $l3Skipped")

        // 重新复制原文件，用“可用”假工具再次写入
        val original2 = work / "dl2.flac"
        fs.write(original2) { write(AudioFixtures.flac(16, totalSamples = 44100L * 3)) }
        val fakeTools = object : ExternalTagTools {
            override suspend fun metaflacList(file: Path) = ExternalToolOutcome(
                "metaflac", available = true, exitCode = 0,
                output = "comment[0]: ARTIST=甲\ncomment[1]: ARTIST=乙\ncomment[2]: TITLE=千里之外",
            )
            override suspend fun ffprobeFormat(file: Path) = ExternalToolOutcome("ffprobe", available = true, exitCode = 0, output = "flac")
        }
        val passed = pipeline(tools = fakeTools).tagAndPlace(original2, out, "pass", payload, "/", true, true, false)
        assertIs<TaggingOutcome.Success>(passed, "$passed")
        assertTrue(passed.report.checks.filter { it.layer == "L3" }.all { it.passed == true && !it.skipped })
    }

    @Test
    fun audioPayloadHashStableAcrossMp3AndFlacTagging() = runBlocking {
        val root = tempDir()
        val out = root / "out"; val work = root / "work"
        fs.createDirectories(out); fs.createDirectories(work)
        listOf("a.mp3" to AudioFixtures.mp3(320, 40), "a.flac" to AudioFixtures.flac(16, totalSamples = 44100L * 3)).forEach { (name, bytes) ->
            val file = work / name
            fs.write(file) { write(bytes) }
            val before = TagFormat.fingerprint(bytes)!!
            val outcome = pipeline().tagAndPlace(file, out, name, payload(cover = CoverArt(AudioFixtures.fakeJpeg(), "image/jpeg")), "/", true, true, false)
            assertIs<TaggingOutcome.Success>(outcome, "$name -> $outcome")
            val afterBytes = fs.read(outcome.finalFile) { readByteArray() }
            val after = TagFormat.fingerprint(afterBytes)!!
            assertEquals(before.audioSha256, after.audioSha256, "$name audio hash must not change")
            assertEquals(before.container, after.container)
            assertEquals(before.streamInfoDigest, after.streamInfoDigest)
            assertEquals(before.audioEnd - before.audioStart, after.audioEnd - after.audioStart)
        }
    }

    private object FakeUnavailableTools : ExternalTagTools {
        override suspend fun metaflacList(file: Path) = ExternalToolOutcome("metaflac", available = false, skippedReason = "metaflac 不在 PATH 中")
        override suspend fun ffprobeFormat(file: Path) = ExternalToolOutcome("ffprobe", available = false, skippedReason = "ffprobe 不在 PATH 中")
    }
}
