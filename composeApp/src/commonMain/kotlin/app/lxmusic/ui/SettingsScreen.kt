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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.lxmusic.platform.rememberSafTreePicker
import app.lxmusic.settings.SelectOption
import app.lxmusic.settings.SettingCategory
import app.lxmusic.settings.SettingKeys
import app.lxmusic.settings.SettingSchema
import app.lxmusic.settings.SettingType
import app.lxmusic.settings.SettingsRepository
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    settings: SettingsRepository,
    modifier: Modifier = Modifier,
) {
    val state by settings.state.collectAsState()
    val scope = rememberCoroutineScope()
    var confirmReset by remember { mutableStateOf(false) }

    Column(modifier = modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("设置", style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(4.dp))
                Text(
                    "全部设置项由 Schema 驱动：新增一条 SettingSchema 即自动出现在此页并获得校验，无需修改 UI 代码。修改即时生效（限流、偏好顺序、标签策略等）。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = { confirmReset = true }) { Text("恢复默认") }
        }
        Spacer(Modifier.height(10.dp))

        if (!state.loaded) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.width(20.dp).height(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text("正在读取设置…", style = MaterialTheme.typography.bodyMedium)
            }
            return@Column
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(bottom = 28.dp),
        ) {
            SettingCategory.entries.forEach { category ->
                val items = state.schemas.filter { it.category == category }
                if (items.isEmpty() && category != SettingCategory.STORAGE) return@forEach
                item(key = "header-${category.name}") {
                    Text(
                        category.label,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                items.filter { it.category == category }.forEach { schema ->
                    item(key = schema.key) {
                        SettingCard(settings = settings, schema = schema, stateVersion = state.values)
                    }
                }
                if (category == SettingCategory.STORAGE) {
                    item(key = "saf-extra") {
                        SafDirectoryCard(settings, scope)
                    }
                }
            }
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("恢复全部设置默认值？") },
            text = { Text("将清空已修改的设置项并使用默认值；已保存的网易云登录凭据与音源脚本不受影响。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmReset = false
                    scope.launch { settings.resetToDefaults() }
                }) { Text("恢复默认", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun SafDirectoryCard(settings: SettingsRepository, scope: kotlinx.coroutines.CoroutineScope) {
    val picker = rememberSafTreePicker { uri, _ ->
        scope.launch { settings.setString(SettingKeys.STORAGE_SAF_TREE_URI, uri) }
    } ?: return
    val state by settings.state.collectAsState()
    val uri = (state.values[SettingKeys.STORAGE_SAF_TREE_URI] as? JsonPrimitive)?.contentOrNull.orEmpty()
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Android SAF 输出目录", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
            Text(
                if (uri.isBlank()) "尚未授权系统目录：当前写入应用外部目录（无需存储权限）。授权后将同时导出到所选系统目录。"
                else "已授权：$uri",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = picker) { Text(if (uri.isBlank()) "选择 SAF 目录" else "重新选择目录") }
                if (uri.isNotBlank()) {
                    TextButton(onClick = { scope.launch { settings.setString(SettingKeys.STORAGE_SAF_TREE_URI, "") } }) {
                        Text("清除授权")
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingCard(
    settings: SettingsRepository,
    schema: SettingSchema,
    stateVersion: Map<String, kotlinx.serialization.json.JsonElement>,
) {
    val scope = rememberCoroutineScope()
    val raw = stateVersion[schema.key] ?: schema.defaultValue
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(schema.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
            if (schema.description.isNotBlank()) {
                Text(schema.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(2.dp))
            when (schema.type) {
                SettingType.TOGGLE -> ToggleControl(schema, raw, stateVersion) { value ->
                    scope.launch { settings.setBool(schema.key, value) }
                }
                SettingType.SLIDER -> SliderControl(schema, raw) { value ->
                    scope.launch { settings.setLong(schema.key, value) }
                }
                SettingType.SELECT -> SelectControl(schema, raw, stateVersion) { value ->
                    scope.launch { settings.setString(schema.key, value) }
                }
                SettingType.TEXT -> TextControl(schema, raw, stateVersion) { value ->
                    settings.setString(schema.key, value)
                }
                SettingType.DURATION -> DurationControl(schema, raw, stateVersion) { value ->
                    settings.setLong(schema.key, value)
                }
                SettingType.ORDERED_LIST -> OrderedListControl(settings, schema, stateVersion)
            }
        }
    }
}

@Composable
private fun ToggleControl(
    schema: SettingSchema,
    raw: kotlinx.serialization.json.JsonElement,
    stateVersion: Map<String, kotlinx.serialization.json.JsonElement>,
    onChange: (Boolean) -> Unit,
) {
    val checked = (raw as? JsonPrimitive)?.booleanOrNull ?: false
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(if (checked) "已开启" else "已关闭", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun SliderControl(
    schema: SettingSchema,
    raw: kotlinx.serialization.json.JsonElement,
    onCommit: (Long) -> Unit,
) {
    val stored = (raw as? JsonPrimitive)?.contentOrNull?.toFloatOrNull() ?: 0f
    var draft by remember(schema.key, stored) { mutableStateOf(stored) }
    val min = (schema.min ?: 0.0).toFloat()
    val max = (schema.max ?: 100.0).toFloat()
    val step = (schema.step ?: 1.0).toFloat()
    val steps = if (step > 0) ((max - min) / step).roundToInt().coerceAtLeast(0) - 1 else 0
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Slider(
                value = draft.coerceIn(min, max),
                onValueChange = { draft = it },
                valueRange = min..max,
                steps = steps.coerceAtLeast(0),
                onValueChangeFinished = { onCommit(draft.roundToInt().toLong()) },
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(10.dp))
            Text("${draft.roundToInt()} ${schema.unit}".trim(), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SelectControl(
    schema: SettingSchema,
    raw: kotlinx.serialization.json.JsonElement,
    stateVersion: Map<String, kotlinx.serialization.json.JsonElement>,
    onChange: (String) -> Unit,
) {
    val current = (raw as? JsonPrimitive)?.contentOrNull.orEmpty()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        schema.options.forEach { option: SelectOption ->
            FilterChip(
                selected = current == option.value,
                onClick = { if (current != option.value) onChange(option.value) },
                label = { Text(option.label) },
            )
        }
    }
}

@Composable
private fun TextControl(
    schema: SettingSchema,
    raw: kotlinx.serialization.json.JsonElement,
    stateVersion: Map<String, kotlinx.serialization.json.JsonElement>,
    onApply: suspend (String) -> Result<Unit>,
) {
    val scope = rememberCoroutineScope()
    val stored = (raw as? JsonPrimitive)?.contentOrNull.orEmpty()
    var draft by remember(schema.key, stored) { mutableStateOf(stored) }
    var error by remember(schema.key) { mutableStateOf<String?>(null) }
    var busy by remember(schema.key) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it; error = null },
            modifier = Modifier.fillMaxWidth(),
            singleLine = schema.key != SettingKeys.NETEASE_UA,
            label = { Text(if (schema.defaultValue == JsonPrimitive("")) "当前值（留空使用默认）" else "当前值") },
            isError = error != null,
            textStyle = MaterialTheme.typography.bodySmall,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            }
            if (error == null) Spacer(Modifier.weight(1f))
            TextButton(
                enabled = draft != stored && !busy,
                onClick = {
                    busy = true
                    scope.launch {
                        onApply(draft).fold(
                            onSuccess = { error = null },
                            onFailure = { error = it.message?.take(160) ?: "保存失败" },
                        )
                        busy = false
                    }
                },
            ) { Text(if (busy) "保存中…" else "应用") }
        }
    }
}

@Composable
private fun DurationControl(
    schema: SettingSchema,
    raw: kotlinx.serialization.json.JsonElement,
    stateVersion: Map<String, kotlinx.serialization.json.JsonElement>,
    onApplyMs: suspend (Long) -> Result<Unit>,
) {
    val scope = rememberCoroutineScope()
    val storedMs = (raw as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L
    val fmt: (Long) -> String = { ms ->
        if (ms % 1000 == 0L) (ms / 1000).toString() else (ms / 1000.0).toString()
    }
    var draft by remember(schema.key, storedMs) {
        val ms = storedMs
        mutableStateOf(if (ms % 1000 == 0L) (ms / 1000).toString() else (ms / 1000.0).toString())
    }
    var error by remember(schema.key) { mutableStateOf<String?>(null) }
    var busy by remember(schema.key) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it; error = null },
                modifier = Modifier.width(160.dp),
                singleLine = true,
                isError = error != null,
                label = { Text("秒") },
                textStyle = MaterialTheme.typography.bodySmall,
            )
            Text("当前：${fmt(storedMs)} 秒", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            TextButton(
                enabled = !busy && draft != fmt(storedMs),
                onClick = {
                    val seconds = draft.trim().toDoubleOrNull()
                    if (seconds == null) {
                        error = "请输入数字（秒）"
                        return@TextButton
                    }
                    busy = true
                    scope.launch {
                        onApplyMs((seconds * 1000).toLong().coerceAtLeast(0)).fold(
                            onSuccess = { error = null },
                            onFailure = { error = it.message?.take(160) ?: "保存失败" },
                        )
                        busy = false
                    }
                },
            ) { Text(if (busy) "保存中…" else "应用") }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OrderedListControl(
    settings: SettingsRepository,
    schema: SettingSchema,
    stateVersion: Map<String, kotlinx.serialization.json.JsonElement>,
) {
    val scope = rememberCoroutineScope()
    val storedList = (stateVersion[schema.key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        ?: (schema.defaultValue as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
    var items by remember(schema.key, storedList) { mutableStateOf(storedList) }
    var error by remember(schema.key) { mutableStateOf<String?>(null) }
    val labelOf: (String) -> String = { value -> schema.options.firstOrNull { it.value == value }?.label ?: value }

    fun apply(newItems: List<String>) {
        items = newItems
        scope.launch {
            settings.set(schema.key, JsonArray(newItems.map { JsonPrimitive(it) })).fold(
                onSuccess = { error = null },
                onFailure = { error = it.message?.take(160) ?: "保存失败" },
            )
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items.forEachIndexed { index, value ->
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(start = 10.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("${index + 1}. ${labelOf(value)}", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    TextButton(
                        enabled = index > 0,
                        onClick = { apply(items.toMutableList().also { val t = it[index - 1]; it[index - 1] = it[index]; it[index] = t }) },
                        contentPadding = PaddingValues(horizontal = 6.dp),
                    ) { Text("↑") }
                    TextButton(
                        enabled = index < items.lastIndex,
                        onClick = { apply(items.toMutableList().also { val t = it[index + 1]; it[index + 1] = it[index]; it[index] = t }) },
                        contentPadding = PaddingValues(horizontal = 6.dp),
                    ) { Text("↓") }
                    TextButton(
                        onClick = { apply(items.filterIndexed { i, _ -> i != index }) },
                        contentPadding = PaddingValues(horizontal = 6.dp),
                    ) { Text("移除", color = MaterialTheme.colorScheme.error) }
                }
            }
        }
        val remaining = schema.options.map { it.value }.filter { it !in items }
        if (remaining.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                remaining.forEach { value ->
                    FilterChip(
                        selected = false,
                        onClick = { apply(items + value) },
                        label = { Text("+ ${labelOf(value)}") },
                    )
                }
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}
