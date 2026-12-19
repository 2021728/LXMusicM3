package app.lxmusic.data.netease

import app.lxmusic.data.script.HostHttpEngine
import app.lxmusic.data.script.LogRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 网易云登录与元数据 UI 控制器。
 * 约束：登录只影响元数据完整度，不影响音质；凭据经 CredentialStore 加密持久化；
 * 803 必须先 account.profile 非空才保存；任何错误/日志不包含 Cookie 值。
 */
class NeteaseController(
    http: HostHttpEngine,
    private val credentialStore: CredentialStore,
    private val qrEncoder: QrEncoder,
    private val logSink: (String) -> Unit = {},
    private val pollIntervalMs: Long = 1200,
    private val qrTimeoutMs: Long = 180_000,
    private val userAgentProvider: () -> String = { app.lxmusic.data.script.LxHttpDefaults.USER_AGENT },
    private val pollIntervalProvider: () -> Long = { pollIntervalMs },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val weapi = WeapiClient(http, userAgentProvider = userAgentProvider)
    private val metadata = NeteaseMetadataClient(weapi)
    private val qrClient = QrLoginClient(weapi)

    private val _state = MutableStateFlow(NeteaseUiState())
    val state: StateFlow<NeteaseUiState> = _state.asStateFlow()

    private var session: NeteaseSession? = null
    private var qrJob: Job? = null

    fun log(message: String) {
        logSink(LogRedactor.redact(message))
    }

    suspend fun initialize() {
        _state.update { it.copy(auth = AuthStatus.CHECKING, authMessage = null) }
        val stored = runCatching { credentialStore.load() }.getOrNull()
        if (stored == null || stored.musicU.isBlank()) {
            session = null
            _state.update { it.copy(auth = AuthStatus.LOGGED_OUT, profile = null) }
            return
        }
        val candidate = NeteaseSession.fromStored(stored)
        try {
            val profile = metadata.account(candidate)
            if (profile == null) {
                session = null
                runCatching { credentialStore.clear() }
                log("[netease] stored login invalid, cleared")
                _state.update { it.copy(auth = AuthStatus.LOGGED_OUT, profile = null) }
                return
            }
            val confirmed = candidate.withProfile(profile)
            session = confirmed
            _state.update { it.copy(auth = AuthStatus.LOGGED_IN, profile = profile, authMessage = null) }
            log("[netease] restored login userId=${profile.userId}")
            refreshPlaylistsInternal()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // 网络异常不删除已保存的凭据；本次降级为未登录并提示，可稍后重启/重试
            log("[netease] restore login check failed: ${safeError(e)}")
            _state.update {
                it.copy(
                    auth = AuthStatus.LOGGED_OUT,
                    profile = null,
                    authMessage = "检查登录态失败：${safeError(e)}",
                )
            }
        }
    }

    fun startQrLogin() {
        if (_state.value.auth == AuthStatus.LOGGED_IN) return
        qrJob?.cancel()
        _state.update { it.copy(qr = QrLoginUiState.Preparing) }
        qrJob = scope.launch {
            val ticket = qrClient.createTicket().getOrElse { e ->
                setQrFailed((e as? NetEaseException)?.message ?: "生成二维码失败", (e as? NetEaseException)?.code)
                return@launch
            }
            val matrix = runCatching { qrEncoder.encode(ticket.content) }.getOrNull()
            if (matrix == null) {
                setQrFailed("二维码生成失败：无法编码二维码", "QR_ENCODE_FAILED")
                return@launch
            }
            _state.update { it.copy(qr = QrLoginUiState.Waiting(matrix)) }

            var elapsedMs = 0L
            var consecutiveErrors = 0
            val pollMs = pollIntervalProvider().coerceIn(800, 5000)
            pollLoop@ while (isActive) {
                delay(pollMs)
                elapsedMs += pollMs
                if (elapsedMs > qrTimeoutMs) {
                    _state.update { it.copy(qr = QrLoginUiState.Expired) }
                    break@pollLoop
                }
                val outcome = try {
                    ticket.poll()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    consecutiveErrors++
                    if (consecutiveErrors >= 3) {
                        setQrFailed("扫码轮询失败：${safeError(e)}", "POLL_FAILED")
                        break@pollLoop
                    }
                    continue@pollLoop
                }
                consecutiveErrors = 0
                when (outcome) {
                    QrPollOutcome.Waiting -> Unit
                    QrPollOutcome.Scanned -> {
                        if (_state.value.qr !is QrLoginUiState.Scanned) {
                            _state.update { it.copy(qr = QrLoginUiState.Scanned(matrix)) }
                        }
                    }
                    QrPollOutcome.Expired -> {
                        _state.update { it.copy(qr = QrLoginUiState.Expired) }
                        break@pollLoop
                    }
                    is QrPollOutcome.Authorized -> {
                        finalizeQrAuthorized(outcome)
                        break@pollLoop
                    }
                    is QrPollOutcome.Failed -> {
                        setQrFailed(outcome.message, outcome.code)
                        break@pollLoop
                    }
                }
            }
        }
    }

    private suspend fun finalizeQrAuthorized(authorized: QrPollOutcome.Authorized) {
        val candidate = NeteaseSession(authorized.musicU, authorized.csrf)
        val profile = try {
            metadata.account(candidate)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            setQrFailed("登录校验失败：${safeError(e)}", "LOGIN_CHECK_FAILED")
            return
        }
        if (profile == null) {
            setQrFailed("扫码成功但账号校验为空，未保存登录凭据", "ACCOUNT_VALIDATION_FAILED")
            return
        }
        val confirmed = candidate.withProfile(profile)
        try {
            credentialStore.save(confirmed.toStored())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            setQrFailed("登录凭据保存失败：${safeError(e)}", "CREDENTIAL_SAVE_FAILED")
            return
        }
        session = confirmed
        _state.update {
            it.copy(
                auth = AuthStatus.LOGGED_IN,
                profile = profile,
                authMessage = null,
                qr = QrLoginUiState.Idle,
                playlists = emptyList(),
                playlistsError = null,
                selectedPlaylist = null,
                playlistError = null,
            )
        }
        log("[netease] QR login success userId=${profile.userId}")
        refreshPlaylistsInternal()
    }

    fun cancelQrLogin() {
        qrJob?.cancel()
        qrJob = null
        if (_state.value.qr !is QrLoginUiState.Idle) {
            _state.update { it.copy(qr = QrLoginUiState.Idle) }
        }
    }

    private fun setQrFailed(message: String, code: String?) {
        val readable = when (code) {
            "8821" -> "网易云拒绝了本次扫码登录（8821）。请关闭后改用「手动导入 Cookie」。"
            else -> if (message.startsWith("扫码登录失败")) message else "扫码登录失败：$message"
        }
        _state.update { it.copy(qr = QrLoginUiState.Failed(readable, code)) }
        log("[netease] QR login failed code=${code ?: "unknown"} message=${LogRedactor.safeMessage(readable)}")
    }

    suspend fun importCookie(rawCookie: String): Result<Unit> {
        val cookies = parseCookieInput(rawCookie)
        val musicU = cookies["MUSIC_U"]
        if (musicU.isNullOrBlank()) {
            return Result.failure(NetEaseException("未找到 MUSIC_U，请粘贴包含 MUSIC_U=... 的完整 Cookie 字符串", "COOKIE_INVALID"))
        }
        val csrf = cookies["__csrf"] ?: cookies["__csrf_token"] ?: cookies["csrf_token"] ?: ""
        val candidate = NeteaseSession(musicU, csrf)
        val profile = try {
            metadata.account(candidate)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return Result.failure(NetEaseException("登录校验失败：${safeError(e)}", "LOGIN_CHECK_FAILED"))
        }
        if (profile == null) {
            return Result.failure(NetEaseException("Cookie 无效或已过期（账号校验为空）", "COOKIE_INVALID"))
        }
        val confirmed = candidate.withProfile(profile)
        try {
            credentialStore.save(confirmed.toStored())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return Result.failure(NetEaseException("登录凭据保存失败：${safeError(e)}", "CREDENTIAL_SAVE_FAILED"))
        }
        session = confirmed
        _state.update {
            it.copy(
                auth = AuthStatus.LOGGED_IN,
                profile = profile,
                authMessage = null,
                qr = QrLoginUiState.Idle,
                playlists = emptyList(),
                playlistsError = null,
                selectedPlaylist = null,
                playlistError = null,
            )
        }
        log("[netease] manual cookie login success userId=${profile.userId}")
        refreshPlaylistsInternal()
        return Result.success(Unit)
    }

    suspend fun logout() {
        qrJob?.cancel()
        qrJob = null
        runCatching { credentialStore.clear() }
        session = null
        _state.value = NeteaseUiState(auth = AuthStatus.LOGGED_OUT)
        log("[netease] logged out")
    }

    suspend fun refreshPlaylists(): Result<Unit> {
        if (session == null || _state.value.profile == null) {
            return Result.failure(NetEaseException("尚未登录", "NOT_LOGGED_IN"))
        }
        runCatching { refreshPlaylistsInternal() }
        val error = _state.value.playlistsError
        return if (error == null) Result.success(Unit) else Result.failure(NetEaseException(error, "PLAYLIST_LIST_FAILED"))
    }

    private suspend fun refreshPlaylistsInternal() {
        val current = session ?: return
        val profile = _state.value.profile ?: return
        _state.update { it.copy(loadingPlaylists = true, playlistsError = null) }
        try {
            val playlists = metadata.userPlaylists(profile.userId, current)
            _state.update { it.copy(loadingPlaylists = false, playlists = playlists, playlistsError = null) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            _state.update {
                it.copy(loadingPlaylists = false, playlistsError = "元数据获取失败：${safeError(e)}")
            }
        }
    }

    suspend fun search(keyword: String): Result<Unit> {
        val query = keyword.trim()
        if (query.isEmpty()) {
            _state.update { it.copy(searchError = "请输入搜索关键词") }
            return Result.failure(NetEaseException("请输入搜索关键词", "EMPTY_QUERY"))
        }
        _state.update {
            it.copy(searching = true, searchQuery = query, searchError = null, searchAttempted = true)
        }
        return try {
            val results = metadata.search(query, limit = 30, offset = 0, session = session)
            _state.update {
                it.copy(searching = false, searchResults = results, searchAttempted = true, searchError = null)
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            _state.update {
                it.copy(searching = false, searchAttempted = true, searchError = "元数据获取失败：${safeError(e)}")
            }
            Result.failure(e)
        }
    }

    suspend fun openPlaylistFromUrl(input: String): Result<PlaylistDetail> {
        return when (val link = PlaylistUrlParser.parse(input)) {
            is PlaylistLink.Invalid -> {
                val message = "歌单链接解析失败：${link.reason}"
                _state.update { it.copy(playlistError = message) }
                Result.failure(NetEaseException(message, "INVALID_PLAYLIST_LINK"))
            }
            is PlaylistLink.Playlist -> openPlaylist(link.id)
        }
    }

    suspend fun openPlaylist(id: Long): Result<PlaylistDetail> {
        _state.update { it.copy(loadingPlaylist = true, playlistError = null, selectedPlaylist = null) }
        return try {
            val detail = metadata.playlistDetail(id, session)
            _state.update { it.copy(loadingPlaylist = false, selectedPlaylist = detail, playlistError = null) }
            Result.success(detail)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val message = "元数据获取失败：${safeError(e)}"
            _state.update { it.copy(loadingPlaylist = false, playlistError = message) }
            Result.failure(e)
        }
    }

    suspend fun loadLyrics(songId: Long): Result<LyricResult> {
        return try {
            Result.success(metadata.lyric(songId, session))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(NetEaseException("元数据获取失败：${safeError(e)}", "LYRIC_FAILED"))
        }
    }

    fun clearSelectedPlaylist() {
        _state.update { it.copy(selectedPlaylist = null, playlistError = null) }
    }

    fun clearPlaylistError() {
        _state.update { it.copy(playlistError = null) }
    }

    fun clearAuthMessage() {
        _state.update { it.copy(authMessage = null) }
    }

    fun close() {
        qrJob?.cancel()
        scope.cancel()
    }

    private fun parseCookieInput(raw: String): Map<String, String> {
        val cleaned = raw.trim().removePrefix("Cookie:").removePrefix("cookie:").trim()
        if (cleaned.isEmpty()) return emptyMap()
        if (!cleaned.contains('=') && cleaned.length > 20) {
            return mapOf("MUSIC_U" to cleaned)
        }
        val normalized = cleaned.replace("\r", ";").replace("\n", ";")
        return NeteaseCookies.parseCookieString(normalized)
    }

    private fun NeteaseSession.withProfile(profile: NeteaseProfile): NeteaseSession =
        NeteaseSession(musicU = musicU, csrf = csrf, nickname = profile.nickname, userId = profile.userId)

    private fun safeError(error: Throwable): String =
        LogRedactor.safeMessage(error.message ?: error::class.simpleName ?: "未知错误")
            .replace(Regex("https?://\\S+"), "<url>")
}
