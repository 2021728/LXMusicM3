package app.lxmusic.data.settings

import app.lxmusic.settings.SettingsJson
import app.lxmusic.settings.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import java.io.File

/** Windows / 桌面设置存储：本地 settings.json（用户级应用数据目录）。 */
class DesktopSettingsStore(private val file: File) : SettingsStore {
    override suspend fun load(): Map<String, JsonElement> = withContext(Dispatchers.IO) {
        if (!file.isFile) return@withContext emptyMap()
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return@withContext emptyMap()
        SettingsJson.decodeMap(text)
    }

    override suspend fun save(values: Map<String, JsonElement>) = withContext(Dispatchers.IO) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(SettingsJson.encodeMap(values), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(SettingsJson.encodeMap(values), Charsets.UTF_8)
            tmp.delete()
        }
    }
}
