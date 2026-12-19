package app.lxmusic.data.netease

import app.lxmusic.data.script.HostHttpEngine
import app.lxmusic.data.script.HostHttpRequest
import app.lxmusic.data.script.HostHttpResponse
import app.lxmusic.data.script.LxHttpDefaults
import kotlinx.coroutines.runBlocking
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class QrLoginClientTest {
    private class FakeEngine(
        private val polls: List<Pair<String, List<String>>>,
    ) : HostHttpEngine {
        val requests = mutableListOf<HostHttpRequest>()
        private var pollIndex = 0
        override suspend fun execute(request: HostHttpRequest): HostHttpResponse {
            requests += request
            val path = URI(request.url).path
            return when (path) {
                "/weapi/login/qrcode/unikey" -> qrFakeResponse(
                    """{"code":200,"unikey":"key-abc"}""",
                    listOf("NMTID=nmtid-1; Max-Age=3600; Path=/; HttpOnly"),
                )
                "/weapi/login/qrcode/client/login" -> {
                    val poll = polls.getOrElse(pollIndex) { error("unexpected poll #$pollIndex") }
                    pollIndex++
                    qrFakeResponse(poll.first, poll.second)
                }
                else -> error("unexpected path $path")
            }
        }
    }

    private fun assertWeapi(request: HostHttpRequest) {
        val body = request.body?.toString(Charsets.UTF_8).orEmpty()
        val params = body.split("&").associate { it.substringBefore("=") to it.substringAfter("=") }
        assertEquals(256, params["encSecKey"]?.length)
        assertTrue(Regex("[0-9a-f]{256}").matches(params["encSecKey"].orEmpty()))
        assertEquals(LxHttpDefaults.USER_AGENT, request.headers["User-Agent"])
        assertEquals("https://music.163.com/", request.headers["Referer"])
    }

    @Test
    fun qrFlow801to802to803AccumulatesCookiesAndReturnsCookies() = runBlocking {
        val engine = FakeEngine(
            polls = listOf(
                """{"code":801,"message":"等待扫码"}""" to listOf("__csrf=csrf-1; Path=/"),
                """{"code":802,"message":"已扫码"}""" to emptyList(),
                """{"code":803,"message":"授权成功","cookie":"MUSIC_U=mu-secret-1; Max-Age=1296000; Path=/; __csrf=csrf-1"}""" to
                    listOf("NMTID=nmtid-2; Path=/"),
            ),
        )
        val client = QrLoginClient(WeapiClient(engine))
        val ticket = client.createTicket().getOrThrow()
        assertEquals("https://music.163.com/login?codekey=key-abc", ticket.content)

        assertEquals(QrPollOutcome.Waiting, ticket.poll())
        assertEquals(QrPollOutcome.Scanned, ticket.poll())
        val authorized = ticket.poll()
        assertIs<QrPollOutcome.Authorized>(authorized)
        assertEquals("mu-secret-1", authorized.musicU)
        assertEquals("csrf-1", authorized.csrf)

        assertEquals(4, engine.requests.size)
        val createReq = engine.requests[0]
        assertWeapi(createReq)
        assertEquals("/weapi/login/qrcode/unikey", URI(createReq.url).path)
        assertEquals("os=pc; appver=3.1.17", createReq.headers["Cookie"])

        val poll1 = engine.requests[1]
        assertWeapi(poll1)
        assertEquals("/weapi/login/qrcode/client/login", URI(poll1.url).path)
        assertEquals(null, URI(poll1.url).rawQuery, "poll key/type must be in encrypted body, not query")
        assertTrue(poll1.headers["Cookie"]!!.startsWith("os=pc; appver=3.1.17"))
        assertTrue(poll1.headers["Cookie"]!!.contains("NMTID=nmtid-1"), "create Set-Cookie must be carried: ${poll1.headers["Cookie"]}")
        assertFalse(poll1.headers["Cookie"]!!.contains("csrf-1"), "csrf arrives in poll1 response, not before")

        val poll2 = engine.requests[2]
        assertTrue(poll2.headers["Cookie"]!!.contains("__csrf=csrf-1"), "poll1 Set-Cookie must be carried: ${poll2.headers["Cookie"]}")
        assertTrue(poll2.headers["Cookie"]!!.contains("NMTID=nmtid-1"))

        val poll3 = engine.requests[3]
        assertTrue(poll3.headers["Cookie"]!!.contains("__csrf=csrf-1"))
    }

    private suspend fun pollAll(polls: List<Pair<String, List<String>>>, times: Int): Pair<List<QrPollOutcome>, List<HostHttpRequest>> {
        val engine = FakeEngine(polls)
        val ticket = QrLoginClient(WeapiClient(engine)).createTicket().getOrThrow()
        val outcomes = (1..times).map { ticket.poll() }
        return outcomes to engine.requests
    }

    @Test
    fun expired800StopsWithExpired() = runBlocking {
        val (outcomes, _) = pollAll(listOf("""{"code":800,"message":"二维码已过期"}""" to emptyList()), 1)
        assertEquals(listOf(QrPollOutcome.Expired), outcomes)
    }

    @Test
    fun blocked8821ReturnsFailedWithCode() = runBlocking {
        val (outcomes, _) = pollAll(
            listOf("""{"code":8821,"message":"请切换其他登录方式或升级新版本再试"}""" to emptyList()),
            1,
        )
        val failed = assertIs<QrPollOutcome.Failed>(outcomes.single())
        assertEquals("8821", failed.code)
        assertTrue(failed.message.contains("请切换其他登录方式"), failed.message)
    }

    @Test
    fun authorizedWithoutMusicUCookieFails() = runBlocking {
        val (outcomes, _) = pollAll(listOf("""{"code":803,"message":"授权成功"}""" to emptyList()), 1)
        val failed = assertIs<QrPollOutcome.Failed>(outcomes.single())
        assertEquals("MISSING_MUSIC_U", failed.code)
    }

    @Test
    fun zxingEncoderProducesScannableMatrixLocally() {
        val matrix = ZxingQrEncoder().encode("https://music.163.com/login?codekey=example")
        assertTrue(matrix.size >= 21, "matrix size=${matrix.size}")
        assertEquals(matrix.size, matrix.cells.size)
        assertTrue(matrix.cells.all { it.size == matrix.size })
        val darkCount = matrix.cells.sumOf { row -> row.count { it } }
        assertTrue(darkCount > matrix.size, "dark modules=$darkCount")
        // 四个角附近（含静区）应为空白，码区中心附近应有黑色模块
        // (下面直接断言 top-left finder 与静区)
        val margin = (matrix.size - 21) / 2
        assertTrue(margin >= 2, "quiet zone margin=$margin")
        assertFalse(matrix.cells[0][0])
        assertTrue(matrix.cells[margin][margin], "top-left finder pattern should start at margin")
        val codeDark = (margin until matrix.size - margin).sumOf { r ->
            (margin until matrix.size - margin).count { c -> matrix.cells[r][c] }
        }
        assertTrue(codeDark > 0)
    }
}

private fun qrFakeResponse(body: String, setCookies: List<String> = emptyList()): HostHttpResponse =
    HostHttpResponse(
        statusCode = 200,
        statusMessage = "OK",
        headers = buildMap {
            put("Content-Type", listOf("application/json"))
            if (setCookies.isNotEmpty()) put("Set-Cookie", setCookies)
        },
        raw = body.toByteArray(Charsets.UTF_8),
    )
