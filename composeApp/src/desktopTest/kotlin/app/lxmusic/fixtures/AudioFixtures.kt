package app.lxmusic.fixtures

import kotlin.random.Random

/** 测试用合成音频容器：合法 MPEG 帧 / FLAC STREAMINFO + 元数据块 + 占位音频负载。 */
object AudioFixtures {

    fun mp3(
        bitrateKbps: Int = 128,
        frames: Int = 80,
        id3v1: Boolean = false,
        id3v2Major: Int? = null,
    ): ByteArray {
        val bitrateIndex = when (bitrateKbps) {
            128 -> 9
            320 -> 14
            else -> error("unsupported bitrate $bitrateKbps")
        }
        val sampleRate = 44100
        val frameLength = 144 * bitrateKbps * 1000 / sampleRate
        val total = frameLength * frames
        val out = java.io.ByteArrayOutputStream()
        if (id3v2Major != null) {
            val header = byteArrayOf(
                'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(),
                id3v2Major.toByte(), 0, 0, 0, 0, 0, 0,
            )
            out.write(header)
        }
        for (i in 0 until frames) {
            val header = byteArrayOf(
                0xFF.toByte(),
                0xFB.toByte(),
                ((bitrateIndex shl 4) or (0 shl 2) or 0).toByte(),
                0x00,
            )
            out.write(header)
            val rest = ByteArray(frameLength - 4)
            // 轻微填充，避免全 0（不影响帧同步）
            if (rest.isNotEmpty()) rest[0] = (i and 0xFF).toByte()
            out.write(rest)
        }
        if (id3v1) {
            val tag = ByteArray(128)
            "TAG".forEachIndexed { idx, c -> tag[idx] = c.code.toByte() }
            out.write(tag)
        }
        check(out.size() == total + (if (id3v2Major != null) 10 else 0) + (if (id3v1) 128 else 0))
        return out.toByteArray()
    }

    fun flac(
        bitsPerSample: Int = 16,
        sampleRate: Int = 44100,
        channels: Int = 2,
        totalSamples: Long = 44100L * 3,
        audioPayloadBytes: Int = 40_000,
        paddingBlockBytes: Int = 0,
    ): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write("fLaC".toByteArray(Charsets.US_ASCII))
        val info = ByteArray(34)
        // min/max block size = 4096
        info[0] = 0x10; info[1] = 0x00; info[2] = 0x10; info[3] = 0x00
        // min/max frame size 0（未知）
        // sampleRate 20bit | channels-1 3bit | bits-1 5bit | totalSamples 36bit
        info[10] = ((sampleRate shr 12) and 0xFF).toByte()
        info[11] = ((sampleRate shr 4) and 0xFF).toByte()
        info[12] = (((sampleRate and 0x0F) shl 4) or (((channels - 1) and 0x07) shl 1) or (((bitsPerSample - 1) shr 4) and 0x01)).toByte()
        info[13] = ((((bitsPerSample - 1) and 0x0F) shl 4) or ((totalSamples ushr 32) and 0x0F).toInt()).toByte()
        info[14] = ((totalSamples ushr 24) and 0xFF).toByte()
        info[15] = ((totalSamples ushr 16) and 0xFF).toByte()
        info[16] = ((totalSamples ushr 8) and 0xFF).toByte()
        info[17] = (totalSamples and 0xFF).toByte()
        // md5 16 bytes 保持 0
        val hasPadding = paddingBlockBytes > 0
        writeBlock(out, type = 0, last = !hasPadding, data = info)
        if (hasPadding) {
            writeBlock(out, type = 1, last = true, data = ByteArray(paddingBlockBytes))
        }
        val payload = ByteArray(audioPayloadBytes) { i -> (i * 31 + 7).toByte() }
        out.write(payload)
        return out.toByteArray()
    }

    private fun writeBlock(out: java.io.ByteArrayOutputStream, type: Int, last: Boolean, data: ByteArray) {
        out.write((if (last) 0x80 else 0) or (type and 0x7F))
        out.write((data.size shr 16) and 0xFF)
        out.write((data.size shr 8) and 0xFF)
        out.write(data.size and 0xFF)
        out.write(data)
    }

    /** 带 JPEG 魔数的最小封面字节（仅用于标签往返，不做图像解码）。 */
    fun fakeJpeg(seed: Int = 1, size: Int = 1024): ByteArray {
        val rnd = Random(seed)
        val bytes = ByteArray(size)
        bytes[0] = 0xFF.toByte(); bytes[1] = 0xD8.toByte(); bytes[2] = 0xFF.toByte(); bytes[3] = 0xE0.toByte()
        for (i in 4 until size) bytes[i] = rnd.nextInt(256).toByte()
        bytes[size - 2] = 0xFF.toByte(); bytes[size - 1] = 0xD9.toByte()
        return bytes
    }

    fun fakePng(seed: Int = 2, size: Int = 800): ByteArray {
        val rnd = Random(seed)
        val bytes = ByteArray(size)
        val magic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        magic.copyInto(bytes)
        for (i in magic.size until size) bytes[i] = rnd.nextInt(256).toByte()
        return bytes
    }
}
