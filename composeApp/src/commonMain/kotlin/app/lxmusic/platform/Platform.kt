package app.lxmusic.platform

import androidx.compose.runtime.Composable
import app.lxmusic.data.download.DownloadController
import app.lxmusic.data.netease.NeteaseController
import app.lxmusic.data.script.ScriptManager
import app.lxmusic.settings.SettingsRepository

/** 平台入口负责创建设置存储、本地目录与日志出口。 */
@Composable
expect fun rememberSettingsRepository(): SettingsRepository

@Composable
expect fun rememberScriptManager(): ScriptManager

/** 平台入口负责创建加密凭据存储并装配网易云控制器（UA/轮询间隔来自设置，实时读取）。 */
@Composable
expect fun rememberNeteaseController(settings: SettingsRepository): NeteaseController

/** 平台入口负责装配下载控制器（路径、SAF 导出、封面/音频 HTTP 与标签后端）。 */
@Composable
expect fun rememberDownloadController(
    manager: ScriptManager,
    netease: NeteaseController,
    settings: SettingsRepository,
): DownloadController

/** 返回一个“选择 .js 文件并读取文本”的启动器。 */
@Composable
expect fun rememberScriptFilePicker(onPicked: (fileName: String, content: String) -> Unit): () -> Unit

/** Android 返回系统目录选择器（SAF），桌面返回 null（无 SAF）。 */
@Composable
expect fun rememberSafTreePicker(onPicked: (uri: String, label: String) -> Unit): (() -> Unit)?
