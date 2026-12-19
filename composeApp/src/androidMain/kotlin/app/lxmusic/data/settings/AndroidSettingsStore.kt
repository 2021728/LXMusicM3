package app.lxmusic.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.lxmusic.settings.SettingsJson
import app.lxmusic.settings.SettingsStore
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonElement
import java.io.IOException

private val Context.lxSettingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "lxmusic_settings")

/** Android 设置存储：DataStore Preferences（单一 JSON 字符串键，schema 仍在 commonMain）。 */
class AndroidSettingsStore(context: Context) : SettingsStore {
    private val appContext = context.applicationContext
    private val key = stringPreferencesKey("settings_json")

    override suspend fun load(): Map<String, JsonElement> {
        val prefs = appContext.lxSettingsDataStore.data
            .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
            .first()
        val text = prefs[key] ?: return emptyMap()
        return SettingsJson.decodeMap(text)
    }

    override suspend fun save(values: Map<String, JsonElement>) {
        val encoded = SettingsJson.encodeMap(values)
        appContext.lxSettingsDataStore.edit { prefs -> prefs[key] = encoded }
    }
}
