package app.lxmusic.ui

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.lxmusic.data.script.LxScriptException
import app.lxmusic.data.script.LogRedactor
import app.lxmusic.data.script.ResolveTestOutcome
import app.lxmusic.data.script.ScriptCardState
import app.lxmusic.data.script.ScriptLoadStatus
import app.lxmusic.data.script.ScriptManager
import app.lxmusic.data.script.ScriptsUiState
import app.lxmusic.data.script.SourceCardState
import app.lxmusic.domain.LxQuality
import app.lxmusic.platform.rememberScriptFilePicker
import app.lxmusic.settings.SettingKeys
import app.lxmusic.settings.SettingsRepository
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

@Composable
fun ScriptsScreen(
    manager: ScriptManager,
    settings: SettingsRepository,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val state by manager.state.collectAsState()
    val settingsState by settings.state.collectAsState()
    var banner by remember { mutableStateOf<String?>(null) }
    var showPaste by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<ScriptCardState?>(null) }
    var testTarget by remember { mutableStateOf<TestTarget?>(null) }

    val pickFile = rememberScriptFilePicker { fileName, content ->
        scope.launch {
            banner = null
            runCatching { manager.importScript(fileName, content) }
                .onFailure { banner = "导入失败：${LogRedactor.safeMessage(it.message)}" }
        }
    }

    Column(
        modifier = modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp),
    ) {
        Text("音源脚本", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            "音频 URL 只能由洛雪自定义源脚本返回。脚本运行在沙箱内，HTTP 由宿主按 sourceKey 限流后代发，不向脚本暴露文件、网络客户端或 Cookie。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(onClick = pickFile) { Text("导入 .js 文件") }
            FilledTonalButton(onClick = { showPaste = true }) { Text("粘贴脚本") }
            TextButton(onClick = {
                scope.launch {
                    banner = null
                    runCatching { manager.restore() }
                        .onFailure { banner = "重新扫描失败：${LogRedactor.safeMessage(it.message)}" }
                }
            }) { Text("重新扫描") }
        }
        Spacer(Modifier.height(12.dp))

        SummaryCard(state)

        banner?.let { message ->
            Spacer(Modifier.height(10.dp))
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(message, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = { banner = null }) { Text("知道了") }
                }
            }
        }
        Spacer(Modifier.height(12.dp))

        if (state.scripts.isEmpty()) {
            EmptyScriptsCard(pickFile, onPaste = { showPaste = true })
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                items(items = state.scripts, key = { it.id }) { card ->
                    ScriptCard(
                        card = card,
                        settings = settings,
                        settingsValues = settingsState.values,
                        onReload = { scope.launch { manager.reload(card.id) } },
                        onDelete = { deleteTarget = card },
                        onTest = { source -> testTarget = TestTarget(card.id, card.metadata.name, source) },
                        onSettingError = { banner = it },
                    )
                }
            }
        }
    }

    if (showPaste) {
        PasteScriptDialog(
            manager = manager,
            onDismiss = { showPaste = false },
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除音源脚本？") },
            text = { Text("将移除「${target.metadata.name}」（${target.fileName}）并删除本地保存的脚本文件。") },
            confirmButton = {
                TextButton(onClick = {
                    deleteTarget = null
                    scope.launch { manager.deleteScript(target.id) }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("取消") } },
        )
    }

    testTarget?.let { target ->
        ResolveTestDialog(
            manager = manager,
            scope = scope,
            target = target,
            onDismiss = { testTarget = null },
        )
    }
}

private data class TestTarget(
    val scriptId: String,
    val scriptName: String,
    val source: SourceCardState,
)

@Composable
private fun SummaryCard(state: ScriptsUiState) {
    val total = state.scripts.size
    val ready = state.scripts.count { it.status == ScriptLoadStatus.READY }
    val loading = state.scripts.count { it.status == ScriptLoadStatus.LOADING }
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = when {
                    total == 0 -> "尚未导入脚本"
                    loading > 0 -> "已就绪 $ready / $total · 正在加载 $loading"
                    else -> "已就绪 $ready / $total"
                },
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                "限流与档位覆盖由「设置 → 音源」驱动（默认 120 次/分钟 · burst 30 · 按 sourceKey 令牌桶，修改即时生效）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun EmptyScriptsCard(onPickFile: () -> Unit, onPaste: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.large,
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("还没有音源脚本", style = MaterialTheme.typography.titleLarge)
            Text(
                "导入洛雪自定义源 .js 文件（例如聚合音源脚本）后，这里会显示加载状态、声明的音源与音质档位。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onPickFile) { Text("选择 .js 文件") }
                FilledTonalButton(onClick = onPaste) { Text("粘贴脚本") }
            }
        }
    }
}

