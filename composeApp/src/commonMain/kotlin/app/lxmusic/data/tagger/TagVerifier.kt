package app.lxmusic.data.tagger

import app.lxmusic.data.download.AudioContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path

/**
 * 独立标签核验（不依赖单一库回读）：
 * - L1 jaudiotagger 回读（辅助；严格模式下缺失视为失败）
 * - L2 纯 Kotlin 解析 ID3v2 帧 / FLAC Vorbis Comment / 图片字节
 * - L3 外部工具 metaflac / ffprobe（存在则执行，不存在必须记录 skipped）
 * - L4 音频负载区间 SHA-256 与 STREAMINFO 摘要前后一致
 */
class TagVerifier(
    private val externalTools: ExternalTagTools? = null,
    private val fileSystem: FileSystem = FileSystem.SYSTEM,
) {
    suspend fun verify(
        taggedFile: Path,
        payload: TagPayload,
        originalFingerprint: AudioFingerprint,
        l1: TagReadback?,
        l1Error: String? = null,
        mp3Separator: String = "/",
        writeLyrics: Boolean = true,
        strict: Boolean = true,
    ): VerificationReport {
        val checks = ArrayList<VerificationCheck>()
        val bytes = withContext(Dispatchers.Default) {
            fileSystem.read(taggedFile) { readByteArray() }
        }
        val container = originalFingerprint.container

        verifyL1(checks, container, payload, l1, l1Error, mp3Separator, writeLyrics, strict)
        val l2 = verifyL2(checks, bytes, container, payload, mp3Separator, writeLyrics)
        verifyL3(checks, taggedFile, container, payload)
        verifyL4(checks, bytes, originalFingerprint)

        val failed = checks.any { it.passed == false }
        val l2Ok = checks.any { it.layer == "L2" && it.passed == true }
        val l4Ok = checks.any { it.layer == "L4" && it.passed == true }
        return VerificationReport(passed = !failed && l2Ok && l4Ok && l2 != null, checks = checks)
    }

    private fun verifyL1(
        checks: MutableList<VerificationCheck>,
        container: AudioContainer,
        payload: TagPayload,
        l1: TagReadback?,
        l1Error: String?,
        separator: String,
        writeLyrics: Boolean,
        strict: Boolean,
    ) {
        if (l1 == null) {
            checks.add(
                VerificationCheck(
                    layer = "L1",
                    name = "jaudiotagger 回读",
                    passed = if (strict) false else null,
                    skipped = !strict,
                    detail = if (strict) "回读失败：${l1Error ?: "不可用"}" else "已跳过：${l1Error ?: "不可用"}",
                ),
            )
            return
        }
        checks.add(check("L1", "容器", l1.container == container, "期望 $container 实际 ${l1.container}"))
        checks.add(check("L1", "标题", l1.title == payload.title, "期望「${payload.title}」实际「${l1.title}」"))
        checks.add(check("L1", "专辑", l1.album.orEmpty() == payload.album, "期望「${payload.album}」实际「${l1.album}」"))
        if (!payload.albumArtist.isNullOrBlank()) {
            checks.add(check("L1", "专辑艺术家", l1.albumArtist == payload.albumArtist, "期望「${payload.albumArtist}」实际「${l1.albumArtist}」"))
        }
        checks.add(check("L1", "艺术家", l1.artists == payload.artists, "期望 ${payload.artists} 实际 ${l1.artists}"))
        if (container == AudioContainer.MP3) {
            checks.add(check("L1", "TPE1 帧数", l1.artistEntryTexts.size == 1, "实际 ${l1.artistEntryTexts.size} 个"))
        }
        if (writeLyrics && !payload.lyrics.isNullOrBlank()) {
            checks.add(check("L1", "歌词", containsLyricSnippet(l1.lyrics, payload.lyrics), "jaudiotagger 回读歌词为空或不匹配"))
        }
    }

    private fun verifyL2(
        checks: MutableList<VerificationCheck>,
        bytes: ByteArray,
        container: AudioContainer,
        payload: TagPayload,
        separator: String,
        writeLyrics: Boolean,
    ): TagReadback? {
        val rb = when (container) {
            AudioContainer.MP3 -> TagFormat.readId3(bytes)
            AudioContainer.FLAC -> TagFormat.readFlac(bytes)
        }
        if (rb == null) {
            checks.add(VerificationCheck("L2", "独立解析标签", passed = false, detail = "无法解析 ${container.name} 标签结构"))
            return null
        }
        checks.add(VerificationCheck("L2", "独立解析标签", passed = true, detail = "${container.name} 结构可解析"))
        checks.add(check("L2", "标题", rb.title == payload.title, "期望「${payload.title}」实际「${rb.title}」"))
        checks.add(check("L2", "专辑", rb.album.orEmpty() == payload.album, "期望「${payload.album}」实际「${rb.album}」"))
        if (!payload.albumArtist.isNullOrBlank()) {
            checks.add(check("L2", "专辑艺术家", rb.albumArtist == payload.albumArtist, "期望「${payload.albumArtist}」实际「${rb.albumArtist}」"))
        }
        when (container) {
            AudioContainer.MP3 -> {
                val expectedJoined = payload.artists.joinToString(separator)
                checks.add(
                    check(
                        "L2", "TPE1 单帧", rb.artistEntryTexts.size == 1,
                        "TPE1 帧数=${rb.artistEntryTexts.size}（必须为 1）",
                    ),
                )
                if (rb.artistEntryTexts.size == 1) {
                    checks.add(
                        check(
                            "L2", "TPE1 分隔符值", rb.artistEntryTexts[0] == expectedJoined,
                            "期望「$expectedJoined」实际「${rb.artistEntryTexts[0]}」",
                        ),
                    )
                }
                checks.add(check("L2", "艺术家列表", rb.artists == payload.artists, "期望 ${payload.artists} 实际 ${rb.artists}"))
            }
            AudioContainer.FLAC -> {
                checks.add(
                    check(
                        "L2", "ARTIST 条数", rb.artistEntryTexts.size == payload.artists.size,
                        "期望 ${payload.artists.size} 条，实际 ${rb.artistEntryTexts.size} 条：${rb.artistEntryTexts}",
                    ),
                )
                checks.add(
                    check(
                        "L2", "ARTIST 内容", rb.artistEntryTexts == payload.artists,
                        "期望 ${payload.artists} 实际 ${rb.artistEntryTexts}",
                    ),
                )
            }
        }
        if (writeLyrics && !payload.lyrics.isNullOrBlank()) {
            checks.add(check("L2", "歌词", containsLyricSnippet(rb.lyrics, payload.lyrics), "独立解析歌词缺失或不匹配"))
        }
        payload.cover?.let { cover ->
            val picChecks = rb.pictures.size == 1
            checks.add(VerificationCheck("L2", "封面条目唯一", passed = picChecks, detail = "图片条目数=${rb.pictures.size}"))
            if (picChecks) {
                val pic = rb.pictures[0]
                checks.add(check("L2", "封面类型", pic.pictureType == 3, "期望 3(FrontCover) 实际 ${pic.pictureType}"))
                checks.add(check("L2", "封面 MIME", normalizeMime(pic.mimeType) == normalizeMime(cover.mimeType), "期望 ${cover.mimeType} 实际 ${pic.mimeType}"))
                checks.add(check("L2", "封面字节", pic.data.contentEquals(cover.bytes), "期望 ${cover.bytes.size} 字节，实际 ${pic.data.size} 字节或内容不一致"))
            }
        }
        return rb
    }

    private suspend fun verifyL3(
        checks: MutableList<VerificationCheck>,
        taggedFile: Path,
        container: AudioContainer,
        payload: TagPayload,
    ) {
        if (externalTools == null) {
            checks.add(
                VerificationCheck("L3", "外部工具", passed = null, skipped = true, detail = "当前平台未启用外部工具检查"),
            )
            return
        }
        val tools = externalTools
        if (container == AudioContainer.FLAC) {
            val metaflac = runCatching { tools.metaflacList(taggedFile) }.getOrNull()
            when {
                metaflac == null || !metaflac.available -> checks.add(
                    VerificationCheck("L3", "metaflac --list", passed = null, skipped = true, detail = metaflac?.skippedReason ?: "metaflac 不可用"),
                )
                else -> {
                    val out = metaflac.output.orEmpty()
                    val ok = metaflac.exitCode == 0 && payload.artists.all { out.contains("ARTIST=$it") } && out.contains("TITLE=${payload.title}")
                    checks.add(VerificationCheck("L3", "metaflac --list", passed = ok, detail = if (ok) "退出码 0，ARTIST/TITLE 匹配" else "退出码 ${metaflac.exitCode} 或字段不匹配"))
                }
            }
        }
        val ffprobe = runCatching { tools.ffprobeFormat(taggedFile) }.getOrNull()
        when {
            ffprobe == null || !ffprobe.available -> checks.add(
                VerificationCheck("L3", "ffprobe", passed = null, skipped = true, detail = ffprobe?.skippedReason ?: "ffprobe 不可用"),
            )
            else -> {
                val out = ffprobe.output.orEmpty().lowercase()
                val expectedToken = if (container == AudioContainer.FLAC) "flac" else "mp3"
                val ok = ffprobe.exitCode == 0 && out.contains(expectedToken)
                checks.add(VerificationCheck("L3", "ffprobe", passed = ok, detail = if (ok) "退出码 0，容器=$expectedToken" else "退出码 ${ffprobe.exitCode}，输出=${out.take(80)}"))
            }
        }
    }

    private fun verifyL4(
        checks: MutableList<VerificationCheck>,
        bytes: ByteArray,
        original: AudioFingerprint,
    ) {
        val current = TagFormat.fingerprint(bytes)
        if (current == null) {
            checks.add(VerificationCheck("L4", "写后容器可解析", passed = false, detail = "写标签后无法解析音频容器"))
            return
        }
        checks.add(VerificationCheck("L4", "写后容器可解析", passed = true, detail = "${current.container.name} 音频负载 ${current.audioEnd - current.audioStart} 字节"))
        checks.add(check("L4", "容器未变", current.container == original.container, "原 ${original.container} 现 ${current.container}"))
        checks.add(
            check(
                "L4", "音频负载 SHA-256 一致", current.audioSha256 == original.audioSha256,
                "写前 ${original.audioSha256.take(16)}… 写后 ${current.audioSha256.take(16)}…",
            ),
        )
        if (original.streamInfoDigest != null) {
            checks.add(
                check(
                    "L4", "FLAC STREAMINFO 完整", current.streamInfoDigest == original.streamInfoDigest,
                    "STREAMINFO 摘要发生变化",
                ),
            )
        }
    }

    private fun containsLyricSnippet(actual: String?, expected: String): Boolean {
        if (actual.isNullOrBlank()) return false
        val snippet = expected.trim().lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(24).orEmpty()
        if (snippet.isEmpty()) return actual.isNotBlank()
        return actual.replace("\r\n", "\n").contains(snippet)
    }

    private fun normalizeMime(mime: String): String = when (mime.lowercase().trim()) {
        "image/jpg" -> "image/jpeg"
        else -> mime.lowercase().trim()
    }

    private fun check(layer: String, name: String, condition: Boolean, failureDetail: String): VerificationCheck =
        VerificationCheck(layer, name, passed = condition, detail = if (condition) "" else failureDetail)
}
