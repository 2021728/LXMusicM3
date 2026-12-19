package app.lxmusic.data.netease

import app.lxmusic.domain.Song
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * 网易云元数据客户端：仅搜索、歌单、歌曲详情、歌词、账号与用户歌单。
 * 不包含任何音频 URL 接口（红线 1/2）。
 */
class NeteaseMetadataClient(
    private val weapi: WeapiClient,
) {
    suspend fun account(session: NeteaseSession?): NeteaseProfile? {
        val root = postJson("/weapi/w/nuser/account/get", buildJsonObject {}, session)
        val profile = root["profile"] as? JsonObject ?: return null
        val userId = profile.long("userId") ?: return null
        return NeteaseProfile(
            userId = userId,
            nickname = profile.str("nickname") ?: "网易云用户",
            avatarUrl = normalizeUrl(profile.str("avatarUrl")),
            vipType = profile.int("vipType"),
        )
    }

    suspend fun search(
        keyword: String,
        limit: Int = 30,
        offset: Int = 0,
        session: NeteaseSession? = null,
    ): List<Song> {
        val payload = buildJsonObject {
            put("s", keyword)
            put("type", 1)
            put("limit", limit.coerceIn(1, 100))
            put("offset", offset.coerceAtLeast(0))
            put("total", true)
        }
        // 2026-12 实测：旧路径 /weapi/cloudsearch/get/web 返回 50000005；/weapi/cloudsearch/pc 正常
        val root = postJson("/weapi/cloudsearch/pc", payload, session)
        val result = root["result"] as? JsonObject ?: return emptyList()
        val songs = result["songs"] as? JsonArray ?: return emptyList()
        return songs.mapNotNull { (it as? JsonObject)?.let(::parseSong) }
    }

    suspend fun songDetail(ids: List<Long>, session: NeteaseSession? = null): List<Song> {
        if (ids.isEmpty()) return emptyList()
        return ids.chunked(400).flatMap { chunk ->
            val c = buildJsonArray {
                chunk.forEach { id -> add(buildJsonObject { put("id", id) }) }
            }.toString()
            val idList = buildJsonArray { chunk.forEach { add(JsonPrimitive(it)) } }.toString()
            val root = postJson(
                "/weapi/v3/song/detail",
                buildJsonObject {
                    put("c", c)
                    put("ids", idList)
                },
                session,
            )
            val songs = root["songs"] as? JsonArray ?: return@flatMap emptyList()
            songs.mapNotNull { (it as? JsonObject)?.let(::parseSong) }
        }
    }

    suspend fun playlistDetail(id: Long, session: NeteaseSession? = null): PlaylistDetail {
        val root = postJson(
            "/weapi/v6/playlist/detail",
            buildJsonObject {
                put("id", id)
                put("n", 100000)
                put("s", 8)
            },
            session,
        )
        val playlist = root["playlist"] as? JsonObject
            ?: throw NetEaseException("歌单不存在或无法访问", "PLAYLIST_NOT_FOUND")
        val trackIds = (playlist["trackIds"] as? JsonArray)
            ?.mapNotNull { (it as? JsonObject)?.long("id") }
            .orEmpty()
        var tracks = (playlist["tracks"] as? JsonArray)
            ?.mapNotNull { (it as? JsonObject)?.let(::parseSong) }
            .orEmpty()
        if (trackIds.isNotEmpty() && tracks.size < trackIds.size) {
            val fetched = songDetail(trackIds, session)
            if (fetched.isNotEmpty()) tracks = fetched
        }
        return PlaylistDetail(
            id = playlist.long("id") ?: id,
            name = playlist.str("name") ?: "歌单 $id",
            coverUrl = normalizeUrl(playlist.str("coverImgUrl")),
            description = playlist.str("description"),
            creatorNickname = (playlist["creator"] as? JsonObject)?.str("nickname"),
            trackCount = playlist.int("trackCount") ?: tracks.size,
            tracks = tracks,
        )
    }

    suspend fun lyric(id: Long, session: NeteaseSession? = null): LyricResult {
        val root = postJson(
            "/weapi/song/lyric",
            buildJsonObject {
                put("id", id)
                put("lv", -1)
                put("kv", -1)
                put("tv", -1)
            },
            session,
        )
        val lrc = (root["lrc"] as? JsonObject)?.str("lyric")
        val translation = (root["tlyric"] as? JsonObject)?.str("lyric")
        return LyricResult(lrc = lrc, translation = translation)
    }

    suspend fun userPlaylists(uid: Long, session: NeteaseSession?): List<PlaylistSummary> {
        val payload = buildJsonObject {
            put("uid", uid)
            put("offset", 0)
            put("limit", 1000)
            put("includeVideo", true)
        }
        val root = postJson("/weapi/user/playlist", payload, session)
        val playlists = root["playlist"] as? JsonArray ?: return emptyList()
        return playlists.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val id = obj.long("id") ?: return@mapNotNull null
            PlaylistSummary(
                id = id,
                name = obj.str("name") ?: "歌单 $id",
                coverUrl = normalizeUrl(obj.str("coverImgUrl")),
                trackCount = obj.int("trackCount") ?: 0,
                creatorNickname = (obj["creator"] as? JsonObject)?.str("nickname"),
            )
        }
    }

    // ------------------------------------------------------------------

    private suspend fun postJson(path: String, payload: JsonObject, session: NeteaseSession?): JsonObject {
        val response = weapi.post(path, payload, session)
        if (response.statusCode !in 200..299) {
            throw NetEaseException("元数据接口 HTTP ${response.statusCode}", "HTTP_ERROR")
        }
        val json = response.json as? JsonObject
            ?: throw NetEaseException("元数据接口返回非 JSON", "INVALID_RESPONSE")
        val code = json.int("code")
        if (code != null && code != 200) {
            val message = json.str("message") ?: json.str("msg") ?: "接口错误"
            throw NetEaseException("元数据接口错误 code=$code：${message.take(120)}", "API_$code")
        }
        return json
    }
}

