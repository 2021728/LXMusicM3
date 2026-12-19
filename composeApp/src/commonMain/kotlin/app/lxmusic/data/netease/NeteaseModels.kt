package app.lxmusic.data.netease

import app.lxmusic.domain.Song
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

class NetEaseException(message: String, val code: String? = null) : Exception(message)

@Serializable
data class StoredCredentials(
    val musicU: String,
    val csrf: String = "",
    val nickname: String? = null,
    val userId: Long? = null,
) {
    // 防止被意外打日志时泄露凭据
    override fun toString(): String = "StoredCredentials(userId=$userId, nickname=$nickname)"
}

object CredentialCodec {
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(credentials: StoredCredentials): String = json.encodeToString(StoredCredentials.serializer(), credentials)

    fun decode(text: String): StoredCredentials? = runCatching {
        json.decodeFromString(StoredCredentials.serializer(), text)
    }.getOrNull()
}

/**
 * 内存中的网易云登录会话。严禁把 musicU / csrf 写入日志或交给脚本。
 * cookieHeader 固定带 "os=pc; appver=3.1.17" 前缀（D1 实测扫码通过参数）。
 */
class NeteaseSession(
    val musicU: String,
    val csrf: String = "",
    val nickname: String? = null,
    val userId: Long? = null,
) {
    fun cookieHeader(): String = buildString {
        append("os=pc; appver=3.1.17")
        if (musicU.isNotBlank()) append("; MUSIC_U=").append(musicU)
        if (csrf.isNotBlank()) append("; __csrf=").append(csrf)
    }

    fun toStored(): StoredCredentials = StoredCredentials(
        musicU = musicU,
        csrf = csrf,
        nickname = nickname,
        userId = userId,
    )

    override fun toString(): String = "NeteaseSession(userId=$userId, nickname=$nickname)"

    companion object {
        fun fromStored(stored: StoredCredentials): NeteaseSession = NeteaseSession(
            musicU = stored.musicU,
            csrf = stored.csrf,
            nickname = stored.nickname,
            userId = stored.userId,
        )
    }
}

interface CredentialStore {
    suspend fun load(): StoredCredentials?
    suspend fun save(credentials: StoredCredentials)
    suspend fun clear()
}

data class NeteaseProfile(
    val userId: Long,
    val nickname: String,
    val avatarUrl: String? = null,
    val vipType: Int? = null,
)

data class PlaylistSummary(
    val id: Long,
    val name: String,
    val coverUrl: String?,
    val trackCount: Int,
    val creatorNickname: String?,
)

data class PlaylistDetail(
    val id: Long,
    val name: String,
    val coverUrl: String?,
    val description: String?,
    val creatorNickname: String?,
    val trackCount: Int,
    val tracks: List<Song>,
)

data class LyricResult(
    val lrc: String?,
    val translation: String?,
) {
    val displayText: String
        get() = buildString {
            if (!lrc.isNullOrBlank()) append(lrc.trim())
            if (!translation.isNullOrBlank()) {
                if (isNotEmpty()) append("\n\n")
                append("[翻译]\n").append(translation.trim())
            }
        }
}

data class QrMatrix(
    val size: Int,
    val cells: List<BooleanArray>,
)

fun interface QrEncoder {
    fun encode(text: String): QrMatrix
}

enum class AuthStatus { CHECKING, LOGGED_OUT, LOGGED_IN }

sealed interface QrLoginUiState {
    data object Idle : QrLoginUiState
    data object Preparing : QrLoginUiState
    data class Waiting(val matrix: QrMatrix) : QrLoginUiState
    data class Scanned(val matrix: QrMatrix) : QrLoginUiState
    data object Expired : QrLoginUiState
    data class Failed(val message: String, val code: String? = null) : QrLoginUiState
}

data class NeteaseUiState(
    val auth: AuthStatus = AuthStatus.CHECKING,
    val profile: NeteaseProfile? = null,
    val authMessage: String? = null,
    val qr: QrLoginUiState = QrLoginUiState.Idle,
    val playlists: List<PlaylistSummary> = emptyList(),
    val loadingPlaylists: Boolean = false,
    val playlistsError: String? = null,
    val selectedPlaylist: PlaylistDetail? = null,
    val loadingPlaylist: Boolean = false,
    val playlistError: String? = null,
    val searchQuery: String = "",
    val searchResults: List<Song> = emptyList(),
    val searching: Boolean = false,
    val searchAttempted: Boolean = false,
    val searchError: String? = null,
)
