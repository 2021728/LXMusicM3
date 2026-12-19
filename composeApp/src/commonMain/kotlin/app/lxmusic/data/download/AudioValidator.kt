package app.lxmusic.data.download

import app.lxmusic.domain.LxQuality

enum class AudioContainer(val extension: String, val mimeType: String) {
    MP3("mp3", "audio/mpeg"),
    FLAC("flac", "audio/flac"),
}

data class FlacStreamInfo(
    val sampleRate: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val totalSamples: Long,
    val rawDigest: String,
)

data class ParsedAudio(
    val container: AudioContainer,
    val bitrateKbps: Int? = null,
    val sampleRate: Int? = null,
    val bitDepth: Int? = null,
    val durationMs: Long? = null,
    val frameCount: Int? = null,
    val vbr: Boolean = false,
    val flacInfo: FlacStreamInfo? = null,
    val audioOffset: Int = 0,
    val audioEnd: Int = 0,
    val sizeBytes: Int = 0,
)

sealed interface AudioValidation {
    /** 文件与声明档位一致（或实际更高）。 */
    data class Valid(val audio: ParsedAudio) : AudioValidation

    /** 文件是合法音频，但与声明档位不一致（按 TagMismatchPolicy 三选一处理）。 */
    data class Mismatch(val audio: ParsedAudio, val reason: String) : AudioValidation

    /** 不是可识别的合法音频（HTML/错误页/截断等），必须换档。 */
    data class Invalid(val reason: String) : AudioValidation
}

/**
 * 文件级音频校验（commonMain 纯 Kotlin）：
 * - MP3：跳过 ID3v2，解析 MPEG 帧头（版本/层/码率/采样率），按帧数计算时长与平均码率，交叉声明的 128k/320k；
 * - FLAC：校验 fLaC 魔数并解析 STREAMINFO 的采样率/声道/位深/总采样数，交叉声明 16bit/24bit；
 * - 通用：Content-Type/大小下限由下载层负责，这里再次做大小与时长一致性校验（拿不到期望时长则跳过该项，不伪造通过）。
 * 不涉及任何 VIP/账号音质权限判断。
 */
object AudioValidator {
    const val MIN_AUDIO_BYTES = 16 * 1024

    /** 与声明档位的基本大小门槛；仅用于拒绝明显错误的小文件/截断文件。 */
    fun minBytesFor(quality: LxQuality): Int = when (quality) {
        LxQuality.Q128 -> 16 * 1024
        LxQuality.Q320 -> 16 * 1024
        LxQuality.FLAC -> 32 * 1024
        LxQuality.FLAC24 -> 32 * 1024
    }

    fun validate(
        bytes: ByteArray,
        declared: LxQuality,
        expectedDurationMs: Long? = null,
    ): AudioValidation {
        if (bytes.size < MIN_AUDIO_BYTES) {
            return AudioValidation.Invalid("文件过小（${bytes.size} 字节），疑似错误页或被截断")
        }
        val parsed = parse(bytes) ?: return AudioValidation.Invalid("无法识别的音频格式（缺少可解析的 MP3/FLAC 文件头）")
        if (parsed.sizeBytes < minBytesFor(declared)) {
            return AudioValidation.Invalid("文件大小 ${parsed.sizeBytes} 字节低于 ${declared.lxKey} 档位下限")
        }
        val duration = parsed.durationMs
        if (duration != null && duration <= 0) {
            return AudioValidation.Invalid("解析出的音频时长为 0")
        }
        if (expectedDurationMs != null && expectedDurationMs > 0 && duration != null) {
            val tolerance = maxOf(15_000L, expectedDurationMs * 25 / 100)
            if (kotlin.math.abs(duration - expectedDurationMs) > tolerance) {
                return AudioValidation.Mismatch(
                    parsed,
                    "时长与元数据不一致（元数据 ${expectedDurationMs / 1000}s，文件约 ${duration / 1000}s）",
                )
            }
        }
        return when (declared) {
            LxQuality.Q128, LxQuality.Q320 -> validateMp3(parsed, declared)
            LxQuality.FLAC, LxQuality.FLAC24 -> validateFlac(parsed, declared)
        }
    }