@Composable
private fun ScriptCard(
    card: ScriptCardState,
    settings: SettingsRepository,
    settingsValues: Map<String, kotlinx.serialization.json.JsonElement>,
    onReload: () -> Unit,
    onDelete: () -> Unit,
    onTest: (SourceCardState) -> Unit,
    onSettingError: (String) -> Unit,
) {
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = card.metadata.name,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val metaParts = buildList {
                        if (card.metadata.version.isNotBlank()) add("v${card.metadata.version}")
                        if (card.metadata.author.isNotBlank()) add(card.metadata.author)
                        add(card.fileName)
                    }
                    Text(
                        metaParts.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(10.dp))
                StatusBadge(card.status)
            }

            if (card.metadata.description.isNotBlank()) {
                Text(
                    card.metadata.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (card.status == ScriptLoadStatus.LOADING) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.width(18.dp).height(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("正在沙箱中执行脚本并等待 inited…", style = MaterialTheme.typography.bodySmall)
                }
            }

            card.error?.let { error ->
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("加载失败：$error", modifier = Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall)
                }
            }

            if (card.status == ScriptLoadStatus.READY) {
                if (card.sources.isEmpty()) {
                    Text("脚本未声明任何音源", color = MaterialTheme.colorScheme.error)
                } else {
                    card.sources.forEach { source ->
                        SourceRow(
                            source = source,
                            settings = settings,
                            settingsValues = settingsValues,
                            onTest = { onTest(source) },
                            onSettingError = onSettingError,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onReload, enabled = card.status != ScriptLoadStatus.LOADING) { Text("重新加载") }
                TextButton(onClick = onDelete) { Text("删除", color = MaterialTheme.colorScheme.error) }
            }
        }
    }
}

