package app.lxmusic.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.lxmusic.data.download.DownloadController
import app.lxmusic.data.download.DownloadTaskState
import app.lxmusic.domain.DownloadStatus

@Composable
fun DownloadsScreen(
    controller: DownloadController,
    modifier: Modifier = Modifier,
) {
    val state by controller.state.collectAsState()
    var detailTask by remember { mutableStateOf<DownloadTaskState?>(null) }
    var reportTask by remember { mutableStateOf<DownloadTaskState?>(null) }

    Column(modifier = modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("下载", style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(4.dp))
                Text(
                    "音频地址只由音源脚本返回，下载请求不带网易云 Cookie。元数据提示与音频下载失败分开显示；标签核验失败会保留原始下载文件；下载完成/失败后立即清理临时目录，网络中断保留断点可续传。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = { controller.clearFinished() }) { Text("清空已结束") }
        }
        Spacer(Modifier.height(8.dp))

        val tasks = state.tasks
        if (tasks.isEmpty()) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = MaterialTheme.shapes.large,
            ) {
                Column(modifier = Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("还没有下载任务", style = MaterialTheme.typography.titleLarge)
                    Text(
                        "先到「音源」导入洛雪脚本，再到「网易云」打开歌单或搜索歌曲，点击歌曲行的「下载」并选择可用档位。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            val running = tasks.count { !it.status.isTerminal }
            Text(
                "共 ${tasks.size} 个任务 · 进行中 $running · 完成 ${tasks.count { it.status == DownloadStatus.SUCCESS || it.status == DownloadStatus.FALLBACK_USED }}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 28.dp),
            ) {
                items(items = tasks, key = { it.id }) { task ->
                    TaskCard(
                        task = task,
                        onRetry = { controller.retryTask(task.id) },
                        onRetryTag = { controller.retryTagging(task.id, basicOnly = false) },
                        onBasicTag = { controller.retryTagging(task.id, basicOnly = true) },
                        onShowDetail = { detailTask = task },
                        onShowReport = { reportTask = task },
                    )
                }
            }
        }
    }

    detailTask?.let { task ->
        val fresh = state.tasks.firstOrNull { it.id == task.id } ?: task
        AttemptsDialog(task = fresh, onDismiss = { detailTask = null })
    }
    reportTask?.let { task ->
        val fresh = state.tasks.firstOrNull { it.id == task.id } ?: task
        AlertDialog(
            onDismissRequest = { reportTask = null },
            title = { Text("标签核验报告") },
            text = {
                Column(modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    SelectionContainer {
                        Text(fresh.verifyReport ?: "暂无核验报告", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { reportTask = null }) { Text("关闭") } },
        )
    }
}

@Composable
private fun TaskCard(
    task: DownloadTaskState,
    onRetry: () -> Unit,
    onRetryTag: () -> Unit,
    onBasicTag: () -> Unit,
    onShowDetail: () -> Unit,
    onShowReport: () -> Unit,
) {
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        task.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        task.artists.joinToString(" / ").ifBlank { "未知艺术家" } + if (task.album.isNotBlank()) " · ${task.album}" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                DownloadStatusBadge(task.status)
            }

            if (!task.status.isTerminal) {
                val total = task.totalBytes ?: 0L
                if (total > 0) {
                    LinearProgressIndicator(
                        progress = { (task.progressBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                val progressText = buildString {
                    append(task.stage.ifBlank { "处理中" })
                    task.quality?.let { append(" · $it") }
                    task.sourceKey?.let { append(" · 源 $it") }
                    if (total > 0) append(" · ${formatBytes(task.progressBytes)} / ${formatBytes(total)}")
                    else if (task.progressBytes > 0) append(" · ${formatBytes(task.progressBytes)}")
                }
                Text(progressText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            // 成功/回退成功信息
            if (task.status == DownloadStatus.SUCCESS || task.status == DownloadStatus.FALLBACK_USED) {
                val info = buildString {
                    append("档位 ${task.quality ?: "-"}")
                    task.sourceKey?.let { append(" · 音源 $it") }
                    if (task.status == DownloadStatus.FALLBACK_USED) append(" · 已使用回退")
                }
                Text(info, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                task.filePath?.let { path ->
                    SelectionContainer {
                        Text("文件：$path", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            // 元数据提示：与音频下载失败分开呈现
            task.metadataWarning?.let { meta ->
                Surface(
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "元数据提示（不影响音频下载结论）：$meta",
                        modifier = Modifier.padding(10.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            // 音频/标签警告与失败
            task.warning?.let { warning ->
                val isFailure = task.status == DownloadStatus.TAG_VERIFY_FAILED ||
                    task.status == DownloadStatus.AUDIO_FAILED ||
                    task.status == DownloadStatus.ALL_EXHAUSTED ||
                    task.status == DownloadStatus.CANCELLED ||
                    task.status == DownloadStatus.METADATA_FAILED
                val label = when (task.status) {
                    DownloadStatus.TAG_VERIFY_FAILED -> "标签核验失败"
                    DownloadStatus.AUDIO_FAILED -> "音频下载失败"
                    DownloadStatus.ALL_EXHAUSTED -> "音频下载失败（全部档位耗尽）"
                    DownloadStatus.METADATA_FAILED -> "元数据获取失败"
                    else -> if (isFailure) "失败" else "警告"
                }
                Surface(
                    color = if (isFailure) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = if (isFailure) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "$label：$warning",
                        modifier = Modifier.padding(10.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            task.resumeState?.let { _ ->
                if (task.status != DownloadStatus.SUCCESS && task.status != DownloadStatus.FALLBACK_USED &&
                    task.status != DownloadStatus.TAG_VERIFY_FAILED
                ) {
                    Text(
                        "已保留断点数据（.part），点击「继续下载」将通过 HTTP Range 从已下载位置续传。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
            }

            task.retainedTempPath?.let { temp ->
                if (task.status == DownloadStatus.TAG_VERIFY_FAILED) {
                    SelectionContainer {
                        Text(
                            "原始下载文件已原样保留：$temp（未写入输出目录，也不会被核验失败覆盖）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (task.attempts.isNotEmpty()) {
                    TextButton(onClick = onShowDetail) { Text("逐档明细（${task.attempts.size}）") }
                }
                if (task.verifyReport != null) {
                    TextButton(onClick = onShowReport) { Text("核验报告") }
                }
                Spacer(Modifier.weight(1f))
                if (task.status == DownloadStatus.TAG_VERIFY_FAILED && !task.historyOnly && task.retainedTempPath != null) {
                    FilledTonalButton(onClick = onBasicTag) { Text("降级基础标签") }
                    Button(onClick = onRetryTag) { Text("重试标签") }
                } else if (task.status.isTerminal && task.status != DownloadStatus.SUCCESS && task.status != DownloadStatus.FALLBACK_USED && !task.historyOnly) {
                    FilledTonalButton(onClick = onRetry) {
                        Text(if (task.resumeState != null) "继续下载（断点续传）" else "重新下载")
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadStatusBadge(status: DownloadStatus) {
    val colors = MaterialTheme.colorScheme
    val (label, bg, fg) = when (status) {
        DownloadStatus.QUEUED -> Triple("排队中", colors.surfaceVariant, colors.onSurfaceVariant)
        DownloadStatus.RESOLVING, DownloadStatus.DOWNLOADING, DownloadStatus.VALIDATING,
        DownloadStatus.TAGGING, DownloadStatus.VERIFYING -> Triple(stageLabel(status), colors.secondaryContainer, colors.onSecondaryContainer)
        DownloadStatus.SUCCESS -> Triple("已完成", colors.primaryContainer, colors.onPrimaryContainer)
        DownloadStatus.FALLBACK_USED -> Triple("回退成功", colors.primaryContainer, colors.onPrimaryContainer)
        DownloadStatus.TAG_VERIFY_FAILED -> Triple("核验失败", colors.errorContainer, colors.onErrorContainer)
        DownloadStatus.METADATA_FAILED, DownloadStatus.AUDIO_FAILED, DownloadStatus.ALL_EXHAUSTED,
        DownloadStatus.CANCELLED -> Triple(failLabel(status), colors.errorContainer, colors.onErrorContainer)
        DownloadStatus.RATE_LIMITED -> Triple("被限流", colors.errorContainer, colors.onErrorContainer)
    }
    Surface(color = bg, contentColor = fg, shape = MaterialTheme.shapes.small) {
        Text(label, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
    }
}

private fun stageLabel(status: DownloadStatus): String = when (status) {
    DownloadStatus.RESOLVING -> "取址中"
    DownloadStatus.DOWNLOADING -> "下载中"
    DownloadStatus.VALIDATING -> "校验中"
    DownloadStatus.TAGGING -> "写标签"
    DownloadStatus.VERIFYING -> "核验中"
    else -> "处理中"
}

private fun failLabel(status: DownloadStatus): String = when (status) {
    DownloadStatus.METADATA_FAILED -> "元数据失败"
    DownloadStatus.AUDIO_FAILED -> "音频失败"
    DownloadStatus.ALL_EXHAUSTED -> "档位耗尽"
    DownloadStatus.CANCELLED -> "已取消"
    else -> "失败"
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "${(bytes / (1024 * 1024.0)).round(1)} MB"
    bytes >= 1024 -> "${(bytes / 1024.0).round(1)} KB"
    else -> "$bytes B"
}

private fun Double.round(digits: Int): String {
    var factor = 1.0
    repeat(digits) { factor *= 10 }
    val v = kotlin.math.round(this * factor) / factor
    return v.toString()
}

@Composable
private fun AttemptsDialog(task: DownloadTaskState, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("逐档尝试明细 · ${task.title}") },
        text = {
            Column(modifier = Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                if (task.metadataWarning != null) {
                    Text("元数据提示：${task.metadataWarning}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                    Spacer(Modifier.height(6.dp))
                }
                task.attempts.forEachIndexed { i, a ->
                    val head = buildString {
                        append(if (a.ok) "✓ " else "✗ ")
                        append("${i + 1}. [${a.stage}] ")
                        a.quality?.let { append("$it ") }
                        append("源 ${a.sourceKey}")
                        a.scriptId?.let { append(" / 脚本 ${it.take(8)}") }
                    }
                    Text(head, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = if (a.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                    Text(
                        buildString {
                            append(a.reason)
                            a.httpStatus?.let { append(" · HTTP $it") }
                            a.contentType?.let { append(" · $it") }
                            a.host?.let { append(" · host $it") }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(6.dp))
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
