package app.lxmusic.data.download

import app.lxmusic.domain.LxQuality
import app.lxmusic.fixtures.AudioFixtures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AudioValidatorTest {

    @Test
    fun mp3ValidAndDowngradeDetection() {
        val mp3_128 = AudioFixtures.mp3(bitrateKbps = 128, frames = 80)
        val v128 = AudioValidator.validate(mp3_128, LxQuality.Q128)
        assertIs<AudioValidation.Valid>(v128, "128k fixture should be valid for 128k")
        assertTrue(v128.audio.bitrateKbps == 128)
        assertTrue(v128.audio.durationMs!! in 1900..2300)

        // 声明 320k 实际 128k：必须检出 Mismatch
        val mismatch = AudioValidator.validate(mp3_128, LxQuality.Q320)
        assertIs<AudioValidation.Mismatch>(mismatch)
        assertTrue(mismatch.reason.contains("128kbps"), mismatch.reason)

        val mp3_320 = AudioFixtures.mp3(bitrateKbps = 320, frames = 40)
        val v320 = AudioValidator.validate(mp3_320, LxQuality.Q320)
        assertIs<AudioValidation.Valid>(v320)
        assertEquals(320, v320.audio.bitrateKbps)
        // 声明 128k 实际 320k：更高满足
        assertIs<AudioValidation.Valid>(AudioValidator.validate(mp3_320, LxQuality.Q128))

        // 带 ID3v2 + ID3v1 的帧边界仍可解析
        val tagged = AudioFixtures.mp3(128, 80, id3v1 = true, id3v2Major = 3)
        val taggedValid = AudioValidator.validate(tagged, LxQuality.Q128)
        assertIs<AudioValidation.Valid>(taggedValid)
        assertEquals(128, taggedValid.audio.bitrateKbps)
        assertEquals(80, taggedValid.audio.frameCount)
    }

    @Test
    fun flacBitDepthCrossValidation() {
        val flac16 = AudioFixtures.flac(bitsPerSample = 16, totalSamples = 44100L * 3)
        val v16 = AudioValidator.validate(flac16, LxQuality.FLAC)
        assertIs<AudioValidation.Valid>(v16)
        assertEquals(16, v16.audio.bitDepth)
        assertEquals(44100, v16.audio.sampleRate)
        assertEquals(3000, v16.audio.durationMs)

        // 声明 24bit 实际 16bit：必须检出 Mismatch
        val mismatch = AudioValidator.validate(flac16, LxQuality.FLAC24)
        assertIs<AudioValidation.Mismatch>(mismatch)
        assertTrue(mismatch.reason.contains("16bit"), mismatch.reason)

        val flac24 = AudioFixtures.flac(bitsPerSample = 24, totalSamples = 44100L * 3)
        val v24 = AudioValidator.validate(flac24, LxQuality.FLAC24)
        assertIs<AudioValidation.Valid>(v24)
        assertEquals(24, v24.audio.bitDepth)
        // 声明 flac（16bit）实际 24bit 视为满足
        assertIs<AudioValidation.Valid>(AudioValidator.validate(flac24, LxQuality.FLAC))
    }

    @Test
    fun invalidAndDurationChecks() {
        val html = ("<!DOCTYPE html><html><body>403 Forbidden</body></html>" + " ".repeat(20000)).encodeToByteArray()
        assertIs<AudioValidation.Invalid>(AudioValidator.validate(html, LxQuality.Q320))

        val tiny = ByteArray(1024)
        assertIs<AudioValidation.Invalid>(AudioValidator.validate(tiny, LxQuality.Q128))

        val flac16 = AudioFixtures.flac(bitsPerSample = 16, totalSamples = 44100L * 3)
        // 元数据时长 240s，文件 3s：超过容差 → Mismatch
        val durationMismatch = AudioValidator.validate(flac16, LxQuality.FLAC, expectedDurationMs = 240_000)
        assertIs<AudioValidation.Mismatch>(durationMismatch)
        assertTrue(durationMismatch.reason.contains("时长"), durationMismatch.reason)
        // 接近的期望时长不应误报
        assertIs<AudioValidation.Valid>(AudioValidator.validate(flac16, LxQuality.FLAC, expectedDurationMs = 3100))
    }
}
