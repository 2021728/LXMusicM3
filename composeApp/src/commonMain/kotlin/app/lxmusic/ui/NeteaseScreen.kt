package app.lxmusic.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.lxmusic.data.download.DownloadController
import app.lxmusic.data.download.SourceCatalog
import app.lxmusic.data.netease.AuthStatus
import app.lxmusic.data.script.ScriptManager
import app.lxmusic.domain.LxQuality
import app.lxmusic.settings.SettingKeys
import app.lxmusic.settings.SettingsRepository
import app.lxmusic.data.netease.LyricResult
import app.lxmusic.data.netease.NeteaseController
import app.lxmusic.data.netease.PlaylistDetail
import app.lxmusic.data.netease.PlaylistSummary
import app.lxmusic.data.netease.QrLoginUiState
import app.lxmusic.data.netease.QrMatrix
import app.lxmusic.domain.Song
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private enum class NeteaseTab(val label: String) {
    Playlists("我的歌单"),
    Link("链接解析"),
    Search("搜索"),
}

/** 批量下载请求：整张歌单或歌单中勾选的歌曲。 */
private data class BatchRequest(
    val dialogTitle: String,
    val playlistName: String,
    val songs: List<Song>,
)

@Composable
fun NeteaseScreen(
    controller: NeteaseController,
    downloads: DownloadController,
    scriptsManager: ScriptManager,
    settings: SettingsRepository,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val state by controller.state.collectAsState()
    val scriptsState by scriptsManager.state.collectAsState()
    val settingsState by settings.state.collectAsState()
    var tab by remember { mutableStateOf(NeteaseTab.Playlists) }
    var showQr by remember { mutableStateOf(false) }
    var showCookie by remember { mutableStateOf(false) }
    var linkInput by remember { mutableStateOf("") }
    var searchInput by remember { mutableStateOf("") }
    var lyricTarget by remember { mutableStateOf<Song?>(null) }
    var downloadTarget by remember { mutableStateOf<Song?>(null) }
    var batchRequest by remember { mutableStateOf<BatchRequest?>(null) }
    var queuedNotice by remember { mutableStateOf<String?>(null) }
    // 重新计算时机：脚本加载/改变、设置中的启停/档位/顺序/偏好顺序变化
    val availableQualities = SourceCatalog.availableQualities(scriptsState, settings)
    val enabledSources = SourceCatalog.enabledSources(scriptsState.scripts, settings)
    val preferredOrder = remember(settingsState.values) {
        (settingsState.values[SettingKeys.PREFERRED_ORDER] as? JsonArray)
            ?.mapNotNull { el -> (el as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(LxQuality::fromLxKey) }
            ?.distinct()
            .orEmpty()
            .ifEmpty { listOf(LxQuality.FLAC24, LxQuality.FLAC, LxQuality.Q320, LxQuality.Q128) }
    }

    LaunchedEffect(showQr) {
        if (showQr) controller.startQrLogin()
    }
    LaunchedEffect(state.auth) {
        if (state.auth == AuthStatus.LOGGED_IN && showQr) showQr = false
    }

    Column(
        modifier = modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp),
    ) {
        Text("网易云", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            "搜索、歌单、歌曲详情与歌词走网易云元数据接口。登录仅影响元数据完整度（歌单、歌词、封面），不影响下载音质；音频地址仍只由音源脚本返回。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))

        AuthCard(
            state = state,
            controller = controller,
            onQrLogin = { showQr = true },
            onImportCookie = { showCookie = true },
            onRetryInit = { scope.launch { controller.initialize() } },
            onLogout = { scope.launch { controller.logout() } },
        )

        state.playlistError?.let { error ->
            Spacer(Modifier.height(8.dp))
            ErrorBanner(error, onDismiss = { controller.clearPlaylistError() })
        }
        queuedNotice?.let { notice ->
            Spacer(Modifier.height(8.dp))
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(notice, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = { queuedNotice = null }) { Text("知道了") }
                }
            }
        }
        Spacer(Modifier.height(10.dp))

        val selected = state.selectedPlaylist
        if (selected != null) {
            PlaylistDetailContent(
                playlist = selected,
                modifier = Modifier.fillMaxSize(),
                onBack = { controller.clearSelectedPlaylist() },
                onLyric = { lyricTarget = it },
                onDownload = { downloadTarget = it },
                onDownloadAll = {
                    batchRequest = BatchRequest("一键下载歌单", selected.name, selected.tracks)
                },
                onDownloadSelected = { songs ->
                    batchRequest = BatchRequest("下载选中歌曲", selected.name, songs)
                },
            )
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NeteaseTab.entries.forEach { item ->
                    FilterChip(
                        selected = tab == item,
                        onClick = {
                            tab = item
                            controller.clearPlaylistError()
                        },
                        label = { Text(item.label) },
                    )
                }
            }
            if (state.loadingPlaylist) {
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            Spacer(Modifier.height(10.dp))

            Box(modifier = Modifier.fillMaxSize()) {
                when (tab) {
                    NeteaseTab.Playlists -> PlaylistsContent(
                        state = state,
                        controller = controller,
                        scope = scope,
                    )
                    NeteaseTab.Link -> LinkContent(
                        input = linkInput,
                        onInputChange = { linkInput = it },
                        loading = state.loadingPlaylist,
                        onParse = { scope.launch { controller.openPlaylistFromUrl(linkInput) } },
                    )
                    NeteaseTab.Search -> SearchContent(
                        input = searchInput,
                        onInputChange = { searchInput = it },
                        state = state,
                        onSearch = { scope.launch { controller.search(searchInput) } },
                        onLyric = { lyricTarget = it },
                        onDownload = { downloadTarget = it },
                    )
                }
            }
        }
    }

    if (showQr) {
        QrLoginDialog(
            qr = state.qr,
            onRefresh = { controller.startQrLogin() },
            onDismiss = {
                showQr = false
                controller.cancelQrLogin()
            },
        )
    }

    if (showCookie) {
        ManualCookieDialog(
            onDismiss = { showCookie = false },
            onSubmit = { raw ->
                controller.importCookie(raw).map { }
            },
        )
    }

    lyricTarget?.let { song ->
        LyricDialog(
            controller = controller,
            song = song,
            onDismiss = { lyricTarget = null },
        )
    }

    downloadTarget?.let { song ->
        DownloadDialog(
            song = song,
            availableQualities = availableQualities,
            preferredOrder = preferredOrder,
            enabledSourceCount = enabledSources.size,
            onDismiss = { downloadTarget = null },
            onEnqueue = { order ->
                downloads.enqueue(song = song, preferredOrder = order, sourceChoices = enabledSources)
                queuedNotice = "已加入下载队列：${song.title}（到「下载」页查看进度）"
                downloadTarget = null
            },
        )
    }

    batchRequest?.let { request ->
        BatchDownloadDialog(
            dialogTitle = request.dialogTitle,
            playlistName = request.playlistName,
            songs = request.songs,
            availableQualities = availableQualities,
            preferredOrder = preferredOrder,
            enabledSourceCount = enabledSources.size,
            onDismiss = { batchRequest = null },
            onEnqueue = { order ->
                val ids = downloads.enqueueMany(
                    songs = request.songs,
                    preferredOrder = order,
                    sourceChoices = enabledSources,
                )
                queuedNotice = "已加入 ${ids.size} 首歌曲到下载队列（到「下载」页查看进度）"
                batchRequest = null
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DownloadDialog(
    song: Song,
    availableQualities: List<LxQuality>,
    preferredOrder: List<LxQuality>,
    enabledSourceCount: Int,
    onDismiss: () -> Unit,
    onEnqueue: (List<LxQuality>) -> Unit,
) {
    val options = availableQualities.ifEmpty { emptyList() }
    var selected by remember(song.uid, options) { mutableStateOf(options.firstOrNull()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text("下载歌曲", style = MaterialTheme.typography.titleMedium)
                Text(song.title, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "可选档位是当前启用音源（$enabledSourceCount 个）有效档位的并集；音频地址只由脚本返回，下载请求不带网易云 Cookie。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (options.isEmpty()) {
                    Text(
                        "当前没有可用档位：请先在「音源」导入并启用脚本，或在「设置 → 音源」中开启至少一个共享档位。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    Text("选择首选档位（失败时按偏好顺序向下回退）", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        options.forEach { q ->
                            FilterChip(
                                selected = selected == q,
                                onClick = { selected = q },
                                label = { Text(q.lxKey) },
                            )
                        }
                    }
                    val orderPreview = selected?.let { sel ->
                        val idx = preferredOrder.indexOf(sel)
                        val chain = if (idx >= 0) preferredOrder.drop(idx).filter { it in options } else listOf(sel) + options.filter { it != sel }
                        chain.joinToString(" → ") { it.lxKey }
                    }.orEmpty()
                    if (orderPreview.isNotBlank()) {
                        Text("回退顺序：$orderPreview", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = selected != null,
                onClick = {
                    val sel = selected ?: return@Button
                    val idx = preferredOrder.indexOf(sel)
                    val order = if (idx >= 0) preferredOrder.drop(idx).filter { it in options }.ifEmpty { listOf(sel) }
                    else listOf(sel) + options.filter { it != sel }
                    onEnqueue(order)
                },
            ) { Text("加入下载队列") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BatchDownloadDialog(
    dialogTitle: String,
    playlistName: String,
    songs: List<Song>,
    availableQualities: List<LxQuality>,
    preferredOrder: List<LxQuality>,
    enabledSourceCount: Int,
    onDismiss: () -> Unit,
    onEnqueue: (List<LxQuality>) -> Unit,
) {
    val options = availableQualities
    var selected by remember(dialogTitle, playlistName, songs.size, options) { mutableStateOf(options.firstOrNull()) }
    val count = songs.size
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(dialogTitle, style = MaterialTheme.typography.titleMedium)
                Text(
                    playlistName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (count > 0) "将把所选 $count 首歌曲全部加入下载队列。" else "没有可下载的歌曲。",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "可选档位是当前启用音源（$enabledSourceCount 个）有效档位的并集；音频地址只由脚本返回，下载请求不带网易云 Cookie。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (options.isEmpty()) {
                    Text(
                        "当前没有可用档位：请先在「音源」导入并启用脚本，或在「设置 → 音源」中开启至少一个档位。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    Text("选择首选档位（失败时按偏好顺序向下回退）", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        options.forEach { q ->
                            FilterChip(
                                selected = selected == q,
                                onClick = { selected = q },
                                label = { Text(q.lxKey) },
                            )
                        }
                    }
                    val orderPreview = selected?.let { sel ->
                        val idx = preferredOrder.indexOf(sel)
                        val chain = if (idx >= 0) preferredOrder.drop(idx).filter { it in options } else listOf(sel) + options.filter { it != sel }
                        chain.joinToString(" → ") { it.lxKey }
                    }.orEmpty()
                    if (orderPreview.isNotBlank()) {
                        Text("回退顺序：$orderPreview", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = selected != null && count > 0,
                onClick = {
                    val sel = selected ?: return@Button
                    val idx = preferredOrder.indexOf(sel)
                    val order = if (idx >= 0) preferredOrder.drop(idx).filter { it in options }.ifEmpty { listOf(sel) }
                    else listOf(sel) + options.filter { it != sel }
                    onEnqueue(order)
                },
            ) { Text(if (count > 0) "加入下载队列（$count 首）" else "加入下载队列") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun AuthCard(
    state: app.lxmusic.data.netease.NeteaseUiState,
    controller: NeteaseController,
    onQrLogin: () -> Unit,
    onImportCookie: () -> Unit,
    onRetryInit: () -> Unit,
    onLogout: () -> Unit,
) {
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (state.auth) {
                AuthStatus.CHECKING -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("正在检查登录态…", style = MaterialTheme.typography.bodyMedium)
                    }
                }
                AuthStatus.LOGGED_OUT -> {
                    state.authMessage?.let { message ->
                        Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("未登录（不影响下载音质）", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "登录后可获取我的歌单与更完整歌词/封面元数据。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (state.authMessage != null) {
                            TextButton(onClick = onRetryInit) { Text("重试") }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onQrLogin) { Text("扫码登录") }
                        FilledTonalButton(onClick = onImportCookie) { Text("手动导入 Cookie") }
                    }
                }
                AuthStatus.LOGGED_IN -> {
                    val profile = state.profile
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(38.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    profile?.nickname?.firstOrNull()?.toString() ?: "云",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                profile?.nickname ?: "已登录",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                "UID ${profile?.userId ?: "-"} · 登录不影响下载音质",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        TextButton(onClick = onLogout) { Text("退出登录") }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaylistsContent(
    state: app.lxmusic.data.netease.NeteaseUiState,
    controller: NeteaseController,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    when {
        state.auth != AuthStatus.LOGGED_IN -> {
            HintCard("登录后可查看「我的歌单」。也可以直接到「链接解析」或「搜索」以未登录状态获取元数据。")
        }
        state.loadingPlaylists && state.playlists.isEmpty() -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text("正在加载歌单…", style = MaterialTheme.typography.bodyMedium)
            }
        }
        state.playlistsError != null && state.playlists.isEmpty() -> {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ErrorBanner(state.playlistsError)
                Button(onClick = { scope.launch { controller.refreshPlaylists() } }) { Text("重试") }
            }
        }
        state.playlists.isEmpty() -> {
            HintCard("暂无歌单（或该账号没有公开歌单）。")
        }
        else -> {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                items(items = state.playlists, key = { it.id }) { playlist ->
                    PlaylistRow(playlist) {
                        scope.launch { controller.openPlaylist(playlist.id) }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaylistRow(playlist: PlaylistSummary, onClick: () -> Unit) {
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(44.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text("♫", style = MaterialTheme.typography.titleMedium)
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    playlist.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${playlist.trackCount} 首" + (playlist.creatorNickname?.let { " · $it" } ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text("›", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun LinkContent(
    input: String,
    onInputChange: (String) -> Unit,
    loading: Boolean,
    onParse: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            value = input,
            onValueChange = onInputChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("歌单链接或歌单 ID") },
            placeholder = { Text("https://music.163.com/m/playlist?id=2081075687") },
            maxLines = 3,
            enabled = !loading,
        )
        Button(
            onClick = onParse,
            enabled = input.isNotBlank() && !loading,
        ) {
            Text(if (loading) "解析并加载中…" else "解析并加载歌单")
        }
        Text(
            "支持：music.163.com 的 #/playlist?id=、/playlist?id=、/playlist/<id>、y.music.163.com/m/playlist?id= 以及纯数字 ID。歌曲/专辑/歌手链接会被明确拒绝。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SearchContent(
    input: String,
    onInputChange: (String) -> Unit,
    state: app.lxmusic.data.netease.NeteaseUiState,
    onSearch: () -> Unit,
    onLyric: (Song) -> Unit,
    onDownload: (Song) -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = input,
                onValueChange = onInputChange,
                modifier = Modifier.weight(1f),
                label = { Text("歌曲 / 歌手 / 专辑") },
                singleLine = true,
                enabled = !state.searching,
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = onSearch,
                enabled = input.isNotBlank() && !state.searching,
            ) {
                Text(if (state.searching) "搜索中…" else "搜索")
            }
        }
        if (state.searching) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        state.searchError?.let { error ->
            ErrorBanner(error)
        }
        when {
            state.searchResults.isNotEmpty() -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    items(items = state.searchResults, key = { it.uid }) { song ->
                        SongRow(song = song, onLyric = { onLyric(song) }, onDownload = { onDownload(song) })
                    }
                }
            }
            state.searchAttempted && !state.searching && state.searchError == null -> {
                HintCard("未找到相关歌曲。")
            }
            else -> {
                HintCard("可搜索歌曲并获取歌曲详情、封面与歌词；搜索不需要登录。")
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlaylistDetailContent(
    playlist: PlaylistDetail,
    modifier: Modifier = Modifier,
    onBack: () -> Unit,
    onLyric: (Song) -> Unit,
    onDownload: (Song) -> Unit,
    onDownloadAll: () -> Unit,
    onDownloadSelected: (List<Song>) -> Unit,
) {
    // 勾选状态：歌单变化/重新打开时重置；索引定位可兼容歌单内重复歌曲
    var selectedIndices by remember(playlist.id, playlist.tracks.size) { mutableStateOf(setOf<Int>()) }
    val allSelected = playlist.tracks.isNotEmpty() && selectedIndices.size == playlist.tracks.size
    Column(modifier = modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← 返回") }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    playlist.name,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${playlist.creatorNickname ?: "未知创建者"} · 共 ${playlist.trackCount} 首 · 已加载 ${playlist.tracks.size} 首",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (!playlist.description.isNullOrBlank()) {
            Text(
                playlist.description.take(200),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            )
        }
        Spacer(Modifier.height(6.dp))
        if (playlist.tracks.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Button(
                    onClick = onDownloadAll,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                ) { Text("一键下载歌单（${playlist.tracks.size} 首）") }
                FilledTonalButton(
                    onClick = {
                        onDownloadSelected(playlist.tracks.filterIndexed { i, _ -> i in selectedIndices })
                    },
                    enabled = selectedIndices.isNotEmpty(),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                ) { Text("下载选中歌曲（${selectedIndices.size} 首）") }
                TextButton(onClick = {
                    selectedIndices = if (allSelected) emptySet() else playlist.tracks.indices.toSet()
                }) { Text(if (allSelected) "取消全选" else "全选") }
            }
            Spacer(Modifier.height(2.dp))
            Text(
                "勾选歌曲行左侧复选框后点击「下载选中歌曲」，或直接一键下载整张歌单；均可在「下载」页查看进度",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
        }
        if (playlist.tracks.isEmpty()) {
            HintCard("该歌单没有可显示的歌曲（可能需要登录或歌单为空）。")
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                itemsIndexed(
                    items = playlist.tracks,
                    key = { index, song -> "$index-${song.uid}" },
                ) { index, song ->
                    SongRow(
                        song = song,
                        index = index + 1,
                        onLyric = { onLyric(song) },
                        onDownload = { onDownload(song) },
                        checkable = true,
                        checked = index in selectedIndices,
                        onToggleChecked = {
                            selectedIndices = if (index in selectedIndices) selectedIndices - index else selectedIndices + index
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SongRow(
    song: Song,
    index: Int? = null,
    onLyric: () -> Unit,
    onDownload: () -> Unit = {},
    checkable: Boolean = false,
    checked: Boolean = false,
    onToggleChecked: () -> Unit = {},
) {
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (checkable) {
                Checkbox(
                    checked = checked,
                    onCheckedChange = { onToggleChecked() },
                )
            }
            if (index != null) {
                Text(
                    index.toString(),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(28.dp),
                )
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    song.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    song.artists.joinToString(" / ").ifBlank { "未知艺术家" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val albumAndDuration = buildString {
                    if (song.album.isNotBlank()) append(song.album)
                    song.durationMs?.let { ms ->
                        if (isNotEmpty()) append(" · ")
                        append(formatDuration(ms))
                    }
                }
                if (albumAndDuration.isNotBlank()) {
                    Text(
                        albumAndDuration,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            FilledTonalButton(
                onClick = onDownload,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) { Text("下载") }
            TextButton(onClick = onLyric) { Text("歌词") }
        }
    }
}

@Composable
private fun HintCard(text: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        shape = MaterialTheme.shapes.medium,
    ) {
        Text(
            text,
            modifier = Modifier.padding(14.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ErrorBanner(message: String, onDismiss: (() -> Unit)? = null) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(message, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            if (onDismiss != null) {
                TextButton(onClick = onDismiss) { Text("知道了") }
            }
        }
    }
}

@Composable
private fun QrLoginDialog(
    qr: QrLoginUiState,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("扫码登录网易云") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (qr) {
                    QrLoginUiState.Idle, QrLoginUiState.Preparing -> {
                        CircularProgressIndicator(modifier = Modifier.size(36.dp))
                        Text("正在生成二维码…", style = MaterialTheme.typography.bodyMedium)
                    }
                    is QrLoginUiState.Waiting -> {
                        QrCanvas(qr.matrix, Modifier.size(230.dp))
                        Text("请用网易云音乐 App 扫码并确认登录", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "二维码在本机生成，不上传任何第三方服务。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    is QrLoginUiState.Scanned -> {
                        QrCanvas(qr.matrix, Modifier.size(230.dp))
                        Text("已扫码，请在手机上确认登录", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "确认后会自动校验账号并保存登录态。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    QrLoginUiState.Expired -> {
                        Text("二维码已过期", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "请点击下方「刷新二维码」重新生成。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                    is QrLoginUiState.Failed -> {
                        Text(qr.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "也可以关闭后使用「手动导入 Cookie」完成登录。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onRefresh,
                enabled = qr != QrLoginUiState.Preparing && qr != QrLoginUiState.Idle,
            ) { Text(if (qr is QrLoginUiState.Failed || qr is QrLoginUiState.Expired) "刷新二维码" else "重新生成") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

@Composable
private fun QrCanvas(matrix: QrMatrix, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        color = Color.White,
        shape = MaterialTheme.shapes.medium,
    ) {
        Canvas(modifier = Modifier.fillMaxSize().padding(10.dp)) {
            val n = matrix.size
            if (n <= 0 || matrix.cells.size < n) return@Canvas
            val cell = size.minDimension / n.toFloat()
            for (row in 0 until n) {
                val cellsRow = matrix.cells[row]
                for (col in 0 until n) {
                    if (col < cellsRow.size && cellsRow[col]) {
                        drawRect(
                            color = Color.Black,
                            topLeft = Offset(col * cell, row * cell),
                            size = Size(cell + 0.5f, cell + 0.5f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ManualCookieDialog(
    onDismiss: () -> Unit,
    onSubmit: suspend (String) -> Result<Unit>,
) {
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var running by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!running) onDismiss() },
        title = { Text("手动导入 Cookie") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "适用场景：扫码被风控（8821）或已从浏览器登录。仅保存 MUSIC_U 与 __csrf，本地加密存储；不会写入日志，也不会交给音源脚本。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it; error = null },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 130.dp, max = 220.dp),
                    label = { Text("Cookie 字符串") },
                    placeholder = { Text("MUSIC_U=...; __csrf=...") },
                    enabled = !running,
                    textStyle = MaterialTheme.typography.bodySmall,
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (running) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            Button(
                enabled = text.isNotBlank() && !running,
                onClick = {
                    error = null
                    running = true
                    scope.launch {
                        val result = runCatching { onSubmit(text) }
                            .getOrElse { Result.failure(it) }
                        running = false
                        result.fold(
                            onSuccess = { onDismiss() },
                            onFailure = { error = it.message ?: "Cookie 校验失败" },
                        )
                    }
                },
            ) { Text(if (running) "校验中…" else "校验并保存") }
        },
        dismissButton = {
            TextButton(enabled = !running, onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun LyricDialog(
    controller: NeteaseController,
    song: Song,
    onDismiss: () -> Unit,
) {
    var loading by remember(song.uid) { mutableStateOf(true) }
    var error by remember(song.uid) { mutableStateOf<String?>(null) }
    var lyric by remember(song.uid) { mutableStateOf<LyricResult?>(null) }

    LaunchedEffect(song.uid) {
        loading = true
        error = null
        val id = song.uid.toLongOrNull()
        if (id == null) {
            loading = false
            error = "元数据获取失败：歌曲 ID 无效"
            return@LaunchedEffect
        }
        controller.loadLyrics(id).fold(
            onSuccess = {
                lyric = it
                loading = false
            },
            onFailure = {
                error = it.message ?: "元数据获取失败"
                loading = false
            },
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(song.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    song.artists.joinToString(" / "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        text = {
            Box(modifier = Modifier.fillMaxWidth().heightIn(min = 100.dp, max = 420.dp).verticalScroll(rememberScrollState())) {
                when {
                    loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("正在获取歌词…", style = MaterialTheme.typography.bodyMedium)
                    }
                    error != null -> Text(error ?: "", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    lyric != null -> {
                        val display = lyric?.displayText.orEmpty()
                        SelectionContainer {
                            Text(
                                display.ifBlank { "暂无歌词" },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

private fun formatDuration(ms: Long): String {
    val totalSeconds = (ms / 1000).coerceAtLeast(0)
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "$minutes:${seconds.toString().padStart(2, '0')}"
}
