package app.lxmusic.data.script

import app.lxmusic.domain.LxInitedPayload
import app.lxmusic.domain.LxQuality
import app.lxmusic.domain.LxScriptMetadata
import app.lxmusic.domain.LxSourceDeclaration
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLEncoder
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * 单脚本 QuickJS 运行时：加载脚本、接收 inited、按 sourceKey 限流后经 __lxRequest 代发 HTTP，
 * 并通过 Promise 结果回调把 musicUrl 返回给宿主。
 */
class QuickJsScriptRuntime(
    private val scriptId: String,
    private val rateLimits: RateLimitService,
    private val httpEngine: HostHttpEngine,
    private val logSink: (String) -> Unit = {},
    private val initedTimeoutMs: Long = 20_000,
) : ScriptRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val jsMutex = Mutex()
    private val resolveMutex = Mutex()
    private val requestJobs = ConcurrentHashMap<String, Job>()
    private val timerJobs = ConcurrentHashMap<Long, Job>()
    private val pendingInvocations = ConcurrentHashMap<String, CompletableDeferred<Result<String>>>()
    private val requestSeq = AtomicLong(0)
    private val invokeSeq = AtomicLong(0)

    private val initedDeferred = CompletableDeferred<LxInitedPayload>()

    @Volatile
    private var closed = false

    @Volatile
    private var activeSourceKey: String? = null

    @Volatile
    private var qjs: QuickJs? = null

    private var metadata: LxScriptMetadata = LxScriptMetadata(name = scriptId)
    private var scriptText: String = ""

    override suspend fun start(scriptText: String, metadata: LxScriptMetadata): Result<LxInitedPayload> {
        if (closed) return Result.failure(LxScriptException("SCRIPT_CLOSED", "SCRIPT_CLOSED"))
        this.scriptText = scriptText
        this.metadata = metadata
        return try {
            val engine = QuickJs.create(Dispatchers.Default)
            qjs = engine
            runCatching {
                engine.memoryLimit = 128L * 1024 * 1024
                engine.maxStackSize = 1L * 1024 * 1024
                engine.evaluationTimeoutMillis = 15_000
            }
            registerBindings(engine)
            eval(LxBootstrapJs.SOURCE)
            eval(scriptText)
            val payload = withTimeoutOrNull(initedTimeoutMs) { initedDeferred.await() }
                ?: throw LxScriptException("INITED_TIMEOUT: 脚本未在 ${initedTimeoutMs}ms 内发送 inited", "INITED_TIMEOUT")
            Result.success(payload)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(toLxException(e))
        }
    }

    override suspend fun resolveMusicUrl(
        sourceKey: String,
        quality: LxQuality,
        musicInfo: JsonElement,
        timeoutMs: Long,
    ): Result<String> = resolveMutex.withLock {
        if (closed) return@withLock Result.failure(LxScriptException("SCRIPT_CLOSED", "SCRIPT_CLOSED"))
        val engine = qjs ?: return@withLock Result.failure(LxScriptException("SCRIPT_NOT_READY", "SCRIPT_NOT_READY"))
        val callId = "call-${invokeSeq.incrementAndGet()}"
        val deferred = CompletableDeferred<Result<String>>()
        pendingInvocations[callId] = deferred
        activeSourceKey = sourceKey
        val payload = buildJsonObject {
            put("source", sourceKey)
            put("action", "musicUrl")
            putJsonObject("info") {
                put("type", quality.lxKey)
                put("musicInfo", musicInfo)
            }
        }.toString()
        try {
            val code = "globalThis.__lxInvokeMusicUrl(${jsString(callId)}, ${jsString(payload)})"
            eval(code)
        } catch (e: CancellationException) {
            pendingInvocations.remove(callId)
            activeSourceKey = null
            throw e
        } catch (e: Throwable) {
            pendingInvocations.remove(callId)
            activeSourceKey = null
            return@withLock Result.failure(toLxException(e))
        }

        val result = withTimeoutOrNull(timeoutMs.coerceAtLeast(1000)) { deferred.await() }
        pendingInvocations.remove(callId)
        activeSourceKey = null
        result ?: Result.failure(LxScriptException("RESOLVE_TIMEOUT: ${timeoutMs}ms 内脚本未返回 musicUrl", "RESOLVE_TIMEOUT"))
    }

    override suspend fun close() {
        if (closed) return
        closed = true
        scope.cancel()
        requestJobs.clear()
        timerJobs.clear()
        pendingInvocations.values.forEach { it.cancel() }
        pendingInvocations.clear()
        initedDeferred.cancel()
        val engine = qjs
        qjs = null
        if (engine != null) {
            runCatching { engine.close() }
        }
        logSink(LogRedactor.redact("[script:$scriptId] closed"))
    }

    // ---------------------------------------------------------------------
    // QuickJS bindings
    // ---------------------------------------------------------------------

    private fun registerBindings(engine: QuickJs) {
        engine.function("__lxHostContext") { _ -> buildContextJson() }

        engine.function("__lxHostSend") { args ->
            val json = args.getOrNull(0)?.toString().orEmpty()
            handleScriptSend(json)
        }

        engine.function("__lxHostLog") { args ->
            val level = args.getOrNull(0)?.toString().orEmpty()
            val msg = args.getOrNull(1)?.toString().orEmpty()
            logSink(LogRedactor.redact("[script:${metadata.name}][$level] $msg"))
        }

        engine.function("__lxHostRequestStart") { args ->
            val wireJson = args.getOrNull(0)?.toString().orEmpty()
            val requestId = "req-${requestSeq.incrementAndGet()}"
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    executeScriptRequest(requestId, wireJson)
                } finally {
                    requestJobs.remove(requestId)
                }
            }
            requestJobs[requestId] = job
            job.start()
            requestId
        }

        engine.function("__lxHostRequestCancel") { args ->
            val id = args.getOrNull(0)?.toString().orEmpty()
            requestJobs.remove(id)?.cancel()
        }

        engine.function("__lxHostScheduleTimer") { args ->
            val id = toLongArg(args.getOrNull(0))
            val delayMs = toLongArg(args.getOrNull(1)).coerceAtLeast(1)
            timerJobs.remove(id)?.cancel()
            val job = scope.launch {
                delay(delayMs)
                if (!closed) {
                    runCatching { eval("globalThis.__lxBridgeFireTimer($id)") }
                }
                timerJobs.remove(id)
            }
            timerJobs[id] = job
        }

        engine.function("__lxHostCancelTimer") { args ->
            val id = toLongArg(args.getOrNull(0))
            timerJobs.remove(id)?.cancel()
        }

        engine.function("__lxHostInvokeResult") { args ->
            val callId = args.getOrNull(0)?.toString().orEmpty()
            val ok = (args.getOrNull(1) as? Boolean) ?: (args.getOrNull(1)?.toString() == "true")
            val payload = args.getOrNull(2)?.toString().orEmpty()
            handleInvokeResult(callId, ok, payload)
        }

        engine.function("__lxHostMd5") { args -> HostCrypto.md5(args.getOrNull(0)?.toString().orEmpty()) }
        engine.function("__lxHostRandomBytes") { args -> HostCrypto.randomBase64(toLongArg(args.getOrNull(0)).toInt()) }
        engine.function("__lxHostAesEncrypt") { args ->
            HostCrypto.aesEncrypt(
                dataB64 = args.getOrNull(0)?.toString().orEmpty(),
                mode = args.getOrNull(1)?.toString().orEmpty(),
                keyB64 = args.getOrNull(2)?.toString().orEmpty(),
                ivB64 = args.getOrNull(3)?.toString().orEmpty(),
            )
        }
        engine.function("__lxHostRsaEncrypt") { args ->
            HostCrypto.rsaEncrypt(
                dataB64 = args.getOrNull(0)?.toString().orEmpty(),
                pemKey = args.getOrNull(1)?.toString().orEmpty(),
            )
        }
        engine.function("__lxHostInflate") { args -> HostCrypto.inflateB64(args.getOrNull(0)?.toString().orEmpty()) }
        engine.function("__lxHostDeflate") { args -> HostCrypto.deflateB64(args.getOrNull(0)?.toString().orEmpty()) }
    }

    private fun buildContextJson(): String = buildJsonObject {
        put("name", metadata.name)
        put("description", metadata.description)
        put("version", metadata.version)
        put("author", metadata.author)
        put("homepage", metadata.homepage)
        put("rawScript", scriptText)
    }.toString()

    // ---------------------------------------------------------------------
    // JS -> host events
    // ---------------------------------------------------------------------

    private fun handleScriptSend(payloadJson: String) {
        val root = try {
            Json.parseToJsonElement(payloadJson) as? JsonObject
        } catch (e: Throwable) {
            throw IllegalStateException("BAD_SCRIPT_EVENT: ${e.message}")
        } ?: throw IllegalStateException("BAD_SCRIPT_EVENT")
        val event = root["event"].asStringOrNull() ?: throw IllegalStateException("MISSING_EVENT_NAME")
        val data = root["data"]
        when (event) {
            "inited" -> {
                if (initedDeferred.isCompleted) {
                    throw IllegalStateException("Script is inited")
                }
                try {
                    val payload = parseInited(data)
                    if (!initedDeferred.complete(payload)) throw IllegalStateException("Script is inited")
                } catch (e: Throwable) {
                    if (!initedDeferred.isCompleted) initedDeferred.completeExceptionally(e)
                    throw e
                }
            }
            "updateAlert" -> {
                val log = (data as? JsonObject)?.get("log").asStringOrNull().orEmpty()
                logSink(LogRedactor.redact("[script:${metadata.name}][updateAlert] $log"))
            }
            "response" -> {
                // 兼容旧契约：脚本通过 send('response') 返回 URL 时，回填当前等待中的 musicUrl 调用。
                val url = extractHttpUrl(data)
                if (url != null) {
                    val entry = pendingInvocations.entries.firstOrNull()
                    if (entry != null) {
                        entry.value.complete(Result.success(url))
                    }
                }
            }
            else -> logSink(LogRedactor.redact("[script:${metadata.name}] unsupported event: $event"))
        }
    }

    private fun parseInited(data: JsonElement?): LxInitedPayload {
        val obj = data as? JsonObject ?: throw LxScriptException("inited 事件缺少数据对象", "INVALID_INITED")
        val sourcesObj = obj["sources"] as? JsonObject
            ?: throw LxScriptException("inited.sources 缺失或不是对象", "INVALID_INITED")
        val sources = LinkedHashMap<String, LxSourceDeclaration>()
        for ((key, value) in sourcesObj) {
            val so = value as? JsonObject ?: continue
            val type = so["type"].asStringOrNull() ?: "music"
            if (type != "music") continue
            val name = so["name"].asStringOrNull()?.takeIf { it.isNotBlank() } ?: key
            val actions = so["actions"].asStringList().ifEmpty { listOf("musicUrl") }
            val qualitys = so["qualitys"].asStringList()
            sources[key] = LxSourceDeclaration(
                key = key,
                name = name,
                type = type,
                actions = actions,
                qualitys = qualitys,
            )
        }
        if (sources.isEmpty()) {
            throw LxScriptException("inited.sources 为空：脚本未声明任何可用音源", "INVALID_INITED")
        }
        val openDevTools = (obj["openDevTools"] as? JsonPrimitive)?.booleanOrNull ?: false
        return LxInitedPayload(sources = sources, openDevTools = openDevTools)
    }

    private fun handleInvokeResult(callId: String, ok: Boolean, payloadJson: String) {
        val deferred = pendingInvocations.remove(callId) ?: return
        if (deferred.isCompleted) return
        val payload = runCatching { Json.parseToJsonElement(payloadJson) as? JsonObject }.getOrNull()
        if (ok) {
            val url = payload?.get("url").asStringOrNull()
            if (!isValidMusicUrl(url)) {
                deferred.complete(Result.failure(LxScriptException("INVALID_MUSIC_URL: 脚本返回的不是有效 http(s) 链接", "INVALID_MUSIC_URL")))
            } else {
                deferred.complete(Result.success(url!!))
            }
        } else {
            val message = payload?.get("message").asStringOrNull().orEmpty().ifBlank { "脚本取址失败" }
            val code = payload?.get("code").asStringOrNull()
            val normalized = if (code == "RATE_LIMITED" || message.contains("RATE_LIMITED")) {
                LxScriptException("RATE_LIMITED", "RATE_LIMITED")
            } else {
                LxScriptException("${LogRedactor.safeMessage(message)}${if (code != null) " ($code)" else ""}", code)
            }
            deferred.complete(Result.failure(normalized))
        }
    }

    private fun extractHttpUrl(el: JsonElement?): String? {
        if (el == null || el is JsonNull) return null
        return when (el) {
            is JsonPrimitive -> el.contentOrNull?.takeIf { isValidMusicUrl(it) }
            is JsonObject -> {
                el["url"].let { extractHttpUrl(it) }
                    ?: el["data"].let { extractHttpUrl(it) }
                    ?: el["result"].let { extractHttpUrl(it) }
                    ?: el["response"].let { extractHttpUrl(it) }
            }
            is JsonArray -> el.firstNotNullOfOrNull { extractHttpUrl(it) }
        }
    }

    // ---------------------------------------------------------------------
    // __lxRequest bridge
    // ---------------------------------------------------------------------

    private suspend fun executeScriptRequest(requestId: String, wireJson: String) {
        val sourceKey = activeSourceKey ?: "script:$scriptId"
        if (!rateLimits.tryAcquire(sourceKey)) {
            deliverRequest(requestId, ok = false, payloadJson = buildErrorJson("RATE_LIMITED", "RATE_LIMITED"))
            return
        }
        try {
            val hostRequest = buildHostRequest(wireJson)
            if (closed) return
            val response = httpEngine.execute(hostRequest)
            if (closed) return
            deliverRequest(requestId, ok = true, payloadJson = buildResponseJson(response))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (closed) return
            val code = (e as? HostHttpException)?.code ?: "HTTP_ERROR"
            val msg = sanitizeError(e)
            deliverRequest(requestId, ok = false, payloadJson = buildErrorJson(msg, code))
        }
    }

    private suspend fun deliverRequest(requestId: String, ok: Boolean, payloadJson: String) {
        if (closed) return
        try {
            eval("globalThis.__lxBridgeComplete(${jsString(requestId)}, $ok, ${jsString(payloadJson)})")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (!closed) logSink(LogRedactor.redact("[script:${metadata.name}] bridge delivery failed: ${sanitizeError(e)}"))
        }
    }

    private fun buildHostRequest(wireJson: String): HostHttpRequest {
        val root = try {
            Json.parseToJsonElement(wireJson) as? JsonObject
        } catch (e: Throwable) {
            throw HostHttpException("BAD_REQUEST_OPTIONS", "BAD_REQUEST_OPTIONS")
        } ?: throw HostHttpException("BAD_REQUEST_OPTIONS", "BAD_REQUEST_OPTIONS")

        val url = root["url"].asStringOrNull()?.trim().orEmpty()
        if (url.isEmpty()) throw HostHttpException("EMPTY_URL", "INVALID_URL")
        val uri = try {
            URI(url)
        } catch (e: Throwable) {
            throw HostHttpException("INVALID_URL", "INVALID_URL")
        }
        val scheme = uri.scheme?.lowercase()
        if ((scheme != "http" && scheme != "https") || uri.host.isNullOrBlank()) {
            throw HostHttpException("INVALID_URL: 只允许 http/https", "INVALID_URL")
        }

        val method = (root["method"].asStringOrNull() ?: "GET").trim().uppercase()
        if (!Regex("[A-Z]+").matches(method)) throw HostHttpException("INVALID_METHOD", "INVALID_METHOD")

        val headers = LinkedHashMap<String, String>()
        val headerEl = root["headers"] as? JsonObject
        headerEl?.forEach { (k, v) ->
            if (k.isNotBlank() && !isRestrictedHeader(k)) {
                val text = v.asStringOrNull() ?: return@forEach
                headers[k] = text
            }
        }
        // 统一覆盖 UA（D3 / 指引 4.1）
        headers.keys.filter { it.equals("User-Agent", ignoreCase = true) }.forEach { headers.remove(it) }
        headers["User-Agent"] = LxHttpDefaults.USER_AGENT

        val timeoutRaw = root["timeout"].numberOrNull()
        val timeoutMs = timeoutRaw?.takeIf { it > 0 }?.coerceIn(1000, 60_000) ?: 60_000

        var bodyBytes: ByteArray? = null
        var contentType: String? = headerValue(headers, "Content-Type")

        val bodyEl = root["body"] as? JsonObject
        val formEl = root["form"] as? JsonArray
        val formDataEl = root["formData"] as? JsonArray
        when {
            bodyEl != null && bodyEl["kind"].asStringOrNull() != null -> {
                val kind = bodyEl["kind"].asStringOrNull()
                when (kind) {
                    "text" -> bodyBytes = (bodyEl["value"].asStringOrNull() ?: "").toByteArray(Charsets.UTF_8)
                    "bytes" -> bodyBytes = Base64.getDecoder().decode(bodyEl["base64"].asStringOrNull().orEmpty())
                    "json" -> {
                        bodyBytes = (bodyEl["value"].asStringOrNull() ?: "").toByteArray(Charsets.UTF_8)
                        if (contentType.isNullOrBlank()) contentType = "application/json"
                    }
                }
            }
            formEl != null -> {
                val encoded = formEl.joinToString("&") { field ->
                    val fo = field as? JsonObject ?: return@joinToString ""
                    val name = fo["name"].asStringOrNull().orEmpty()
                    val b64 = fo["bytesBase64"].asStringOrNull()
                    val value = if (b64 != null) {
                        Base64.getDecoder().decode(b64).toString(Charsets.UTF_8)
                    } else {
                        fo["value"].asStringOrNull().orEmpty()
                    }
                    URLEncoder.encode(name, Charsets.UTF_8) + "=" + URLEncoder.encode(value, Charsets.UTF_8)
                }
                bodyBytes = encoded.toByteArray(Charsets.UTF_8)
                if (contentType.isNullOrBlank()) contentType = "application/x-www-form-urlencoded"
            }
            formDataEl != null -> {
                val boundary = "----LxMusicBoundary" + UUID.randomUUID().toString().replace("-", "")
                val out = ByteArrayOutputStream()
                formDataEl.forEach { field ->
                    val fo = field as? JsonObject ?: return@forEach
                    val name = escapeQuoted(fo["name"].asStringOrNull().orEmpty())
                    val fileName = fo["fileName"].asStringOrNull()
                    val fieldContentType = fo["contentType"].asStringOrNull()
                    val b64 = fo["bytesBase64"].asStringOrNull()
                    val valueBytes = if (b64 != null) {
                        Base64.getDecoder().decode(b64)
                    } else {
                        (fo["value"].asStringOrNull() ?: "").toByteArray(Charsets.UTF_8)
                    }
                    out.write("--$boundary\r\n".toByteArray(Charsets.UTF_8))
                    val disposition = buildString {
                        append("Content-Disposition: form-data; name=\"").append(name).append('"')
                        if (fileName != null) append("; filename=\"").append(escapeQuoted(fileName)).append('"')
                        append("\r\n")
                    }
                    out.write(disposition.toByteArray(Charsets.UTF_8))
                    if (!fieldContentType.isNullOrBlank()) {
                        out.write("Content-Type: $fieldContentType\r\n".toByteArray(Charsets.UTF_8))
                    }
                    out.write("\r\n".toByteArray(Charsets.UTF_8))
                    out.write(valueBytes)
                    out.write("\r\n".toByteArray(Charsets.UTF_8))
                }
                out.write("--$boundary--\r\n".toByteArray(Charsets.UTF_8))
                bodyBytes = out.toByteArray()
                contentType = "multipart/form-data; boundary=$boundary"
            }
        }

        if (contentType != null) {
            headers.keys.filter { it.equals("Content-Type", ignoreCase = true) }.forEach { headers.remove(it) }
            headers["Content-Type"] = contentType
        }
        // Get/HEAD 不允许携带 body；脚本如果这么传，按 OkHttp 语义丢弃 body。
        if (bodyBytes != null && (method == "GET" || method == "HEAD")) {
            bodyBytes = null
        }
        // Content-Length 由 HTTP 客户端生成，禁止脚本覆盖。
        headers.keys.removeAll { it.equals("Content-Length", ignoreCase = true) || it.equals("Host", ignoreCase = true) }

        return HostHttpRequest(
            url = url,
            method = method,
            headers = headers,
            body = bodyBytes,
            contentType = contentType,
            timeoutMs = timeoutMs,
        )
    }

    private fun buildResponseJson(resp: HostHttpResponse): String = buildJsonObject {
        put("statusCode", resp.statusCode)
        put("statusMessage", resp.statusMessage)
        putJsonObject("headers") {
            resp.headers.forEach { (key, values) ->
                put(key.lowercase(), values.joinToString(", "))
            }
        }
        put("bytes", resp.raw.size)
        put("rawBase64", Base64.getEncoder().encodeToString(resp.raw))
        put("bodyText", resp.raw.toString(Charsets.UTF_8))
    }.toString()

    private fun buildErrorJson(message: String, code: String?): String = buildJsonObject {
        put("message", message)
        put("code", code)
    }.toString()

    // ---------------------------------------------------------------------
    // eval / helpers
    // ---------------------------------------------------------------------

    private suspend fun eval(code: String): Any? = jsMutex.withLock {
        if (closed) throw LxScriptException("SCRIPT_CLOSED", "SCRIPT_CLOSED")
        val engine = qjs ?: throw LxScriptException("SCRIPT_CLOSED", "SCRIPT_CLOSED")
        engine.evaluate<Any?>(code)
    }

    private fun toLxException(error: Throwable): LxScriptException {
        if (error is LxScriptException) return error
        val message = sanitizeError(error)
        val code = error.message?.let { msg ->
            listOf("INITED_TIMEOUT", "INVALID_INITED", "RATE_LIMITED", "RESOLVE_TIMEOUT").firstOrNull { msg.contains(it, ignoreCase = true) }
        }
        return LxScriptException(message.ifBlank { error::class.simpleName ?: "脚本执行失败" }, code)
    }

    private fun sanitizeError(error: Throwable): String {
        val raw = error.message?.takeIf { it.isNotBlank() } ?: error::class.simpleName ?: "error"
        val withoutUrls = raw.replace(Regex("https?://\\S+"), "<url>")
        return LogRedactor.safeMessage(withoutUrls)
    }

    private fun jsString(value: String): String = JsonPrimitive(value).toString()

    private fun toLongArg(value: Any?): Long = when (value) {
        is Number -> value.toLong()
        is String -> value.toLongOrNull() ?: 0L
        is Boolean -> if (value) 1L else 0L
        else -> 0L
    }

    private fun headerValue(headers: Map<String, String>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    private fun isRestrictedHeader(name: String): Boolean {
        val lower = name.lowercase()
        return lower == "host" || lower == "content-length" || lower == "connection" || lower == "upgrade"
    }

    private fun escapeQuoted(value: String): String = value.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun isValidMusicUrl(url: String?): Boolean {
        if (url.isNullOrBlank() || url.length > 4096) return false
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        return runCatching { URI(url).host?.isNotBlank() == true }.getOrDefault(false)
    }

    private fun JsonElement?.asStringOrNull(): String? {
        val p = this as? JsonPrimitive ?: return null
        return if (p.isString) p.content else null
    }

    private fun JsonElement?.numberOrNull(): Long? {
        val p = this as? JsonPrimitive ?: return null
        if (p.isString) return p.content.toLongOrNull()
        return p.content.toDoubleOrNull()?.toLong()
    }

    private fun JsonElement?.asStringList(): List<String> {
        val arr = this as? JsonArray ?: return emptyList()
        return arr.mapNotNull { item ->
            val p = item as? JsonPrimitive ?: return@mapNotNull null
            if (p.isString) p.content else p.contentOrNull
        }
    }

    companion object {
        private val INITED_TIMEOUT: Duration = 20.seconds
    }
}

class QuickJsRuntimeFactory(
    private val rateLimits: RateLimitService,
    private val httpEngine: HostHttpEngine,
    private val logSink: (String) -> Unit = {},
    private val initedTimeoutMs: Long = 20_000,
) : ScriptRuntimeFactory {
    override fun create(scriptId: String): ScriptRuntime =
        QuickJsScriptRuntime(scriptId, rateLimits, httpEngine, logSink, initedTimeoutMs)
}
