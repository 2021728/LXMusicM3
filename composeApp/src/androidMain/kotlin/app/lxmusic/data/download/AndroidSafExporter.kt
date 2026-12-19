package app.lxmusic.data.download

import android.content.Context
import android.provider.DocumentsContract
import android.net.Uri
import app.lxmusic.settings.SettingKeys
import app.lxmusic.settings.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.Path
import java.io.File

/**
 * Android SAF 输出：若设置中已授权 tree URI，则把最终文件写入用户选择的系统目录
 * （DocumentsContract.createDocument + openOutputStream）；未授权时返回 null 使用应用外部目录。
 */
class AndroidSafExporter(
    context: Context,
    private val settings: SettingsRepository,
) : OutputExporter {
    private val appContext = context.applicationContext

    override suspend fun export(localFile: Path, fileName: String, mimeType: String): Result<String?> =
        withContext(Dispatchers.IO) {
            val tree = settings.string(SettingKeys.STORAGE_SAF_TREE_URI).trim()
            if (tree.isEmpty()) return@withContext Result.success(null)
            runCatching {
                val treeUri = Uri.parse(tree)
                val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
                val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
                val newDocUri = DocumentsContract.createDocument(appContext.contentResolver, parentDocUri, mimeType, fileName)
                    ?: error("无法在 SAF 目录创建文件（权限可能已失效，请重新选择目录）")
                appContext.contentResolver.openOutputStream(newDocUri)?.use { out ->
                    File(localFile.toString()).inputStream().use { input -> input.copyTo(out) }
                } ?: error("无法打开 SAF 输出流")
                newDocUri.toString()
            }
        }
}
