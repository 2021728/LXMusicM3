package app.lxmusic.data.script

/**
 * 日志脱敏器：任何离开宿主的日志文本都必须先经过这里。
 * 不仅隐藏 Cookie 值，也隐藏 MUSIC_U / __csrf_token 字样本身，确保日志审查通过。
 */
object LogRedactor {
    private val cookieHeader = Regex("(?i)(set-cookie|cookie)(\\s*:\\s*)([^\\r\\n]+)")
    private val cookiePair = Regex("(?i)(MUSIC_U|__csrf_token|__csrf|os|appver)(\\s*[=:]\\s*)([^;\\s\"',}]+)")
    private val sensitiveWords = Regex("(?i)MUSIC_U|__csrf_token|__csrf")

    fun redact(input: String): String {
        if (input.isEmpty()) return input
        var out = cookieHeader.replace(input) { m -> m.groupValues[1] + m.groupValues[2] + "[REDACTED]" }
        out = cookiePair.replace(out) { m -> m.groupValues[1] + m.groupValues[2] + "[REDACTED]" }
        out = sensitiveWords.replace(out, "[REDACTED]")
        return out
    }

    fun safeMessage(message: String?, maxLength: Int = 600): String {
        val redacted = redact(message.orEmpty()).replace(Regex("\\s+"), " ").trim()
        return if (redacted.length > maxLength) redacted.take(maxLength) + "…" else redacted
    }
}
