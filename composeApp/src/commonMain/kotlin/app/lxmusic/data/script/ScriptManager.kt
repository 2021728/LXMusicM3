package app.lxmusic.data.script

import app.lxmusic.data.download.MusicUrlResolver
import app.lxmusic.domain.LxInitedPayload
import app.lxmusic.domain.LxQuality
import app.lxmusic.domain.LxScriptMetadata
import app.lxmusic.domain.LxSourceDeclaration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import okio.ByteString.Companion.encodeUtf8

enum class ScriptLoadStatus { LOADING, READY, ERROR }

data class SourceCardState(
    val key: String,
    val name: String,
    val type: String,
    val actions: List<String>,
    val declaredQualities: List<String>,
    val supportedQualities: List<LxQuality>,
    val unknownQualities: List<String>,
)

data class ScriptCardState(
    val id: String,
    val fileName: String,
    val metadata: LxScriptMetadata,
    val status: ScriptLoadStatus,
    val error: String? = null,
    val sources: List<SourceCardState> = emptyList(),
)

data class ScriptsUiState(
    val scripts: List<ScriptCardState> = emptyList(),
)

data class ResolveTestOutcome(
    val ok: Boolean,
    val url: String? = null,
    val error: String? = null,
)

/**
 * 音源脚本生命周期管理：导入、持久化、启动恢复（真实执行每个脚本）、删除、重载与测试取址。
 * 不依赖任何平台 API，所有平台差异通过 ScriptStore / ScriptRuntimeFactory 注入。
 */
