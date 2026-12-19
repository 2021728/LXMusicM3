package app.lxmusic.data.netease

import app.lxmusic.data.script.OkHttpHostHttpEngine
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertTrue

/** 真实联网元数据探测（默认跳过）：gradle :composeApp:desktopTest -Dlx.live=true --tests "*NeteaseLiveProbeTest" */
class NeteaseLiveProbeTest {
    @Test
    fun probeAnonymousMetadataAndQrCreate() = runBlocking {
        if (!System.getProperty("lx.live").equals("true", ignoreCase = true)) {
            println("SKIP netease live probe (set -Dlx.live=true)")
            return@runBlocking
        }
        val weapi = WeapiClient(OkHttpHostHttpEngine())
        val client = NeteaseMetadataClient(weapi)

        val account = runCatching { client.account(null) }
        println("LIVE account(anon)=${account.getOrNull()} err=${account.exceptionOrNull()?.message}")

        val search = runCatching { client.search("Whisper a Secret to Me", limit = 3) }
        println("LIVE search=${search.getOrNull()?.map { "${it.uid}:${it.title}:${it.artists}" }} err=${search.exceptionOrNull()?.message}")

        val detail = runCatching { client.songDetail(listOf(3468201620)) }
        println("LIVE songDetail=${detail.getOrNull()?.map { "${it.uid}:${it.title}:${it.durationMs}:${it.coverUrl}" }} err=${detail.exceptionOrNull()?.message}")

        val lyric = runCatching { client.lyric(3468201620) }
        println("LIVE lyric lrcLen=${lyric.getOrNull()?.lrc?.length} transLen=${lyric.getOrNull()?.translation?.length} err=${lyric.exceptionOrNull()?.message}")

        val playlist = runCatching { client.playlistDetail(2081075687) }
        println("LIVE playlist=${playlist.getOrNull()?.let { "${it.name}|trackCount=${it.trackCount}|tracks=${it.tracks.size}|first=${it.tracks.firstOrNull()?.title}" }} err=${playlist.exceptionOrNull()?.message}")

        val ticketResult = runCatching { QrLoginClient(weapi).createTicket() }
        val ticket = ticketResult.getOrNull()?.getOrNull()
        if (ticketResult.isFailure) {
            println("LIVE qrCreate failed: ${ticketResult.exceptionOrNull()?.message}")
        } else if (ticket == null) {
            println("LIVE qrCreate failed: ${ticketResult.getOrNull()?.exceptionOrNull()?.message}")
        } else {
            println("LIVE qrCreate=ok contentLen=${ticket.content.length}")
            val poll = runCatching { ticket.poll() }
            println("LIVE qrPoll=${poll.getOrNull()?.let { it::class.simpleName } ?: "null"} err=${poll.exceptionOrNull()?.message}")
        }

        assertTrue(search.getOrNull()?.isNotEmpty() == true, "search returned empty: ${search.exceptionOrNull()?.message}")
        assertTrue(detail.getOrNull()?.isNotEmpty() == true, "songDetail empty: ${detail.exceptionOrNull()?.message}")
        assertTrue(playlist.getOrNull()?.tracks?.isNotEmpty() == true, "playlist empty: ${playlist.exceptionOrNull()?.message}")
        assertTrue(ticket != null, "qr create failed")
    }
}