private fun parseSong(obj: JsonObject): Song? {
    val uid = obj.str("id") ?: obj.str("songmid") ?: obj.str("mid") ?: return null
    if (uid.isBlank()) return null
    val title = obj.str("name") ?: obj.str("title") ?: obj.str("songName") ?: return null
    val artistArray = obj["ar"] as? JsonArray ?: obj["artists"] as? JsonArray
    val artists = artistArray?.mapNotNull { el ->
        when (el) {
            is JsonObject -> el.str("name")
            is JsonPrimitive -> el.takeIf { it.isString }?.content
            else -> null
        }
    }?.filter { it.isNotBlank() }.orEmpty()
    val albumObj = obj["al"] as? JsonObject ?: obj["album"] as? JsonObject
    val album = albumObj?.str("name") ?: obj.str("albumName") ?: ""
    val cover = normalizeUrl(
        albumObj?.str("picUrl")
            ?: obj.str("picUrl")
            ?: obj.str("coverUrl"),
    )
    val duration = obj.long("dt") ?: obj.long("duration") ?: obj.long("interval")?.times(1000)
    return Song(
        uid = uid,
        title = title,
        artists = artists,
        album = album,
        albumArtist = artists.firstOrNull(),
        durationMs = duration,
        coverUrl = cover,
        lyrics = null,
        musicInfo = obj,
    )
}

private fun normalizeUrl(url: String?): String? {
    val value = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return when {
        value.startsWith("http://") -> "https://" + value.removePrefix("http://")
        value.startsWith("//") -> "https:$value"
        else -> value
    }
}

private fun JsonObject?.str(key: String): String? {
    val element = this?.get(key) ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.content else primitive.content.takeIf { it.isNotBlank() }
}

private fun JsonObject?.long(key: String): Long? {
    val primitive = this?.get(key) as? JsonPrimitive ?: return null
    if (primitive === JsonNull) return null
    return primitive.content.toLongOrNull()
}

private fun JsonObject?.int(key: String): Int? = this?.long(key)?.toInt()
