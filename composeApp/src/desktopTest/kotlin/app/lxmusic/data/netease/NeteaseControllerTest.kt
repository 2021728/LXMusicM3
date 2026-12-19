package app.lxmusic.data.netease

import app.lxmusic.data.script.HostHttpEngine
import app.lxmusic.data.script.HostHttpRequest
import app.lxmusic.data.script.HostHttpResponse
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NeteaseControllerTest {
    private class InMemoryCredentialStore : CredentialStore {
        var stored: StoredCredentials? = null
        var saves = 0
        var clears = 0
        override suspend fun load(): StoredCredentials? = stored
        override suspend fun save(credentials: StoredCredentials) {
            stored = credentials
            saves++
        }
        override suspend fun clear() {
            stored = null
            clears++
        }
    }

    private class Engine(
        private val router: (HostHttpRequest, String) -> HostHttpResponse,
    ) : HostHttpEngine {
        val requests = mutableListOf<HostHttpRequest>()
        override suspend fun execute(request: HostHttpRequest): HostHttpResponse {
            requests += request
            return router(request, URI(request.url).path)
        }
    }

    private fun response(body: String, setCookies: List<String> = emptyList()): HostHttpResponse =
        HostHttpResponse(
            statusCode = 200,
            statusMessage = "OK",
            headers = buildMap {
                put("Content-Type", listOf("application/json"))
                if (setCookies.isNotEmpty()) put("Set-Cookie", setCookies)
            },
            raw = body.toByteArray(Charsets.UTF_8),
        )

    private fun cookieOf(request: HostHttpRequest): String? =
        request.headers.entries.firstOrNull { it.key.equals("Cookie", ignoreCase = true) }?.value

    private val profileJson = """{"code":200,"profile":{"userId":42,"nickname":"测试用户","avatarUrl":"https://p1.music.126.net/a.jpg","vipType":11}}"""
    private val playlistsJson = """{"code":200,"playlist":[{"id":2001,"name":"我的歌单","coverImgUrl":"https://p1.music.126.net/p.jpg","trackCount":1,"creator":{"nickname":"测试用户"}}]}"""

    @Test
    fun qrLoginSuccessValidatesProfileBeforePersistingAndLoadsPlaylists() = runBlocking {
        val accountCalls = mutableListOf<String?>()
        val engine = Engine { request, path ->
            when (path) {
                "/weapi/login/qrcode/unikey" ->
                    response("""{"code":200,"unikey":"key-controller"}""", listOf("NMTID=nm-1; Path=/"))
                "/weapi/login/qrcode/client/login" ->
                    response(
                        """{"code":803,"message":"授权成功","cookie":"MUSIC_U=good-token; Max-Age=1296000; Path=/; __csrf=csrf-good"}""",
                    )
                "/weapi/w/nuser/account/get" -> {
                    val cookie = cookieOf(request)
                    accountCalls += cookie
                    if (cookie?.contains("MUSIC_U=good-token") == true) response(profileJson)
                    else response("""{"code":200,"account":null,"profile":null}""")
                }
                "/weapi/user/playlist" -> response(playlistsJson)
                else -> error("unexpected path $path")
            }
        }
        val store = InMemoryCredentialStore()
        val logs = mutableListOf<String>()
        val controller = NeteaseController(
            http = engine,
            credentialStore = store,
            qrEncoder = ZxingQrEncoder(),
            logSink = { logs += it },
            pollIntervalMs = 10,
            qrTimeoutMs = 3_000,
        )
        try {
            controller.initialize()
            assertEquals(AuthStatus.LOGGED_OUT, controller.state.value.auth)

            controller.startQrLogin()
            val state = withTimeout(3_000) {
                controller.state.first { it.auth == AuthStatus.LOGGED_IN && it.playlists.isNotEmpty() }
            }
            assertEquals("测试用户", state.profile?.nickname)
            assertEquals(42L, state.profile?.userId)
            assertEquals(listOf(2001L), state.playlists.map { it.id })
            assertEquals(QrLoginUiState.Idle, state.qr)

            val stored = assertNotNull(store.stored)
            assertEquals("good-token", stored.musicU)
            assertEquals("csrf-good", stored.csrf)
            assertEquals(42L, stored.userId)
            assertEquals(1, store.saves)
            // 账号校验发生在持久化之前：account 调用使用的 Cookie 来自二维码 803
            assertTrue(accountCalls.any { it?.contains("MUSIC_U=good-token") == true }, "accountCalls=$accountCalls")
            val accountCallIndex = engine.requests.indexOfFirst { URI(it.url).path == "/weapi/w/nuser/account/get" }
            val playlistCallIndex = engine.requests.indexOfFirst { URI(it.url).path == "/weapi/user/playlist" }
            assertTrue(accountCallIndex in 0 until playlistCallIndex, "profile validation must precede playlist load")

            val logText = logs.joinToString("\n")
            assertFalse(logText.contains("good-token"), logText)
            assertFalse(logText.contains("csrf-good"), logText)
            assertFalse(logText.contains("MUSIC_U"), logText)
            assertFalse(logText.contains("__csrf"), logText)
            assertTrue(logText.contains("userId=42"))
        } finally {
            controller.close()
        }
    }

    @Test
    fun qr803WithNullProfileDoesNotPersist() = runBlocking {
        val engine = Engine { _, path ->
            when (path) {
                "/weapi/login/qrcode/unikey" -> response("""{"code":200,"unikey":"key-bad"}""")
                "/weapi/login/qrcode/client/login" ->
                    response("""{"code":803,"cookie":"MUSIC_U=bad-token; Path=/; __csrf=csrf-bad"}""")
                "/weapi/w/nuser/account/get" -> response("""{"code":200,"account":null,"profile":null}""")
                else -> error("unexpected path $path")
            }
        }
        val store = InMemoryCredentialStore()
        val logs = mutableListOf<String>()
        val controller = NeteaseController(
            http = engine,
            credentialStore = store,
            qrEncoder = ZxingQrEncoder(),
            logSink = { logs += it },
            pollIntervalMs = 10,
            qrTimeoutMs = 3_000,
        )
        try {
            controller.initialize()
            controller.startQrLogin()
            val state = withTimeout(3_000) { controller.state.first { it.qr is QrLoginUiState.Failed } }
            val failed = assertIs<QrLoginUiState.Failed>(state.qr)
            assertEquals("ACCOUNT_VALIDATION_FAILED", failed.code)
            assertTrue(failed.message.contains("账号校验为空"), failed.message)
            assertNull(store.stored)
            assertEquals(0, store.saves)
            assertEquals(AuthStatus.LOGGED_OUT, state.auth)
            assertFalse(logs.joinToString("\n").contains("bad-token"))
        } finally {
            controller.close()
        }
    }

    @Test
    fun qr8821GuidesManualCookieImportAndPersistsNothing() = runBlocking {
        val engine = Engine { _, path ->
            when (path) {
                "/weapi/login/qrcode/unikey" -> response("""{"code":200,"unikey":"key-blocked"}""")
                "/weapi/login/qrcode/client/login" ->
                    response("""{"code":8821,"message":"请切换其他登录方式或升级新版本再试"}""")
                else -> error("unexpected path $path")
            }
        }
        val store = InMemoryCredentialStore()
        val logs = mutableListOf<String>()
        val controller = NeteaseController(
            http = engine,
            credentialStore = store,
            qrEncoder = ZxingQrEncoder(),
            logSink = { logs += it },
            pollIntervalMs = 10,
            qrTimeoutMs = 3_000,
        )
        try {
            controller.initialize()
            controller.startQrLogin()
            val state = withTimeout(3_000) { controller.state.first { it.qr is QrLoginUiState.Failed } }
            val failed = assertIs<QrLoginUiState.Failed>(state.qr)
            assertEquals("8821", failed.code)
            assertTrue(failed.message.contains("手动导入 Cookie"), failed.message)
            assertNull(store.stored)
            assertEquals(0, store.saves)
        } finally {
            controller.close()
        }
    }

    @Test
    fun manualCookieImportValidatesThenPersistsAndRejectsInvalidCookie() = runBlocking {
        val engine = Engine { request, path ->
            when (path) {
                "/weapi/w/nuser/account/get" -> {
                    val cookie = cookieOf(request)
                    if (cookie?.contains("MUSIC_U=good-token") == true) response(profileJson)
                    else response("""{"code":200,"account":null,"profile":null}""")
                }
                "/weapi/user/playlist" -> response(playlistsJson)
                else -> error("unexpected path $path")
            }
        }
        val store = InMemoryCredentialStore()
        val logs = mutableListOf<String>()
        val controller = NeteaseController(
            http = engine,
            credentialStore = store,
            qrEncoder = ZxingQrEncoder(),
            logSink = { logs += it },
            pollIntervalMs = 10,
            qrTimeoutMs = 3_000,
        )
        try {
            controller.initialize()
            assertEquals(AuthStatus.LOGGED_OUT, controller.state.value.auth)

            val ok = controller.importCookie("MUSIC_U=good-token; __csrf=csrf-good")
            assertTrue(ok.isSuccess, "import failed: ${ok.exceptionOrNull()?.message}")
            assertEquals("good-token", store.stored?.musicU)
            assertEquals("csrf-good", store.stored?.csrf)
            assertEquals(1, store.saves)
            assertEquals(AuthStatus.LOGGED_IN, controller.state.value.auth)
            assertEquals("测试用户", controller.state.value.profile?.nickname)
            assertEquals(1, controller.state.value.playlists.size)

            val bad = controller.importCookie("MUSIC_U=bad-token; __csrf=csrf-bad")
            assertTrue(bad.isFailure)
            assertTrue(bad.exceptionOrNull()?.message?.contains("无效或已过期") == true, bad.exceptionOrNull()?.message)
            assertEquals("good-token", store.stored?.musicU, "invalid import must not overwrite stored credentials")
            assertEquals(1, store.saves)
            assertEquals(AuthStatus.LOGGED_IN, controller.state.value.auth)

            val missing = controller.importCookie("foo=bar")
            assertTrue(missing.isFailure)
            assertEquals(1, store.saves)

            val logText = logs.joinToString("\n")
            assertFalse(logText.contains("good-token"), logText)
            assertFalse(logText.contains("bad-token"), logText)
            assertFalse(logText.contains("csrf-good"), logText)
            assertFalse(logText.contains("csrf-bad"), logText)
        } finally {
            controller.close()
        }
    }

    @Test
    fun initializeRestoresValidSessionAndClearsInvalidOne() = runBlocking {
        val engine = Engine { request, path ->
            when (path) {
                "/weapi/w/nuser/account/get" -> {
                    val cookie = cookieOf(request)
                    if (cookie?.contains("MUSIC_U=stored-good") == true) response(profileJson)
                    else response("""{"code":200,"account":null,"profile":null}""")
                }
                "/weapi/user/playlist" -> response(playlistsJson)
                else -> error("unexpected path $path")
            }
        }
        val store = InMemoryCredentialStore().apply {
            stored = StoredCredentials("stored-good", "stored-csrf", "旧昵称", 42)
        }
        val logs = mutableListOf<String>()
        val controller = NeteaseController(
            http = engine,
            credentialStore = store,
            qrEncoder = ZxingQrEncoder(),
            logSink = { logs += it },
            pollIntervalMs = 10,
            qrTimeoutMs = 3_000,
        )
        try {
            controller.initialize()
            assertEquals(AuthStatus.LOGGED_IN, controller.state.value.auth)
            assertEquals("测试用户", controller.state.value.profile?.nickname)
            assertEquals(1, controller.state.value.playlists.size)
            assertEquals("stored-good", store.stored?.musicU)
            assertEquals(0, store.clears)
            val accountCookie = cookieOf(engine.requests.first { URI(it.url).path == "/weapi/w/nuser/account/get" })
            assertTrue(accountCookie!!.startsWith("os=pc; appver=3.1.17"))
            assertTrue(accountCookie.contains("MUSIC_U=stored-good"))
        } finally {
            controller.close()
        }

        val invalidStore = InMemoryCredentialStore().apply {
            stored = StoredCredentials("stored-expired", "csrf-x", null, null)
        }
        val invalidController = NeteaseController(
            http = engine,
            credentialStore = invalidStore,
            qrEncoder = ZxingQrEncoder(),
            logSink = { logs += it },
            pollIntervalMs = 10,
            qrTimeoutMs = 3_000,
        )
        try {
            invalidController.initialize()
            assertEquals(AuthStatus.LOGGED_OUT, invalidController.state.value.auth)
            assertNull(invalidStore.stored)
            assertEquals(1, invalidStore.clears)
            assertFalse(logs.joinToString("\n").contains("stored-expired"))
        } finally {
            invalidController.close()
        }
    }

    @Test
    fun searchPlaylistFromUrlAndLyricsFlow() = runBlocking {
        val engine = Engine { _, path ->
            when (path) {
                "/weapi/cloudsearch/pc" -> response(
                    """{"code":200,"result":{"songs":[{"id":3468201620,"name":"Whisper a Secret to Me","ar":[{"name":"塞壬唱片-MSR"}],"al":{"name":"星星不愿入睡OST","picUrl":"http://p1.music.126.net/c.jpg"},"dt":207194}]}}""",
                )
                "/weapi/v6/playlist/detail" -> response(
                    """{"code":200,"playlist":{"id":2081075687,"name":"十载高风起喜欢的音乐","coverImgUrl":"http://p1.music.126.net/p.jpg","description":null,"trackCount":1,"creator":{"nickname":"创建者"},"tracks":[{"id":3468201620,"name":"Whisper a Secret to Me","ar":[{"name":"塞壬唱片-MSR"}],"al":{"name":"星星不愿入睡OST","picUrl":"http://p1.music.126.net/c.jpg"},"dt":207194}]}}""",
                )
                "/weapi/song/lyric" -> response("""{"code":200,"lrc":{"lyric":"[00:00.00]Hello"},"tlyric":{"lyric":"[00:00.00]你好"}}""")
                else -> error("unexpected path $path")
            }
        }
        val store = InMemoryCredentialStore()
        val controller = NeteaseController(
            http = engine,
            credentialStore = store,
            qrEncoder = ZxingQrEncoder(),
            logSink = {},
            pollIntervalMs = 10,
            qrTimeoutMs = 3_000,
        )
        try {
            controller.initialize()
            assertTrue(controller.search("Whisper").isSuccess)
            val state1 = controller.state.value
            assertEquals(1, state1.searchResults.size)
            assertEquals("Whisper a Secret to Me", state1.searchResults[0].title)
            assertTrue(state1.searchAttempted)

            val playlistResult = controller.openPlaylistFromUrl("https://music.163.com/m/playlist?id=2081075687&creatorId=1357447670")
            assertTrue(playlistResult.isSuccess, "playlist failed: ${playlistResult.exceptionOrNull()?.message}")
            val selected = controller.state.value.selectedPlaylist
            assertNotNull(selected)
            assertEquals("十载高风起喜欢的音乐", selected.name)
            assertEquals(1, selected.tracks.size)
            assertNull(selected.description, "JSON null description must not become the string \"null\"")

            val lyric = controller.loadLyrics(3468201620).getOrThrow()
            assertTrue(lyric.displayText.contains("你好"))

            controller.clearSelectedPlaylist()
            val requestCountBeforeInvalid = engine.requests.size
            val invalid = controller.openPlaylistFromUrl("https://music.163.com/song?id=3468201620")
            assertTrue(invalid.isFailure)
            assertTrue(controller.state.value.playlistError?.contains("只支持歌单") == true)
            assertEquals(requestCountBeforeInvalid, engine.requests.size, "invalid song link must be rejected before any request")
        } finally {
            controller.close()
        }
    }
}
