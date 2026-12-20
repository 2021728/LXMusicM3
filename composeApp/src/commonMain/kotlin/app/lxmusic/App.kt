package app.lxmusic

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.lxmusic.data.download.SourceCatalog
import app.lxmusic.platform.rememberDownloadController
import app.lxmusic.platform.rememberNeteaseController
import app.lxmusic.platform.rememberScriptManager
import app.lxmusic.platform.rememberSettingsRepository
import app.lxmusic.settings.SettingsSchemaBuilder
import app.lxmusic.ui.DownloadsScreen
import app.lxmusic.ui.LxMusicTheme
import app.lxmusic.ui.NeteaseScreen
import app.lxmusic.ui.ScriptsScreen
import app.lxmusic.ui.SettingsScreen
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

private enum class Destination(val label: String, val glyph: String) {
    Downloads("下载", "↓"),
    Sources("音源", "♪"),
    Netease("网易云", "☁"),
    Settings("设置", "⚙"),
}

@Composable
fun App() {
    LxMusicTheme {
        val settings = rememberSettingsRepository()
        val manager = rememberScriptManager()
        val netease = rememberNeteaseController(settings)
        val downloads = rememberDownloadController(manager, netease, settings)
        var destination by remember { mutableStateOf(Destination.Sources) }

        LaunchedEffect(settings) {
            runCatching { settings.initialize() }
        }
        LaunchedEffect(manager) {
            runCatching { manager.restore() }
        }
        LaunchedEffect(netease) {
            runCatching { netease.initialize() }
        }
        LaunchedEffect(downloads) {
            runCatching { downloads.initialize() }
        }
        // 脚本声明变化 → 重建动态音源 Schema（启停/限流/档位开关/顺序）；任何设置值变化 → 限流配置即时生效。
        // 注意：StateFlow 不是 Compose Snapshot 状态，不能用 snapshotFlow；使用 combine 并过滤只含 schemas 的重复发射，避免自触发循环。
        LaunchedEffect(manager, settings) {
            combine(manager.state, settings.state) { scriptsUi, settingsUi ->
                Triple(scriptsUi.scripts, settingsUi.values, settingsUi.loaded)
            }.distinctUntilChanged().collectLatest { (scripts, _, loaded) ->
                settings.setDynamicSchemas(SettingsSchemaBuilder.sourceSchemas(SourceCatalog.declInfos(scripts)))
                if (loaded) {
                    manager.rateLimits.updateConfigs(SourceCatalog.rateLimitConfigs(scripts, settings))
                }
            }
        }

        val inner: @Composable () -> Unit = {
            when (destination) {
                Destination.Downloads -> DownloadsScreen(
                    controller = downloads,
                    modifier = Modifier.fillMaxSize(),
                )
                Destination.Sources -> ScriptsScreen(
                    manager = manager,
                    settings = settings,
                    modifier = Modifier.fillMaxSize(),
                )
                Destination.Netease -> NeteaseScreen(
                    controller = netease,
                    downloads = downloads,
                    scriptsManager = manager,
                    settings = settings,
                    modifier = Modifier.fillMaxSize(),
                )
                Destination.Settings -> SettingsScreen(
                    settings = settings,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing),
            ) {
                if (maxWidth >= 760.dp) {
                    Row(modifier = Modifier.fillMaxSize()) {
                        NavigationRail(
                            modifier = Modifier.fillMaxHeight(),
                            containerColor = MaterialTheme.colorScheme.surface,
                        ) {
                            Destination.entries.forEach { item ->
                                NavigationRailItem(
                                    selected = destination == item,
                                    onClick = { destination = item },
                                    icon = { GlyphBadge(item.glyph, selected = destination == item) },
                                    label = { Text(item.label) },
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .background(MaterialTheme.colorScheme.background),
                        ) {
                            inner()
                        }
                    }
                } else {
                    Scaffold(
                        bottomBar = {
                            NavigationBar {
                                Destination.entries.forEach { item ->
                                    NavigationBarItem(
                                        selected = destination == item,
                                        onClick = { destination = item },
                                        icon = { GlyphBadge(item.glyph, selected = destination == item) },
                                        label = { Text(item.label, textAlign = TextAlign.Center) },
                                    )
                                }
                            }
                        },
                    ) { padding ->
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(padding)
                                .background(MaterialTheme.colorScheme.background),
                        ) {
                            inner()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GlyphBadge(glyph: String, selected: Boolean) {
    val colors = MaterialTheme.colorScheme
    Surface(
        color = if (selected) colors.primaryContainer else colors.surfaceVariant,
        contentColor = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
        shape = MaterialTheme.shapes.small,
    ) {
        Text(
            text = glyph,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelLarge,
        )
    }
}