    private fun validateMp3(parsed: ParsedAudio, declared: LxQuality): AudioValidation {
        if (parsed.container != AudioContainer.MP3) {
            return AudioValidation.Mismatch(parsed, "声明 ${declared.lxKey}（MP3）但文件实际为 ${parsed.container.name}")
        }
        val kbps = parsed.bitrateKbps ?: return AudioValidation.Invalid("无法从 MP3 帧头解析码率")
        val minKbps = when (declared) {
            LxQuality.Q320 -> 256
            LxQuality.Q128 -> 96
            else -> 0
        }
        if (kbps < minKbps) {
            return AudioValidation.Mismatch(parsed, "声明 ${declared.lxKey} 但文件实际码率约 ${kbps}kbps（低于阈值 ${minKbps}kbps）")
        }
        return AudioValidation.Valid(parsed)
    }

    private fun validateFlac(parsed: ParsedAudio, declared: LxQuality): AudioValidation {
        if (parsed.container != AudioContainer.FLAC) {
            return AudioValidation.Mismatch(parsed, "声明 ${declared.lxKey}（FLAC）但文件实际为 ${parsed.container.name}")
        }
        val info = parsed.flacInfo ?: return AudioValidation.Invalid("FLAC 缺少 STREAMINFO")
        val requiredBits = if (declared == LxQuality.FLAC24) 24 else 16
        if (info.bitsPerSample < requiredBits) {
            return AudioValidation.Mismatch(
                parsed,
                "声明 ${declared.lxKey} 但文件实际位深为 ${info.bitsPerSample}bit（低于 ${requiredBits}bit）",
            )
        }
        return AudioValidation.Valid(parsed)
    }

    fun parse(bytes: ByteArray): ParsedAudio? {
        if (bytes.size < 16) return null
        return when {
            bytes.startsWithAscii(0, "fLaC") -> parseFlac(bytes)
            bytes.startsWithAscii(0, "ID3") || looksLikeMp3Frame(bytes, 0) -> parseMp3(bytes)
            else -> {
                // 容忍少量前导空白/垃圾后出现帧同步的裸 MP3
                val start = skipId3v2(bytes) ?: 0
                var i = start
                val limit = minOf(bytes.size - 4, start + 4096)
                while (i < limit && !looksLikeMp3Frame(bytes, i)) i++
                if (i < limit) parseMp3(bytes, i) else null
            }
        }
    }

    // ---------------------------------------------------------------- MP3

    private data class Mp3FrameHeader(
        val bitrateKbps: Int,
        val sampleRate: Int,
        val channels: Int,
        val frameLength: Int,
        val samplesPerFrame: Int,
        val version: Int, // 1 = MPEG1, 2 = MPEG2, 25 = MPEG2.5
    )

    private fun parseMp3(bytes: ByteArray, forcedStart: Int? = null): ParsedAudio? {
        val size = bytes.size
        val start = forcedStart ?: skipId3v2AndLeadingGarbage(bytes) ?: return null
        val id3v1Start = if (size >= 128 && bytes.startsWithAscii(size - 128, "TAG")) size - 128 else size
        var pos = start
        var frames = 0
        var samples = 0L
        var sampleRate = 0
        var channels = 0
        var firstBitrate = 0
        var minBitrate = Int.MAX_VALUE
        var maxBitrate = 0
        var layerSum = 0
        val maxFrames = 500_000
        var lastFrameEnd = start
        while (pos + 4 <= id3v1Start && frames < maxFrames) {
            val h = parseMp3Header(bytes, pos) ?: break
            if (h.frameLength <= 0) break
            val next = pos + h.frameLength
            if (next > id3v1Start + 4) break
            if (frames == 0) {
                sampleRate = h.sampleRate
                channels = h.channels
                firstBitrate = h.bitrateKbps
            } else if (h.sampleRate != sampleRate) {
                break
            }
            if (h.bitrateKbps < minBitrate) minBitrate = h.bitrateKbps
            if (h.bitrateKbps > maxBitrate) maxBitrate = h.bitrateKbps
            samples += h.samplesPerFrame
            layerSum += h.version
            frames++
            pos = next
            lastFrameEnd = next
        }
        if (frames < 3 || sampleRate <= 0) return null
        val durationMs = samples * 1000L / sampleRate
        if (durationMs <= 0) return null
        val audioBytes = (lastFrameEnd - start).coerceAtLeast(1)
        val averageKbps = (audioBytes.toLong() * 8L / durationMs).toInt() // bytes*8 / ms = kbit/s
        val vbr = maxBitrate - minBitrate > 1
        // CBR 时以帧头码率为准；VBR 使用 文件大小/时长 估算的平均码率
        val effectiveKbps = if (vbr) averageKbps else firstBitrate
        return ParsedAudio(
            container = AudioContainer.MP3,
            bitrateKbps = effectiveKbps,
            sampleRate = sampleRate,
            bitDepth = null,
            durationMs = durationMs,
            frameCount = frames,
            vbr = vbr,
            audioOffset = start,
            audioEnd = id3v1Start,
            sizeBytes = size,
        ).also {
            // 保留字段避免未使用告警（平均码率可供诊断）
            if (averageKbps < 0) error("unreachable")
        }
    }

