package app.lxmusic.platform

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import app.lxmusic.data.download.AndroidSafExporter
import app.lxmusic.data.download.DownloadController
import app.lxmusic.data.netease.AndroidCredentialStore
import app.lxmusic.data.netease.NeteaseController
import app.lxmusic.data.script.ScriptManager
import app.lxmusic.data.settings.AndroidSettingsStore
import app.lxmusic.settings.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.Path.Companion.toPath
import java.io.File

@Composable
actual fun rememberSettingsRepository(): SettingsRepository {
    val appContext = LocalContext.current.applicationContext
    return remember(appContext) {
        SettingsRepository(
            store = AndroidSettingsStore(appContext),
            logSink = { line -> android.util.Log.i("LxMusicM3", line) },
        )
    }
}

@Composable
actual fun rememberScriptManager(): ScriptManager {
    val context = LocalContext.current.applicationContext
    return remember {
        val root = File(context.filesDir, "sources").absolutePath.toPath()
        createLocalScriptManager(
            rootDir = root,
            logSink = { line -> android.util.Log.i("LxMusicM3", line) },
        )
    }
}

@Composable
actual fun rememberNeteaseController(settings: SettingsRepository): NeteaseController {
    val appContext = LocalContext.current.applicationContext
    return remember(settings) {
        createLocalNeteaseController(
            credentialStore = AndroidCredentialStore(appContext),
            settings = settings,
            logSink = { line -> android.util.Log.i("LxMusicM3", line) },
        )
    }
}

@Composable
actual fun rememberDownloadController(
    manager: ScriptManager,
    netease: NeteaseController,
    settings: SettingsRepository,
): DownloadController {
    val appContext = LocalContext.current.applicationContext
    return remember(manager, netease, settings) {
        val dataDir = appContext.filesDir.absolutePath.toPath()
        val externalMusic = appContext.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: File(appContext.filesDir, "music")
        val defaultOutputDir = File(externalMusic, "LXMusicM3").absolutePath.toPath()
        val defaultTempDir = File(appContext.filesDir, "tmp").absolutePath.toPath()
        createLocalDownloadController(
            scriptManager = manager,
            netease = netease,
            settings = settings,
            dataDir = dataDir,
            defaultOutputDir = defaultOutputDir,
            defaultTempDir = defaultTempDir,
            exporter = AndroidSafExporter(appContext, settings),
            logSink = { line -> android.util.Log.i("LxMusicM3", line) },
        )
    }
}

@Composable
actual fun rememberScriptFilePicker(onPicked: (fileName: String, content: String) -> Unit): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentOnPicked by rememberUpdatedState(onPicked)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                val picked = withContext(Dispatchers.IO) {
                    runCatching {
                        val name = queryDisplayName(context, uri) ?: "导入脚本.js"
                        val text = context.contentResolver.openInputStream(uri)
                            ?.bufferedReader(Charsets.UTF_8)
                            ?.use { it.readText() }
                        if (text != null) name to text else null
                    }.getOrNull()
                }
                if (picked != null) currentOnPicked(picked.first, picked.second)
            }
        }
    }
    return remember(launcher) {
        {
            launcher.launch(arrayOf("text/plain", "application/javascript", "*/*"))
        }
    }
}

@Composable
actual fun rememberSafTreePicker(onPicked: (uri: String, label: String) -> Unit): (() -> Unit)? {
    val context = LocalContext.current
    val currentOnPicked by rememberUpdatedState(onPicked)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }
            val label = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrDefault(uri.toString())
            currentOnPicked(uri.toString(), label)
        }
    }
    return remember(launcher) {
        { launcher.launch(null) }
    }
}

private fun queryDisplayName(context: Context, uri: Uri): String? {
    var name: String? = null
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0) name = cursor.getString(index)
        }
    }
    return name ?: uri.lastPathSegment?.substringAfterLast('/')
}