class ScriptManager(
    private val store: ScriptStore,
    private val runtimeFactory: ScriptRuntimeFactory,
    val rateLimits: RateLimitService,
    private val logSink: (String) -> Unit = {},
) : MusicUrlResolver {
    private val _state = MutableStateFlow(ScriptsUiState())
    val state: StateFlow<ScriptsUiState> = _state.asStateFlow()

    private val runtimeMutex = Mutex()
    private val runtimes = mutableMapOf<String, ScriptRuntime>()

    suspend fun restore() {
        val ids = store.listIds()
        ids.forEach { id ->
            upsert(
                ScriptCardState(
                    id = id,
                    fileName = "$id.js",
                    metadata = LxScriptMetadata(name = id, fileName = "$id.js"),
                    status = ScriptLoadStatus.LOADING,
                ),
            )
        }
        coroutineScope {
            ids.forEach { id -> launch { loadById(id) } }
        }
    }

    suspend fun importScript(fileName: String, content: String) {
        val normalized = content.removePrefix("\uFEFF")
        if (normalized.isBlank()) {
            logSink(LogRedactor.redact("[script] import rejected: empty content"))
            throw LxScriptException("脚本内容为空")
        }
        val id = normalized.encodeUtf8().sha256().hex().take(16)
        val metadata = ScriptMetadataParser.parse(normalized, fileName.ifBlank { "粘贴脚本.js" })
        store.write(id, normalized)
        upsert(
            ScriptCardState(
                id = id,
                fileName = metadata.fileName ?: "$id.js",
                metadata = metadata,
                status = ScriptLoadStatus.LOADING,
            ),
        )
        loadById(id)
    }

    suspend fun reload(id: String) {
        val current = _state.value.scripts.firstOrNull { it.id == id } ?: return
        upsert(current.copy(status = ScriptLoadStatus.LOADING, error = null, sources = emptyList()))
        loadById(id)
    }

    suspend fun deleteScript(id: String) {
        closeRuntime(id)
        store.delete(id)
        _state.update { s -> s.copy(scripts = s.scripts.filterNot { it.id == id }) }
        logSink(LogRedactor.redact("[script]$id deleted"))
    }

    private suspend fun loadById(id: String) {
        val content = store.read(id)
        if (content.isNullOrBlank()) {
            updateLoadError(id, "脚本文件不存在或内容为空")
            return
        }
        val metadata = ScriptMetadataParser.parse(content, _state.value.scripts.firstOrNull { it.id == id }?.fileName)
        upsert(
            ScriptCardState(
                id = id,
                fileName = metadata.fileName ?: "$id.js",
                metadata = metadata,
                status = ScriptLoadStatus.LOADING,
            ),
        )
        closeRuntime(id)

        val runtime = runtimeFactory.create(id)
        val result = runCatching { runtime.start(content, metadata) }
            .fold(
                onSuccess = { startResult -> startResult },
                onFailure = { Result.failure(it) },
            )

        result.fold(
            onSuccess = { payload ->
                putRuntime(id, runtime)
                val cards = payload.sources.values.map { decl ->
                    SourceCardState(
                        key = decl.key,
                        name = decl.name,
                        type = decl.type,
                        actions = decl.actions,
                        declaredQualities = decl.qualitys,
                        supportedQualities = LxQuality.entries.filter { q -> q.lxKey in decl.qualitys },
                        unknownQualities = decl.qualitys.filter { q -> LxQuality.fromLxKey(q) == null },
                    )
                }
                upsert(
                    ScriptCardState(
                        id = id,
                        fileName = metadata.fileName ?: "$id.js",
                        metadata = metadata,
                        status = ScriptLoadStatus.READY,
                        sources = cards,
                    ),
                )
                logSink(
                    LogRedactor.redact(
                        "[script:${metadata.name}] READY sources=${cards.joinToString(",") { it.key }}",
                    ),
                )
            },
            onFailure = { error ->
                runCatching { runtime.close() }
                updateLoadError(id, LogRedactor.safeMessage(error.message ?: error::class.simpleName ?: "加载失败"))
                logSink(LogRedactor.redact("[script:${metadata.name}] load failed: ${error.message}"))
            },
        )
    }

    private fun updateLoadError(id: String, message: String) {
        _state.update { s ->
            s.copy(
                scripts = s.scripts.map { card ->
                    if (card.id == id) card.copy(status = ScriptLoadStatus.ERROR, error = message) else card
                },
            )
        }
    }

    private fun upsert(card: ScriptCardState) {
        _state.update { s ->
            val index = s.scripts.indexOfFirst { it.id == card.id }
            val list = if (index >= 0) {
                s.scripts.toMutableList().also { it[index] = card }
            } else {
                s.scripts + card
            }
            s.copy(scripts = list)
        }
    }

    private suspend fun putRuntime(id: String, runtime: ScriptRuntime) {
        runtimeMutex.withLock {
            runtimes[id] = runtime
        }
    }

    private suspend fun closeRuntime(id: String) {
        val old = runtimeMutex.withLock { runtimes.remove(id) }
        if (old != null) runCatching { old.close() }
    }

    override suspend fun resolveMusicUrl(
        scriptId: String,
        sourceKey: String,
        quality: LxQuality,
        musicInfo: JsonElement,
        timeoutMs: Long,
    ): Result<String> {
        val runtime = runtimeMutex.withLock { runtimes[scriptId] }
            ?: return Result.failure(LxScriptException("SCRIPT_NOT_LOADED", "SCRIPT_NOT_LOADED"))
        return runtime.resolveMusicUrl(sourceKey, quality, musicInfo, timeoutMs)
    }

    suspend fun testResolve(
        scriptId: String,
        sourceKey: String,
        quality: LxQuality,
        musicInfo: JsonElement,
    ): ResolveTestOutcome {
        return resolveMusicUrl(scriptId, sourceKey, quality, musicInfo, 60_000).fold(
            onSuccess = { ResolveTestOutcome(ok = true, url = it) },
            onFailure = { ResolveTestOutcome(ok = false, error = LogRedactor.safeMessage(it.message ?: "取址失败")) },
        )
    }

    suspend fun close() {
        val list = runtimeMutex.withLock {
            runtimes.values.toList().also { runtimes.clear() }
        }
        list.forEach { runCatching { it.close() } }
    }

    fun log(message: String) {
        logSink(LogRedactor.redact(message))
    }
}
