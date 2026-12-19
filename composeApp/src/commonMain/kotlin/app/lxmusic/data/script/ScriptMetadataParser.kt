package app.lxmusic.data.script

import app.lxmusic.domain.LxScriptMetadata

/**
 * 解析自定义源脚本头部的 JSDoc 注解：@name/@description/@version/@author/@homepage。
 * 只解析脚本开头注释块，避免误抓脚本正文里的同名文本。
 */
object ScriptMetadataParser {
    // 兼容 /** ... */ 与 /*! ... */ 两种社区脚本常见头部格式
    private val headerRegex = Regex("^\\s*/\\*[!*](.*?)\\*/", RegexOption.DOT_MATCHES_ALL)
    private val tagRegex = Regex("@(name|description|version|author|homepage)[ \\t]+([^\\r\\n*]+)")

    fun parse(scriptText: String, fileName: String? = null): LxScriptMetadata {
        val header = headerRegex.find(scriptText)?.groupValues?.getOrNull(1).orEmpty()
        val tags = mutableMapOf<String, String>()
        tagRegex.findAll(header).forEach { match ->
            val key = match.groupValues[1]
            val value = match.groupValues[2].trim().trimEnd('*').trim()
            if (key !in tags && value.isNotEmpty()) tags[key] = value
        }
        val fallbackName = fileName?.substringBeforeLast('.')?.ifBlank { null } ?: "未命名音源"
        return LxScriptMetadata(
            name = tags["name"] ?: fallbackName,
            description = tags["description"].orEmpty(),
            version = tags["version"].orEmpty(),
            author = tags["author"].orEmpty(),
            homepage = tags["homepage"].orEmpty(),
            fileName = fileName,
        )
    }
}
