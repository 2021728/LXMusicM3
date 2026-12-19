package app.lxmusic.data.netease

sealed interface PlaylistLink {
    data class Playlist(val id: Long) : PlaylistLink
    data class Invalid(val reason: String) : PlaylistLink
}

/**
 * 网易云歌单链接解析（P1 验收覆盖）：
 *  - https://music.163.com/#/playlist?id=2081075687
 *  - https://music.163.com/playlist?id=2081075687&userid=1357447670
 *  - https://y.music.163.com/m/playlist?id=2081075687&creatorId=1357447670
 *  - https://music.163.com/playlist/2081075687/1357447670/?userid=1357447670
 *  - 纯数字歌单 ID
 * 明确拒绝 song/album/artist 等非歌单链接。
 */
object PlaylistUrlParser {
    private val pureDigits = Regex("\\d{1,20}")
    private val pathPlaylist = Regex("/playlist/(\\d+)")
    private val queryId = Regex("[?&#]id=(\\d+)")
    private val hasPlaylistWord = Regex("playlist", RegexOption.IGNORE_CASE)
    private val forbiddenType = Regex(
        "/(song|album|artist|dj|video|mv|program|radio)(?:[/?#]|$)",
        RegexOption.IGNORE_CASE,
    )
    private val has163Host = Regex("(^|\\.)163\\.com", RegexOption.IGNORE_CASE)

    fun parse(input: String): PlaylistLink {
        val text = input.trim()
        if (text.isEmpty()) return PlaylistLink.Invalid("请输入网易云歌单链接或歌单 ID")

        if (pureDigits.matches(text)) {
            val id = text.toLongOrNull()
            return if (id != null && id > 0) PlaylistLink.Playlist(id)
            else PlaylistLink.Invalid("歌单 ID 无效")
        }

        val lower = text.lowercase()
        val hasPlaylist = hasPlaylistWord.containsMatchIn(lower)
        if (!hasPlaylist && forbiddenType.containsMatchIn(lower)) {
            return PlaylistLink.Invalid("目前只支持歌单链接或歌单 ID（不支持歌曲/专辑/歌手等链接）")
        }
        if (!hasPlaylist) {
            return PlaylistLink.Invalid("不是有效的网易云歌单链接：缺少 playlist")
        }
        val looksLikeUrl = lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("/") || lower.contains("music.163.com")
        if (looksLikeUrl && !has163Host.containsMatchIn(lower) && !lower.startsWith("/")) {
            return PlaylistLink.Invalid("不是网易云音乐链接（仅支持 music.163.com / y.music.163.com）")
        }
        if (forbiddenType.containsMatchIn(lower.replace("/playlist", ""))) {
            return PlaylistLink.Invalid("目前只支持歌单链接或歌单 ID（不支持歌曲/专辑/歌手等链接）")
        }

        val id = pathPlaylist.find(lower)?.groupValues?.getOrNull(1)
            ?: queryId.find(lower)?.groupValues?.getOrNull(1)
            ?: return PlaylistLink.Invalid("无法从链接中解析出歌单 ID")
        val numeric = id.toLongOrNull()
        return if (numeric != null && numeric > 0) PlaylistLink.Playlist(numeric)
        else PlaylistLink.Invalid("歌单 ID 无效")
    }
}
