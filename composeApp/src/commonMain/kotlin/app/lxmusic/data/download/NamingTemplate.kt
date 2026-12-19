package app.lxmusic.data.download

import app.lxmusic.domain.LxQuality
import app.lxmusic.domain.Song

/**
 * 命名模板与文件系统安全处理（commonMain，两端共用）。
 * 变量：{title} {artists} {album} {quality} {source}
 */
object NamingTemplate {
    val VARIABLES = listOf("title", "artists", "album", "quality", "source")
    private val variableRegex = Regex("\\{([a-zA-Z]+)\\}")
    private val illegalChars = Regex("[<>:\"/\\\\|?*\\u0000-\\u001F\\u007F]")
    private val reservedNames = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    )

    /** 校验模板：非空、<= 150 字符、不能含路径分隔符（避免目录穿越）、必须包含 {title} 或 {artists}。 */
    fun validateTemplate(template: String): String? {
        val t = template.trim()
        if (t.isEmpty()) return "命名模板不能为空"
        if (t.length > 150) return "命名模板不能超过 150 个字符"
        if (t.contains('/') || t.contains('\\')) return "命名模板不能包含路径分隔符"
        if (!t.contains("{title}") && !t.contains("{artists}")) return "命名模板至少包含 {title} 或 {artists}"
        val unknown = variableRegex.findAll(t).map { it.groupValues[1] }.filter { it !in VARIABLES }.toSet()
        if (unknown.isNotEmpty()) return "未知的模板变量：${unknown.joinToString("、") { "{$it}" }}"
        return null
    }

    fun render(
        template: String,
        song: Song,
        quality: LxQuality?,
        sourceKey: String?,
        fallbackTitle: String = "unknown",
    ): String {
        val raw = variableRegex.replace(template.ifBlank { "{artists} - {title}" }) { match ->
            when (match.groupValues[1]) {
                "title" -> song.title
                "artists" -> song.artists.joinToString(", ")
                "album" -> song.album
                "quality" -> quality?.lxKey.orEmpty()
                "source" -> sourceKey.orEmpty()
                else -> ""
            }
        }
        return sanitizeBaseName(raw, fallbackTitle)
    }

    fun sanitizeBaseName(raw: String, fallback: String = "unknown"): String {
        var name = illegalChars.replace(raw, "_")
        name = name.replace(Regex("\\s+"), " ").trim().trimEnd('.', ' ')
        // Windows 保留名（不区分大小写，且带扩展名时同样保留）
        val stem = name.substringBefore('.').uppercase()
        if (stem in reservedNames) name = "_$name"
        if (name.isEmpty() || name == "." || name == "..") name = fallback.ifBlank { "unknown" }
        if (name.length > 150) name = name.take(150).trimEnd('.', ' ')
        // 二次清理截断后可能出现的尾部点/空格
        name = name.trimEnd('.', ' ')
        return name.ifEmpty { fallback.ifBlank { "unknown" } }
    }

    /** 重名自动追加 " (1)"、" (2)"；exists 接收不含扩展名的标题名与扩展名。 */
    fun uniqueName(
        base: String,
        extension: String,
        exists: (fileName: String) -> Boolean,
    ): String {
        val ext = extension.trimStart('.')
        val first = if (ext.isEmpty()) base else "$base.$ext"
        if (!exists(first)) return first
        var i = 1
        while (i < 10_000) {
            val candidate = if (ext.isEmpty()) "$base ($i)" else "$base ($i).$ext"
            if (!exists(candidate)) return candidate
            i++
        }
        return if (ext.isEmpty()) "$base (${kotlin.random.Random.nextInt(100000, 999999)})" else "$base (${kotlin.random.Random.nextInt(100000, 999999)}).$ext"
    }
}
