package app.lxmusic.data.netease

import app.lxmusic.data.script.HostHttpEngine
import app.lxmusic.data.script.HostHttpRequest
import app.lxmusic.data.script.LxHttpDefaults
import app.lxmusic.data.script.LogRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class WeapiResponse(
    val statusCode: Int,
    val bodyText: String,
    val json: JsonElement?,
    val headers: Map<String, List<String>>,
) {
    fun headerValues(name: String): List<String> =
        headers.entries.filter { it.key.equals(name, ignoreCase = true) }.flatMap { it.value }
}

object NeteaseCookies {
    const val FIXED_PREFIX = "os=pc; appver=3.1.17"
    private val attributeNames = setOf(
        "path", "domain", "expires", "max-age", "secure", "httponly", "samesite", "priority", "version", "partitioned",
    )

    /** 解析 Cookie 头 / Set-Cookie / 响应体 cookie 字符串中的 name=value，忽略属性。 */
    fun parseCookieString(raw: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        raw.split(';').forEach { part ->
            val trimmed = part.trim()
            if (trimmed.isEmpty()) return@forEach
            val eq = trimmed.indexOf('=')
            if (eq <= 0) return@forEach
            val name = trimmed.substring(0, eq).trim()
            var value = trimmed.substring(eq + 1).trim()
            if (name.isEmpty() || name.lowercase() in attributeNames) return@forEach
            if (value.length >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length - 1)
            }
            result[name] = value
        }
        return result
    }

    fun parseSetCookies(headers: Map<String, List<String>>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        headers.entries
            .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
            .flatMap { it.value }
            .forEach { header -> out.putAll(parseCookieString(header)) }
        return out
    }
}

/** 单次扫码会话的 Cookie 累积器（NMTID / __csrf / MUSIC_U 等）；内容绝不进日志。 */
class NeteaseCookieJar {
    private val cookies = LinkedHashMap<String, String>()

    fun get(name: String): String? = cookies[name]

    fun merge(cookies: Map<String, String>) {
        cookies.forEach { (k, v) -> if (k.isNotBlank()) this.cookies[k] = v }
    }

    fun mergeResponse(response: WeapiResponse, bodyCookie: String? = null) {
        merge(NeteaseCookies.parseSetCookies(response.headers))
        if (!bodyCookie.isNullOrBlank()) merge(NeteaseCookies.parseCookieString(bodyCookie))
    }

    fun header(): String = buildString {
        append(NeteaseCookies.FIXED_PREFIX)
        cookies.forEach { (key, value) ->
            if (!key.equals("os", ignoreCase = true) && !key.equals("appver", ignoreCase = true)) {
                append("; ").append(key).append('=').append(value)
            }
        }
    }
}

class WeapiClient(
    private val http: HostHttpEngine,
    private val baseUrl: String = "https://music.163.com",
    private val userAgentProvider: () -> String = { LxHttpDefaults.USER_AGENT },
) {
    suspend fun post(
        path: String,
        payload: JsonObject,
        session: NeteaseSession? = null,
        cookieHeaderOverride: String? = null,
        timeoutMs: Long = 15_000,
    ): WeapiResponse {
        val payloadWithCsrf = buildJsonObject {
            payload.forEach { (key, value) -> put(key, value) }
            if ("csrf_token" !in payload) put("csrf_token", session?.csrf.orEmpty())
        }
        val encrypted = WeapiCrypto.encrypt(payloadWithCsrf.toString())
        val form = "params=${formUrlEncode(encrypted.params)}&encSecKey=${encrypted.encSecKey}"
        val headers = LinkedHashMap<String, String>()
        headers["Referer"] = "https://music.163.com/"
        headers["Origin"] = "https://music.163.com"
        headers["User-Agent"] = userAgentProvider().ifBlank { LxHttpDefaults.USER_AGENT }
        val cookie = cookieHeaderOverride ?: session?.cookieHeader()
        if (!cookie.isNullOrBlank()) headers["Cookie"] = cookie

        val request = HostHttpRequest(
            url = baseUrl.trimEnd('/') + path,
            method = "POST",
            headers = headers,
            body = form.toByteArray(Charsets.UTF_8),
            contentType = "application/x-www-form-urlencoded",
            timeoutMs = timeoutMs.coerceIn(1000, 60_000),
        )
        try {
            val response = http.execute(request)
            val bodyText = response.raw.toString(Charsets.UTF_8)
            val json = runCatching { Json.parseToJsonElement(bodyText) }.getOrNull()
            return WeapiResponse(
                statusCode = response.statusCode,
                bodyText = bodyText,
                json = json,
                headers = response.headers,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val message = LogRedactor.safeMessage(e.message ?: e::class.simpleName ?: "request failed")
                .replace(Regex("https?://\\S+"), "<url>")
            throw NetEaseException("网络请求失败：$message", "NETWORK_ERROR")
        }
    }

    private fun formUrlEncode(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val out = StringBuilder(bytes.size + 16)
        val hex = "0123456789ABCDEF"
        for (byte in bytes) {
            val c = byte.toInt() and 0xFF
            if ((c in 'a'.code..'z'.code) || (c in 'A'.code..'Z'.code) || (c in '0'.code..'9'.code) ||
                c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
            ) {
                out.append(c.toChar())
            } else {
                out.append('%').append(hex[c shr 4]).append(hex[c and 15])
            }
        }
        return out.toString()
    }
}
