package app.lxmusic.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import app.lxmusic.data.download.DownloadController
import app.lxmusic.data.download.NoopOutputExporter
import app.lxmusic.data.netease.DpapiCredentialStore
import app.lxmusic.data.netease.NeteaseController
import app.lxmusic.data.script.ScriptManager
import app.lxmusic.data.settings.DesktopSettingsStore
import app.lxmusic.settings.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.Path.Companion.toPath
import java.awt.FileDialog
import java.awt.Frame
import java.io.File

private fun desktopDataDir(): File {
    val appData = System.getenv("APPDATA")?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home")
    return File(appData, "LXMusicM3")
}

@Composable
actual fun rememberSettingsRepository(): SettingsRepository {
    return remember {
        SettingsRepository(
            store = DesktopSettingsStore(File(desktopDataDir(), "settings.json")),
            logSink = { println(it) },
        )
    }
}

@Composable
actual fun rememberScriptManager(): ScriptManager {
    return remember {
        val root = File(desktopDataDir(), "sources").absolutePath.toPath()
        createLocalScriptManager(
            rootDir = root,
            logSink = { println(it) },
        )
    }
}

@Composable
actual fun rememberNeteaseController(settings: SettingsRepository): NeteaseController {
    return remember(settings) {
        val store = DpapiCredentialStore(File(desktopDataDir(), "session.cred"))
        createLocalNeteaseController(store, settings, logSink = { println(it) })
    }
}

@Composable
actual fun rememberDownloadController(
    manager: ScriptManager,
    netease: NeteaseController,
    settings: SettingsRepository,
): DownloadController {
    return remember(manager, netease, settings) {
        val dataDir = desktopDataDir().absolutePath.toPath()
        val musicDir = File(System.getProperty("user.home"), "Music${File.separator}LXMusicM3").absolutePath.toPath()
        val tempDir = File(desktopDataDir(), "tmp").absolutePath.toPath()
        createLocalDownloadController(
            scriptManager = manager,
            netease = netease,
            settings = settings,
            dataDir = dataDir,
            defaultOutputDir = musicDir,
            defaultTempDir = tempDir,
            exporter = NoopOutputExporter,
            logSink = { println(it) },
        )
    }
}

@Composable
actual fun rememberScriptFilePicker(onPicked: (fileName: String, content: String) -> Unit): () -> Unit {
    val scope = rememberCoroutineScope()
    val currentOnPicked by rememberUpdatedState(onPicked)
    return remember {
        {
            scope.launch {
                val picked = withContext(Dispatchers.IO) {
                    val dialog = FileDialog(null as Frame?, "选择洛雪音源脚本", FileDialog.LOAD)
                    dialog.file = "*.js"
                    dialog.isMultipleMode = false
                    dialog.isVisible = true
                    val fileName = dialog.file
                    val directory = dialog.directory
                    if (fileName.isNullOrBlank() || directory.isNullOrBlank()) {
                        null
                    } else {
                        runCatching {
                            val file = File(directory, fileName)
                            file.name to file.readText(Charsets.UTF_8)
                        }.getOrNull()
                    }
                }
                if (picked != null) currentOnPicked(picked.first, picked.second)
            }
        }
    }
}

@Composable
actual fun rememberSafTreePicker(onPicked: (uri: String, label: String) -> Unit): (() -> Unit)? = null
