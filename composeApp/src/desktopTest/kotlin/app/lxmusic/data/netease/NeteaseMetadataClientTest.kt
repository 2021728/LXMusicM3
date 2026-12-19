package app.lxmusic.data.netease

import app.lxmusic.data.script.HostHttpEngine
import app.lxmusic.data.script.HostHttpRequest
import app.lxmusic.data.script.HostHttpResponse
import app.lxmusic.data.script.LxHttpDefaults
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.net.URI
import java.net.URLDecoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NeteaseMetadataClientTest {
    private class RoutingEngine(
        private val handler: (HostHttpRequest, String) -> HostHttpResponse,
    ) : HostHttpEngine {
        val requests = mutableListOf<HostHttpRequest>()
        override suspend fun execute(request: HostHttpRequest): HostHttpResponse {
            requests += request
            return handler(request, URI(request.url).path)
        }
    }

    private fun jsonResponse(body: String, setCookies: List<String> = emptyList()): HostHttpResponse =
        HostHttpResponse(
            statusCode = 200,
            statusMessage = "OK",
            headers = buildMap {
                put("Content-Type", listOf("application/json; charset=utf-8"))
                if (setCookies.isNotEmpty()) put("Set-Cookie", setCookies)
            },
            raw = body.toByteArray(Charsets.UTF_8),
        )

    private fun formParams(request: HostHttpRequest): Map<String, String> {
        val body = request.body?.toString(Charsets.UTF_8).orEmpty()
        return body.split("&").associate { pair ->
            val idx = pair.indexOf('=')
            if (idx < 0) pair to "" else URLDecoder.decode(pair.substring(0, idx), "UTF-8") to
                URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
        }
    }

    private fun assertWeapiRequest(request: HostHttpRequest) {
        assertEquals("POST", request.method)
        assertEquals("application/x-www-form-urlencoded", request.contentType)
        val params = formParams(request)
        assertTrue(params["params"]?.isNotBlank() == true, "params missing")
        val encSecKey = params["encSecKey"].orEmpty()
        assertEquals(256, encSecKey.length, "encSecKey must be 256 hex")
        assertTrue(Regex("[0-9a-f]{256}").matches(encSecKey))
        assertEquals(LxHttpDefaults.USER_AGENT, request.headers["User-Agent"])
        assertEquals("https://music.163.com/", request.headers["Referer"])
    }

    @Test
    fun metadataRequestsUseWeapiCookieAfterLoginOnlyAndNoAudioEndpoints() = runBlocking {
        val engine = RoutingEngine { request, path ->
            when (path) {
                "/weapi/w/nuser/account/get" -> if (request.headers.keys.none { it.equals("Cookie", ignoreCase = true) }) {
                    jsonResponse("""{"code":200,"profile":null,"account":null}""")
                } else {
                    jsonResponse(
                        """{"code":200,"profile":{"userId":42,"nickname":"测试用户","avatarUrl":"http://p1.music.126.net/a.jpg","vipType":11},"account":{"id":42}}""",
                    )
                }
                "/weapi/cloudsearch/pc" -> jsonResponse(
                    """
                    {"code":200,"result":{"songs":[
                      {"id":3468201620,"name":"Whisper a Secret to Me","ar":[{"id":1,"name":"塞壬唱片-MSR"},{"id":2,"name":"Adam Gubman"}],
                       "al":{"id":413254272,"name":"星星不愿入睡OST","picUrl":"http://p1.music.126.net/cover.jpg"},"dt":207194,"customField":"keep-me"},
                      {"id":3467439951,"name":"午夜钟敲十三下","ar":[{"id":3,"name":"ゆっち"}],"al":{"name":"专辑2","picUrl":"https://p2.music.126.net/c2.jpg"},"dt":242149}
                    ]}}
                    """.trimIndent(),
                )
                "/weapi/v6/playlist/detail" -> jsonResponse(
                    """
                    {"code":200,"playlist":{"id":2081075687,"name":"测试歌单","coverImgUrl":"http://p1.music.126.net/pl.jpg",
                     "description":"desc","trackCount":2,"creator":{"nickname":"创建者"},
                     "tracks":[],"trackIds":[{"id":3468201620},{"id":3467439951}]}}
                    """.trimIndent(),
                )
                "/weapi/v3/song/detail" -> jsonResponse(
                    """
                    {"code":200,"songs":[
                      {"id":3468201620,"name":"Whisper a Secret to Me","ar":[{"name":"塞壬唱片-MSR"},{"name":"Adam Gubman"}],"al":{"name":"星星不愿入睡OST","picUrl":"http://p1.music.126.net/cover.jpg"},"dt":207194},
                      {"id":3467439951,"name":"午夜钟敲十三下","ar":[{"name":"ゆっち"}],"al":{"name":"专辑2","picUrl":"https://p2.music.126.net/c2.jpg"},"dt":242149}
                    ]}
                    """.trimIndent(),
                )
                "/weapi/song/lyric" -> jsonResponse(
                    """{"code":200,"lrc":{"lyric":"[00:00.00]Hello"},"tlyric":{"lyric":"[00:00.00]你好"}}""",
                )
                "/weapi/user/playlist" -> jsonResponse(
                    """
                    {"code":200,"playlist":[
                      {"id":1001,"name":"我喜欢的音乐","coverImgUrl":"http://p1.music.126.net/a.jpg","trackCount":10,"creator":{"nickname":"测试用户"}},
                      {"id":1002,"name":"另一个歌单","coverImgUrl":"https://p2.music.126.net/b.jpg","trackCount":3,"creator":{"nickname":"测试用户"}}
                    ]}
                    """.trimIndent(),
                )
                else -> error("unexpected path $path")
            }
        }
        val client = NeteaseMetadataClient(WeapiClient(engine))

        // 匿名请求：不带 Cookie
        val anonProfile = client.account(null)
        assertEquals(null, anonProfile)
        val anonRequest = engine.requests.last()
        assertWeapiRequest(anonRequest)
        assertFalse(anonRequest.headers.keys.any { it.equals("Cookie", ignoreCase = true) }, "anonymous request must not send Cookie")

        // 登录请求：Cookie 只含固定前缀 + session 的 MUSIC_U / __csrf；日志里不会出现
        val session = NeteaseSession(musicU = "mu-test-secret", csrf = "csrf-test-secret")
        val profile = client.account(session)
        assertNotNull(profile)
        assertEquals(42L, profile.userId)
        assertEquals("测试用户", profile.nickname)
        assertEquals("https://p1.music.126.net/a.jpg", profile.avatarUrl)
        val accountReq = engine.requests.last()
        assertWeapiRequest(accountReq)
        assertEquals(
            "os=pc; appver=3.1.17; MUSIC_U=mu-test-secret; __csrf=csrf-test-secret",
            accountReq.headers["Cookie"],
        )
        assertTrue(accountReq.headers["Cookie"]!!.startsWith("os=pc; appver=3.1.17"))

        // 搜索解析与 musicInfo 原样保留
        val songs = client.search("Whisper", limit = 2, session = null)
        assertEquals(2, songs.size)
        assertEquals("3468201620", songs[0].uid)
        assertEquals("Whisper a Secret to Me", songs[0].title)
        assertEquals(listOf("塞壬唱片-MSR", "Adam Gubman"), songs[0].artists)
        assertEquals("星星不愿入睡OST", songs[0].album)
        assertEquals("塞壬唱片-MSR", songs[0].albumArtist)
        assertEquals(207194L, songs[0].durationMs)
        assertEquals("https://p1.music.126.net/cover.jpg", songs[0].coverUrl)
        assertEquals("keep-me", songs[0].musicInfo.jsonObject["customField"]?.let { (it as kotlinx.serialization.json.JsonPrimitive).content })
        assertEquals("/weapi/cloudsearch/pc", URI(engine.requests.last().url).path)

        // 歌单详情：tracks 为空 + trackIds 有值 → 回退 /weapi/v3/song/detail 取齐
        val playlist = client.playlistDetail(2081075687, session)
        assertEquals("测试歌单", playlist.name)
        assertEquals(2, playlist.trackCount)
        assertEquals(2, playlist.tracks.size)
        assertEquals("Whisper a Secret to Me", playlist.tracks[0].title)
        assertEquals("创建者", playlist.creatorNickname)
        assertTrue(engine.requests.any { URI(it.url).path == "/weapi/v3/song/detail" })

        val lyric = client.lyric(3468201620, session)
        assertEquals("[00:00.00]Hello", lyric.lrc)
        assertEquals("[00:00.00]你好", lyric.translation)
        assertTrue(lyric.displayText.contains("[翻译]"))
        assertTrue(lyric.displayText.contains("你好"))

        val playlists = client.userPlaylists(42, session)
        assertEquals(listOf(1001L, 1002L), playlists.map { it.id })
        assertEquals("我喜欢的音乐", playlists[0].name)
        assertEquals("https://p1.music.126.net/a.jpg", playlists[0].coverUrl)

        // 红线自查：本模块请求过的路径中不得出现任何音频 URL 接口
        val paths = engine.requests.map { URI(it.url).path }
        assertFalse(paths.any { it.contains("/song/url") || it.contains("/song/enhance") || it.contains("/player/url") }, "paths=$paths")
        assertFalse(Json.parseToJsonElement("""{"ok":true}""").toString().contains("song/url"))
    }
}
