package app.lxmusic.data.netease

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

sealed interface QrPollOutcome {
    data object Waiting : QrPollOutcome
    data object Scanned : QrPollOutcome
    data object Expired : QrPollOutcome
    data class Authorized(val musicU: String, val csrf: String) : QrPollOutcome
    data class Failed(val message: String, val code: String? = null) : QrPollOutcome
}

class QrLoginTicket internal constructor(
    private val weapi: WeapiClient,
    private val unikey: String,
    private val jar: NeteaseCookieJar,
) {
    /** 二维码内容含 unikey 会话，仅用于本地绘制二维码，不写日志/不持久化。 */
    val content: String = "https://music.163.com/login?codekey=$unikey"

    suspend fun poll(): QrPollOutcome {
        val csrf = jar.get("__csrf") ?: jar.get("__csrf_token") ?: ""
        // 2026-12 实测：type=3（按旧指引字面）会返回 803 “授权成功”但不下发 MUSIC_U；
        // 与旧项目实测跑通的参数一致为 type=1，且 key 放在 body 中。
        val response = weapi.post(
            path = "/weapi/login/qrcode/client/login",
            payload = buildJsonObject {
                put("key", unikey)
                put("type", 1)
                put("csrf_token", csrf)
            },
            session = null,
            cookieHeaderOverride = jar.header(),
        )
        jar.mergeResponse(response)
        if (response.statusCode !in 200..299) {
            return QrPollOutcome.Failed("扫码登录接口 HTTP ${response.statusCode}", "HTTP_${response.statusCode}")
        }
        val root = response.json as? JsonObject
            ?: return QrPollOutcome.Failed("扫码登录接口返回非 JSON", "INVALID_RESPONSE")
        val code = root.intValue("code")
        val message = root.strValue("message") ?: root.strValue("msg")
        return when (code) {
            801 -> QrPollOutcome.Waiting
            802 -> QrPollOutcome.Scanned
            800 -> QrPollOutcome.Expired
            803 -> {
                val bodyCookie = root.strValue("cookie")
                jar.mergeResponse(response, bodyCookie)
                val musicU = jar.get("MUSIC_U")
                val csrf = jar.get("__csrf") ?: jar.get("__csrf_token") ?: ""
                if (musicU.isNullOrBlank()) {
                    QrPollOutcome.Failed("授权成功但未返回 MUSIC_U", "MISSING_MUSIC_U")
                } else {
                    QrPollOutcome.Authorized(musicU = musicU, csrf = csrf)
                }
            }
            else -> QrPollOutcome.Failed(
                message = message?.takeIf { it.isNotBlank() } ?: "扫码登录失败（code=${code ?: "未知"}）",
                code = code?.toString(),
            )
        }
    }
}

/**
 * 扫码登录状态机前置：POST /weapi/login/qrcode/unikey 生成 unikey；
 * 由调用方按 1.2s 间隔轮询 ticket.poll()（801/802/803/800/8821）。
 * 建码 Cookie（NMTID / __csrf 等）全程累积，Cookie 头固定带 "os=pc; appver=3.1.17"。
 */
class QrLoginClient(
    private val weapi: WeapiClient,
) {
    suspend fun createTicket(): Result<QrLoginTicket> {
        val jar = NeteaseCookieJar()
        return try {
            val response = weapi.post(
                path = "/weapi/login/qrcode/unikey",
                payload = buildJsonObject {
                    put("type", 1)
                    put("csrf_token", "")
                },
                session = null,
                cookieHeaderOverride = jar.header(),
            )
            jar.mergeResponse(response)
            if (response.statusCode !in 200..299) {
                return Result.failure(NetEaseException("生成二维码失败：HTTP ${response.statusCode}", "HTTP_${response.statusCode}"))
            }
            val root = response.json as? JsonObject
                ?: return Result.failure(NetEaseException("生成二维码失败：响应不是 JSON", "INVALID_RESPONSE"))
            val code = root.intValue("code")
            val unikey = root.strValue("unikey")
            if (code != null && code != 200) {
                val message = root.strValue("message") ?: root.strValue("msg") ?: "接口错误"
                return Result.failure(NetEaseException("生成二维码失败（code=$code）：${message.take(120)}", "QR_CREATE_$code"))
            }
            if (unikey.isNullOrBlank()) {
                return Result.failure(NetEaseException("生成二维码失败：响应缺少 unikey", "QR_CREATE_FAILED"))
            }
            Result.success(QrLoginTicket(weapi = weapi, unikey = unikey, jar = jar))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: NetEaseException) {
            Result.failure(e)
        } catch (e: Throwable) {
            Result.failure(NetEaseException("生成二维码失败：${e.message?.take(120) ?: "未知错误"}", "QR_CREATE_FAILED"))
        }
    }
}

private fun JsonObject?.intValue(key: String): Int? {
    val primitive = this?.get(key) as? JsonPrimitive ?: return null
    if (primitive is JsonNull) return null
    return primitive.content.toIntOrNull()
}

private fun JsonObject?.strValue(key: String): String? {
    val primitive = this?.get(key) as? JsonPrimitive ?: return null
    if (primitive is JsonNull) return null
    return primitive.content
}
