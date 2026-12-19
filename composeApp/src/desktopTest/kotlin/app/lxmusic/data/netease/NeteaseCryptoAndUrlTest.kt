package app.lxmusic.data.netease

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class NeteaseCryptoAndUrlTest {
    @Test
    fun weapiVectorMatchesIndependentOpenSslReferenceAndRsaIs256Hex() {
        val fixedKey = "abcdefghijklmnop"
        val payload = """{"s":"hello","type":1,"csrf_token":""}"""
        val result = WeapiCrypto.encrypt(payload, fixedKey)
        assertEquals(
            "5MjOCzZ9H0SCn6HoP41wqtk2wmpkRkJg0cYX9Ub7qDqvOXlB/yPhO54QVZLavZGXcanG26aEQSEeSVPhzGk4a0SuzwupmgoJBh1Pw3uyc+c=",
            result.params,
        )
        assertEquals(
            "d15a1683c992095d0c234c19966605c5c5964911268bbeda8cb8d08d834913e59d53b32358903a121b5fca784c1f5ae44951fd02524df58ecc98e52cc7cf8689b42c2e93ddf05b0592512d87f5960467e2f086c018849d76014d323500e30f13ef4cafbb0cf5a66731a3f1776c75ca35d0062dac70a3e33245afabcf47938487",
            result.encSecKey,
        )
        assertEquals(256, result.encSecKey.length)
        assertTrue(Regex("[0-9a-f]{256}").matches(result.encSecKey))

        // 随机 secretKey 路径：每次请求 encSecKey 也必须严格 256 hex（防 258 位回归）
        repeat(30) {
            val random = WeapiCrypto.encrypt(payload)
            assertEquals(256, random.encSecKey.length)
            assertTrue(Regex("[0-9a-f]{256}").matches(random.encSecKey))
            assertTrue(random.params.isNotEmpty())
        }
    }

    @Test
    fun playlistUrlParserSupportsFiveFormsAndUserLink() {
        val expectedId = 2081075687L
        val valid = listOf(
            "https://music.163.com/#/playlist?id=2081075687",
            "https://music.163.com/playlist?id=2081075687&userid=1357447670",
            "https://y.music.163.com/m/playlist?id=2081075687&creatorId=1357447670",
            "https://music.163.com/m/playlist?id=2081075687&creatorId=1357447670",
            "https://music.163.com/playlist/2081075687/1357447670/?userid=1357447670",
            "2081075687",
            "  https://music.163.com/#/playlist?id=2081075687  ",
        )
        valid.forEach { input ->
            val parsed = PlaylistUrlParser.parse(input)
            assertIs<PlaylistLink.Playlist>(parsed, "input=$input result=$parsed")
            assertEquals(expectedId, parsed.id)
        }

        val invalid = listOf(
            "https://music.163.com/song?id=3468201620",
            "https://music.163.com/#/song?id=3468201620",
            "https://music.163.com/album?id=123",
            "https://music.163.com/artist?id=123",
            "https://example.com/playlist?id=123",
            "https://music.163.com/playlist?id=abc",
            "https://music.163.com/playlist",
            "",
            "not a link",
        )
        invalid.forEach { input ->
            val parsed = PlaylistUrlParser.parse(input)
            assertIs<PlaylistLink.Invalid>(parsed, "input=$input should be invalid")
        }
        val songError = PlaylistUrlParser.parse("https://music.163.com/song?id=3468201620") as PlaylistLink.Invalid
        assertTrue(songError.reason.contains("只支持歌单"), songError.reason)
        assertFalse((PlaylistUrlParser.parse("https://music.163.com/album?id=1") as PlaylistLink.Invalid).reason.contains("playlist 链接"))
    }
}
