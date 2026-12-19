package app.lxmusic.data.script

import app.lxmusic.domain.LxInitedPayload
import app.lxmusic.domain.LxQuality
import app.lxmusic.domain.LxScriptMetadata
import kotlinx.serialization.json.JsonElement

class LxScriptException(message: String, val code: String? = null) : Exception(message)

class HostHttpException(message: String, val code: String? = null) : Exception(message)

data class HostHttpRequest(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null,
    val contentType: String? = null,
    val timeoutMs: Long = 60_000,
)

data class HostHttpResponse(
    val statusCode: Int,
    val statusMessage: String,
    val headers: Map<String, List<String>>,
    val raw: ByteArray,
)

interface HostHttpEngine {
    suspend fun execute(request: HostHttpRequest): HostHttpResponse
}

interface ScriptRuntime {
    suspend fun start(scriptText: String, metadata: LxScriptMetadata): Result<LxInitedPayload>

    suspend fun resolveMusicUrl(
        sourceKey: String,
        quality: LxQuality,
        musicInfo: JsonElement,
        timeoutMs: Long = 60_000,
    ): Result<String>

    suspend fun close()
}

interface ScriptRuntimeFactory {
    fun create(scriptId: String): ScriptRuntime
}

interface ScriptStore {
    suspend fun listIds(): List<String>
    suspend fun read(id: String): String?
    suspend fun write(id: String, content: String)
    suspend fun delete(id: String)
}

object LxHttpDefaults {
    /** 两端、全部出站请求统一使用的浏览器 UA（D1/D3，避免 CDN 403）。 */
    const val USER_AGENT =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0.0.0 Safari/537.36"
}
