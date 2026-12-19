package app.lxmusic.settings

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** 平台设置持久化：桌面 JSON 文件，Android DataStore Preferences（存 JSON 字符串）。 */
interface SettingsStore {
    suspend fun load(): Map<String, JsonElement>
    suspend fun save(values: Map<String, JsonElement>)
}

class InMemorySettingsStore(initial: Map<String, JsonElement> = emptyMap()) : SettingsStore {
    private var stored: Map<String, JsonElement> = initial
    override suspend fun load(): Map<String, JsonElement> = stored
    override suspend fun save(values: Map<String, JsonElement>) {
        stored = values.toMap()
    }
}

data class SettingsState(
    val values: Map<String, JsonElement> = emptyMap(),
    val schemas: List<SettingSchema> = emptyList(),
    val loaded: Boolean = false,
)

object SettingsJson {
    private val json = Json { prettyPrint = true }
    private val mapSerializer = MapSerializer(String.serializer(), JsonElement.serializer())

    fun encodeMap(values: Map<String, JsonElement>): String =
        json.encodeToString(mapSerializer, values)

    fun decodeMap(text: String): Map<String, JsonElement> =
        runCatching { Json { ignoreUnknownKeys = true }.decodeFromString(mapSerializer, text) }.getOrDefault(emptyMap())
}

/**
 * 设置仓库：Schema 驱动校验与默认值合并；只持久化用户显式修改过的键（default 变化可自动生效）。
 * 修改即时生效：StateFlow 通知 UI、限流重建、下载引擎读取最新值。
 */
class SettingsRepository(
    private val store: SettingsStore,
    private val baseSchemas: List<SettingSchema> = SettingsSchemaBuilder.baseSchemas(),
    private val logSink: (String) -> Unit = {},
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow(SettingsState(schemas = baseSchemas))
    val state: StateFlow<SettingsState> = _state.asStateFlow()

    private var dynamicSchemas: List<SettingSchema> = emptyList()

    suspend fun initialize() {
        val stored = runCatching { store.load() }.getOrElse {
            logSink("[settings] load failed: ${it.message?.take(120) ?: "unknown"}")
            emptyMap()
        }
        mutex.withLock {
            _state.update { it.copy(values = stored, schemas = baseSchemas + dynamicSchemas, loaded = true) }
        }
    }

    suspend fun setDynamicSchemas(schemas: List<SettingSchema>) = mutex.withLock {
        dynamicSchemas = schemas
        _state.update { it.copy(schemas = baseSchemas + dynamicSchemas) }
    }

    fun schemas(): List<SettingSchema> = _state.value.schemas

    fun schema(key: String): SettingSchema? = _state.value.schemas.firstOrNull { it.key == key }

    fun rawValue(key: String): JsonElement? = _state.value.values[key] ?: schema(key)?.defaultValue

    fun string(key: String, default: String = ""): String {
        val el = rawValue(key) as? JsonPrimitive ?: return default
        return el.contentOrNull ?: default
    }

    fun bool(key: String, default: Boolean = false): Boolean {
        val el = rawValue(key) as? JsonPrimitive ?: return default
        return el.booleanOrNull ?: default
    }

    fun long(key: String, default: Long = 0L): Long {
        val el = rawValue(key) as? JsonPrimitive ?: return default
        return el.contentOrNull?.toLongOrNull() ?: default
    }

    fun int(key: String, default: Int = 0): Int = long(key, default.toLong()).toInt()

    fun stringList(key: String): List<String> {
        val el = rawValue(key) as? JsonArray ?: return emptyList()
        return el.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
    }

    suspend fun set(key: String, value: JsonElement): Result<Unit> = mutex.withLock {
        val schema = (baseSchemas + dynamicSchemas).firstOrNull { it.key == key }
            ?: return@withLock Result.failure(IllegalArgumentException("未知设置项：$key"))
        val error = schema.validator(value)
        if (error != null) return@withLock Result.failure(IllegalArgumentException(error))
        val updated = _state.value.values.toMutableMap()
        if (value == schema.defaultValue) updated.remove(key) else updated[key] = value
        val saved = runCatching { store.save(updated) }
        if (saved.isFailure) {
            return@withLock Result.failure(saved.exceptionOrNull() ?: IllegalStateException("保存设置失败"))
        }
        _state.update { it.copy(values = updated) }
        logSink("[settings] $key updated")
        Result.success(Unit)
    }

    suspend fun setString(key: String, value: String): Result<Unit> = set(key, JsonPrimitive(value))

    suspend fun setBool(key: String, value: Boolean): Result<Unit> = set(key, JsonPrimitive(value))

    suspend fun setLong(key: String, value: Long): Result<Unit> = set(key, JsonPrimitive(value))

    suspend fun resetToDefaults() = mutex.withLock {
        runCatching { store.save(emptyMap()) }
        _state.update { it.copy(values = emptyMap()) }
        logSink("[settings] reset to defaults")
    }
}

data class NeteaseRuntimeConfig(
    val userAgent: String,
    val pollIntervalMs: Long,
    val coverSize: Int?,
)

fun SettingsRepository.neteaseRuntimeConfig(): NeteaseRuntimeConfig {
    val size = int(SettingKeys.NETEASE_COVER_SIZE, 640).takeIf { it > 0 }
    return NeteaseRuntimeConfig(
        userAgent = string(SettingKeys.NETEASE_UA).ifBlank { app.lxmusic.data.script.LxHttpDefaults.USER_AGENT },
        pollIntervalMs = long(SettingKeys.NETEASE_POLL_MS, 1200).coerceIn(800, 5000),
        coverSize = size,
    )
}