    private fun skipId3v2(bytes: ByteArray): Int? {
        if (bytes.size < 10 || !bytes.startsWithAscii(0, "ID3")) return null
        val major = bytes[3].toInt() and 0xFF
        if (major !in 2..4) return null
        val flags = bytes[5].toInt() and 0xFF
        val size = syncSafe(bytes, 6)
        var total = 10 + size
        if (major == 4 && (flags and 0x10) != 0) total += 10
        return if (total in 10..bytes.size) total else null
    }

    private fun skipId3v2AndLeadingGarbage(bytes: ByteArray): Int? {
        val afterTag = skipId3v2(bytes)
        if (afterTag != null) {
            var p = afterTag
            // ID3v2 之后可能有少量填充 0
            while (p + 4 <= bytes.size && bytes[p].toInt() == 0 && !looksLikeMp3Frame(bytes, p)) p++
            if (p + 4 <= bytes.size && looksLikeMp3Frame(bytes, p)) return p
            return afterTag
        }
        var p = 0
        val limit = minOf(bytes.size - 4, 4096)
        while (p < limit && !looksLikeMp3Frame(bytes, p)) p++
        return if (p < limit) p else null
    }

    private fun looksLikeMp3Frame(bytes: ByteArray, offset: Int): Boolean = parseMp3Header(bytes, offset) != null