@Composable
private fun StatusBadge(status: ScriptLoadStatus) {
    val colors = MaterialTheme.colorScheme
    val (label, bg, fg) = when (status) {
        ScriptLoadStatus.LOADING -> Triple("加载中", colors.secondaryContainer, colors.onSecondaryContainer)
        ScriptLoadStatus.READY -> Triple("就绪", colors.primaryContainer, colors.onPrimaryContainer)
        ScriptLoadStatus.ERROR -> Triple("加载失败", colors.errorContainer, colors.onErrorContainer)
    }
    Surface(color = bg, contentColor = fg, shape = MaterialTheme.shapes.small) {
        Text(label, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceRow(
    source: SourceCardState,
    settings: SettingsRepository,
    settingsValues: Map<String, kotlinx.serialization.json.JsonElement>,
    onTest: () -> Unit,
    onSettingError: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    // 直接从收集到的设置值计算（随 settingsState 重组），避免读非响应式的 repository 快照导致开关不刷新
    fun boolValue(key: String, default: Boolean): Boolean =
        (settingsValues[key] as? JsonPrimitive)?.booleanOrNull ?: default
    fun longValue(key: String, default: Long): Long =
        (settingsValues[key] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: default
    val enabled = boolValue(SettingKeys.sourceEnabled(source.key), true)
    val effective = source.supportedQualities.filter { q -> boolValue(SettingKeys.sourceQuality(source.key, q), true) }
    val maxCalls = longValue(SettingKeys.sourceMaxCalls(source.key), SettingKeys.DEFAULT_LIMIT_MAX_CALLS.toLong()).toInt()
    val periodMs = longValue(SettingKeys.sourcePeriodMs(source.key), SettingKeys.DEFAULT_LIMIT_PERIOD_MS)
    val burst = longValue(SettingKeys.sourceBurst(source.key), SettingKeys.DEFAULT_LIMIT_BURST.toLong()).toInt()
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(source.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                Spacer(Modifier.width(8.dp))
                Text(
                    "key=${source.key}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                Text("启用", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(4.dp))
                Switch(
                    checked = enabled,
                    onCheckedChange = { checked ->
                        scope.launch {
                            settings.setBool(SettingKeys.sourceEnabled(source.key), checked)
                                .onFailure { onSettingError("切换音源启用状态失败：${LogRedactor.safeMessage(it.message)}") }
                        }
                    },
                )
                if (source.supportedQualities.isNotEmpty()) {
                    TextButton(
                        onClick = onTest,
                        enabled = enabled,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) {
                        Text("测试取址")
                    }
                }
            }
            if (source.supportedQualities.isEmpty()) {
                Text("未声明受支持的四档音质", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            } else {
                Text("声明档位（脚本 inited）", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    source.supportedQualities.forEach { quality ->
                        QualityChip(quality.lxKey)
                    }
                }
                Text(
                    "有效档位（设置覆盖后）",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (effective.isEmpty()) {
                    Text(
                        "无（已在设置中关闭全部档位，或音源未启用）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        effective.forEach { quality ->
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                shape = MaterialTheme.shapes.small,
                            ) {
                                Text(
                                    quality.lxKey,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                }
            }
            Text(
                "限流：$maxCalls 次 / ${if (periodMs % 1000 == 0L) "${periodMs / 1000}s" else "${periodMs / 1000.0}s"} · burst $burst（设置中可改）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (source.unknownQualities.isNotEmpty()) {
                Text(
                    "已忽略脚本声明的非四档音质：${source.unknownQualities.joinToString("、")}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
        }
    }
}

@Composable
private fun QualityChip(label: String) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        shape = MaterialTheme.shapes.small,
    ) {
        Text(label, modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp), style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun PasteScriptDialog(
    manager: ScriptManager,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var fileName by remember { mutableStateOf("粘贴脚本.js") }
    var content by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var running by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!running) onDismiss() },
        title = { Text("粘贴音源脚本") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = fileName,
                    onValueChange = { fileName = it },
                    label = { Text("文件名（可选，用于脚本没有 @name 时展示）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text("脚本内容（UTF-8 JavaScript）") },
                    placeholder = { Text("粘贴洛雪自定义源脚本…") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 170.dp, max = 280.dp),
                    textStyle = MaterialTheme.typography.bodySmall,
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                running.let {
                    if (it) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = {
            Button(
                enabled = content.isNotBlank() && !running,
                onClick = {
                    error = null
                    running = true
                    scope.launch {
                        runCatching { manager.importScript(fileName, content) }
                            .onSuccess {
                                running = false
                                onDismiss()
                            }
                            .onFailure {
                                running = false
                                error = "导入失败：${LogRedactor.safeMessage(it.message)}"
                            }
                    }
                },
            ) { Text(if (running) "导入中…" else "导入并加载") }
        },
        dismissButton = {
            TextButton(enabled = !running, onClick = onDismiss) { Text("取消") }
        },
    )
}

private const val DEFAULT_TEST_MUSIC_INFO = """{
  "name": "Whisper a Secret to Me",
  "songName": "Whisper a Secret to Me",
  "songmid": "3468201620",
  "songId": "3468201620",
  "id": 3468201620,
  "rid": 3468201620,
  "hash": "3468201620",
  "singer": "塞壬唱片-MSR/Adam Gubman",
  "albumName": "星星不愿入睡OST",
  "source": "wy",
  "meta": {
    "songId": "3468201620",
    "songmid": "3468201620",
    "rid": "3468201620"
  }
}"""

@Composable
private fun ResolveTestDialog(
    manager: ScriptManager,
    scope: kotlinx.coroutines.CoroutineScope,
    target: TestTarget,
    onDismiss: () -> Unit,
) {
    val supported = target.source.supportedQualities
    var quality by remember(target) {
        mutableStateOf<LxQuality?>(
            supported.firstOrNull { it == LxQuality.Q320 } ?: supported.lastOrNull(),
        )
    }
    var musicInfoText by remember(target) { mutableStateOf(DEFAULT_TEST_MUSIC_INFO) }
    var running by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<ResolveTestOutcome?>(null) }
    var inputError by remember { mutableStateOf<String?>(null) }
    val scrollState = rememberScrollState()

    LaunchedEffect(result, running) {
        if (result != null && !running) {
            kotlinx.coroutines.delay(80)
            runCatching { scrollState.animateScrollTo(scrollState.maxValue) }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!running) onDismiss() },
        title = { Text("测试取址 · ${target.source.name}") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 460.dp).verticalScroll(scrollState),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "脚本：${target.scriptName} · source=${target.source.key}。musicInfo 将按输入的 JSON 原样透传给脚本。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = musicInfoText,
                    onValueChange = { musicInfoText = it; inputError = null },
                    label = { Text("musicInfo JSON") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 110.dp, max = 160.dp),
                    textStyle = MaterialTheme.typography.bodySmall,
                )
                Text("音质档位（仅脚本声明的档位可选）", style = MaterialTheme.typography.labelLarge)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    supported.forEach { q ->
                        FilterChip(
                            selected = quality == q,
                            onClick = { quality = q },
                            enabled = !running,
                            label = { Text(q.lxKey) },
                        )
                    }
                }
                if (running) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.width(18.dp).height(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("等待脚本返回 musicUrl（最长 60 秒）…", style = MaterialTheme.typography.bodySmall)
                    }
                }
                inputError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                result?.let { out ->
                    val color = if (out.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                    Text(
                        if (out.ok) "取址成功" else "取址失败",
                        style = MaterialTheme.typography.titleSmall,
                        color = color,
                    )
                    SelectionContainer {
                        Text(
                            out.url ?: out.error ?: "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = quality != null && !running,
                onClick = {
                    val q = quality ?: return@Button
                    val parsed = runCatching { Json.parseToJsonElement(musicInfoText) }
                    val info = parsed.getOrNull()
                    if (info == null) {
                        inputError = "musicInfo 不是合法 JSON：${parsed.exceptionOrNull()?.message}"
                        return@Button
                    }
                    inputError = null
                    result = null
                    running = true
                    scope.launch {
                        val outcome = manager.testResolve(target.scriptId, target.source.key, q, info)
                        result = outcome
                        running = false
                        manager.log("[ui] test resolve ${target.source.key}/${q.lxKey} ok=${outcome.ok}")
                    }
                },
            ) { Text(if (running) "取址中…" else "开始取址") }
        },
        dismissButton = {
            TextButton(enabled = !running, onClick = onDismiss) { Text("关闭") }
        },
    )
}