    private val mpeg1Layer1 = intArrayOf(0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448)
    private val mpeg1Layer2 = intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384)
    private val mpeg1Layer3 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
    private val mpeg2Layer1 = intArrayOf(0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256)
    private val mpeg2Layer23 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)

    private fun parseMp3Header(bytes: ByteArray, offset: Int): Mp3FrameHeader? {
        if (offset + 4 > bytes.size) return null
        val b0 = bytes[offset].toInt() and 0xFF
        val b1 = bytes[offset + 1].toInt() and 0xFF
        val b2 = bytes[offset + 2].toInt() and 0xFF
        val b3 = bytes[offset + 3].toInt() and 0xFF
        if (b0 != 0xFF || (b1 and 0xE0) != 0xE0) return null
        val versionBits = (b1 shr 3) and 0x03
        if (versionBits == 1) return null
        val layerBits = (b1 shr 1) and 0x03
        if (layerBits == 0) return null
        val layer = 4 - layerBits // 1,2,3
        val bitrateIndex = (b2 shr 4) and 0x0F
        if (bitrateIndex == 0 || bitrateIndex == 15) return null
        val sampleRateIndex = (b2 shr 2) and 0x03
        if (sampleRateIndex == 3) return null
        val padding = (b2 shr 1) and 0x01
        val version = when (versionBits) {
            3 -> 1
            2 -> 2
            0 -> 25
            else -> return null
        }
        val sampleRate = when (version) {
            1 -> intArrayOf(44100, 48000, 32000)[sampleRateIndex]
            2 -> intArrayOf(22050, 24000, 16000)[sampleRateIndex]
            else -> intArrayOf(11025, 12000, 8000)[sampleRateIndex]
        }
        val bitrateKbps = when {
            version == 1 && layer == 1 -> mpeg1Layer1[bitrateIndex]
            version == 1 && layer == 2 -> mpeg1Layer2[bitrateIndex]
            version == 1 && layer == 3 -> mpeg1Layer3[bitrateIndex]
            layer == 1 -> mpeg2Layer1[bitrateIndex]
            else -> mpeg2Layer23[bitrateIndex]
        }
        if (bitrateKbps <= 0) return null
        val bitrate = bitrateKbps * 1000
        val frameLength = when {
            layer == 1 -> (12 * bitrate / sampleRate + padding) * 4
            layer == 2 -> 144 * bitrate / sampleRate + padding
            version == 1 -> 144 * bitrate / sampleRate + padding
            else -> 72 * bitrate / sampleRate + padding
        }
        if (frameLength < 24) return null
        val samplesPerFrame = when {
            layer == 1 -> 384
            layer == 2 -> 1152
            version == 1 -> 1152
            else -> 576
        }
        val channelMode = (b3 shr 6) and 0x03
        val channels = if (channelMode == 3) 1 else 2
        return Mp3FrameHeader(bitrateKbps, sampleRate, channels, frameLength, samplesPerFrame, version)
    }

    // ---------------------------------------------------------------- FLAC

    private fun parseFlac(bytes: ByteArray): ParsedAudio? {
        if (!bytes.startsWithAscii(0, "fLaC")) return null
        var pos = 4
        var streamInfo: FlacStreamInfo? = null
        var last = false
        var guard = 0
        while (pos + 4 <= bytes.size && guard++ < 1024) {
            val header = bytes[pos].toInt() and 0xFF
            last = (header and 0x80) != 0
            val type = header and 0x7F
            val length = ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
                (bytes[pos + 3].toInt() and 0xFF)
            val dataStart = pos + 4
            if (dataStart + length > bytes.size) return null
            if (type == 0) {
                if (length < 34) return null
                val d = dataStart
                val sampleRate = ((bytes[d + 10].toInt() and 0xFF) shl 12) or
                    ((bytes[d + 11].toInt() and 0xFF) shl 4) or
                    ((bytes[d + 12].toInt() and 0xFF) ushr 4)
                val channels = (((bytes[d + 12].toInt() and 0xFF) ushr 1) and 0x07) + 1
                val bitsPerSample = ((((bytes[d + 12].toInt() and 0x01) shl 4)) or
                    ((bytes[d + 13].toInt() and 0xFF) ushr 4)) + 1
                val totalSamples = ((bytes[d + 13].toLong() and 0x0FL) shl 32) or
                    ((bytes[d + 14].toLong() and 0xFFL) shl 24) or
                    ((bytes[d + 15].toLong() and 0xFFL) shl 16) or
                    ((bytes[d + 16].toLong() and 0xFFL) shl 8) or
                    (bytes[d + 17].toLong() and 0xFFL)
                if (sampleRate <= 0) return null
                streamInfo = FlacStreamInfo(
                    sampleRate = sampleRate,
                    channels = channels,
                    bitsPerSample = bitsPerSample,
                    totalSamples = totalSamples,
                    rawDigest = sha256Hex(bytes, d, d + 34),
                )
            }
            pos = dataStart + length
            if (last) break
        }
        val info = streamInfo ?: return null
        if (!last) return null
        var audioEnd = bytes.size
        if (audioEnd - 128 >= pos && bytes.startsWithAscii(audioEnd - 128, "TAG")) audioEnd -= 128
        val durationMs = if (info.totalSamples > 0) info.totalSamples * 1000L / info.sampleRate else null
        return ParsedAudio(
            container = AudioContainer.FLAC,
            bitrateKbps = null,
            sampleRate = info.sampleRate,
            bitDepth = info.bitsPerSample,
            durationMs = durationMs,
            frameCount = null,
            vbr = true,
            flacInfo = info,
            audioOffset = pos,
            audioEnd = audioEnd,
            sizeBytes = bytes.size,
        )
    }

    // ---------------------------------------------------------------- helpers

    internal fun syncSafe(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0x7F) shl 21) or
            ((bytes[offset + 1].toInt() and 0x7F) shl 14) or
            ((bytes[offset + 2].toInt() and 0x7F) shl 7) or
            (bytes[offset + 3].toInt() and 0x7F)

    internal fun sha256Hex(bytes: ByteArray, start: Int, endExclusive: Int): String {
        val sink = okio.HashingSink.sha256(okio.blackholeSink())
        var pos = start
        val buffer = okio.Buffer()
        while (pos < endExclusive) {
            val chunk = minOf(64 * 1024, endExclusive - pos)
            buffer.write(bytes, pos, chunk)
            sink.write(buffer, chunk.toLong())
            pos += chunk
        }
        sink.flush()
        sink.close()
        return sink.hash.hex()
    }

    private fun ByteArray.startsWithAscii(offset: Int, text: String): Boolean {
        if (offset < 0 || offset + text.length > size) return false
        for (i in text.indices) {
            if (this[offset + i].toInt() and 0xFF != text[i].code) return false
        }
        return true
    }
}
