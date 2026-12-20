package app.lxmusic.settings

import app.lxmusic.data.script.LxHttpDefaults
import app.lxmusic.domain.LxQuality
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

enum class SettingType { TOGGLE, SLIDER, SELECT, TEXT, DURATION, ORDERED_LIST }

enum class SettingCategory(val label: String) {
    SOURCE("音源"),
    DOWNLOAD("下载"),
    NETEASE("网易云"),
    TAG("标签"),
    STORAGE("存储"),
}

data class SelectOption(val value: String, val label: String)

/**
 * Schema 驱动的设置项定义。
 * 新增设置项只需要增加一条 SettingSchema，设置页渲染器与校验自动生效。
 */
data class SettingSchema(
    val key: String,
    val type: SettingType,
    val category: SettingCategory,
    val title: String,
    val description: String = "",
    val defaultValue: JsonElement,
    val validator: ((JsonElement) -> String?) = { null },
    val min: Double? = null,
    val max: Double? = null,
    val step: Double? = null,
    val options: List<SelectOption> = emptyList(),
    val unit: String = "",
    val sensitive: Boolean = false,
)

/** 数值/列表/文本的通用校验工具，供各 schema 组合。 */
object SettingValidators {
    fun intRange(min: Int, max: Int): (JsonElement) -> String? = { el ->
        val v = (el as? JsonPrimitive)?.content?.toLongOrNull()
        when {
            v == null -> "请输入整数"
            v < min || v > max -> "取值范围 $min–$max"
            else -> null
        }
    }

    fun durationRange(minMs: Long, maxMs: Long): (JsonElement) -> String? = { el ->
        val v = (el as? JsonPrimitive)?.content?.toLongOrNull()
        when {
            v == null -> "请输入毫秒数"
            v < minMs || v > maxMs -> "取值范围 ${minMs / 1000}s–${maxMs / 1000}s"
            else -> null
        }
    }

    fun text(maxLength: Int, allowEmpty: Boolean = false, check: (String) -> String? = { null }): (JsonElement) -> String? = { el ->
        val s = (el as? JsonPrimitive)?.takeIf { it.isString }?.content
        when {
            s == null -> "请输入文本"
            !allowEmpty && s.isBlank() -> "不能为空"
            s.length > maxLength -> "不能超过 $maxLength 个字符"
            else -> check(s)
        }
    }

    fun oneOf(values: Collection<String>): (JsonElement) -> String? = { el ->
        val s = (el as? JsonPrimitive)?.content
        if (s == null || s !in values) "可选值：${values.joinToString(" / ")}" else null
    }

    fun stringList(allowed: Collection<String>?, minItems: Int = 0, unique: Boolean = true): (JsonElement) -> String? = { el ->
        val arr = el as? JsonArray
        when {
            arr == null -> "需要字符串列表"
            arr.any { it !is JsonPrimitive || !it.isString } -> "列表项必须是字符串"
            else -> {
                val items = arr.map { (it as JsonPrimitive).content }
                when {
                    items.size < minItems -> "至少选择 $minItems 项"
                    unique && items.size != items.toSet().size -> "列表项不能重复"
                    allowed != null && items.any { it !in allowed } -> "包含不支持的选项：${items.filter { it !in allowed }.joinToString("、")}"
                    else -> null
                }
            }
        }
    }
}

object SettingKeys {
    const val SOURCE_ENABLED_PREFIX = "source.enabled."
    const val SOURCE_MAX_PREFIX = "source.limit.maxCalls."
    const val SOURCE_PERIOD_PREFIX = "source.limit.periodMs."
    const val SOURCE_BURST_PREFIX = "source.limit.burst."
    const val SOURCE_QUALITY_PREFIX = "source.quality."
    const val SOURCE_ORDER = "source.order"

    fun sourceEnabled(key: String) = "$SOURCE_ENABLED_PREFIX$key"
    fun sourceMaxCalls(key: String) = "$SOURCE_MAX_PREFIX$key"
    fun sourcePeriodMs(key: String) = "$SOURCE_PERIOD_PREFIX$key"
    fun sourceBurst(key: String) = "$SOURCE_BURST_PREFIX$key"
    fun sourceQuality(key: String, quality: LxQuality) = "$SOURCE_QUALITY_PREFIX$key.${quality.lxKey}"

    const val PREFERRED_ORDER = "download.preferredOrder"
    const val CONCURRENCY = "download.concurrency"
    const val RETRY_COUNT = "download.retryCount"
    const val NAMING_TEMPLATE = "download.namingTemplate"
    const val MISMATCH_POLICY = "download.mismatchPolicy"
    const val RESOLVE_TIMEOUT_MS = "download.resolveTimeoutMs"

    const val NETEASE_UA = "netease.userAgent"
    const val NETEASE_POLL_MS = "netease.pollIntervalMs"
    const val NETEASE_COVER_SIZE = "netease.coverSize"

    const val TAG_MP3_SEPARATOR = "tag.mp3Separator"
    const val TAG_WRITE_LYRICS = "tag.writeLyrics"
    const val TAG_STRICT_VERIFY = "tag.strictVerify"
    const val TAG_VERIFY_FAILURE_ACTION = "tag.verifyFailureAction"

    const val STORAGE_OUTPUT_DIR = "storage.outputDir"
    const val STORAGE_TEMP_DIR = "storage.tempDir"
    const val STORAGE_KEEP_FAILED_TEMP = "storage.keepFailedTemp"
    const val STORAGE_HISTORY_ENABLED = "storage.historyEnabled"
    const val STORAGE_SAF_TREE_URI = "storage.safTreeUri"

    const val DEFAULT_LIMIT_MAX_CALLS = 120
    const val DEFAULT_LIMIT_PERIOD_MS = 60_000L
    const val DEFAULT_LIMIT_BURST = 30
}

data class SourceDeclInfo(
    val key: String,
    val name: String,
    val supportedQualities: Set<LxQuality>,
)

object SettingsSchemaBuilder {
    private val qualityKeys = LxQuality.entries.reversed().map { it.lxKey }

    fun baseSchemas(): List<SettingSchema> = listOf(
        // ---------------- 下载
        SettingSchema(
            key = SettingKeys.PREFERRED_ORDER,
            type = SettingType.ORDERED_LIST,
            category = SettingCategory.DOWNLOAD,
            title = "音质偏好顺序",
            description = "从高到低依次尝试；与当前启用音源的有效档位求并集后展示可选档位。",
            defaultValue = JsonArray(qualityKeys.map { JsonPrimitive(it) }),
            validator = SettingValidators.stringList(qualityKeys, minItems = 1),
            options = LxQuality.entries.map { SelectOption(it.lxKey, it.lxKey) },
        ),
        SettingSchema(
            key = SettingKeys.CONCURRENCY,
            type = SettingType.SLIDER,
            category = SettingCategory.DOWNLOAD,
            title = "并发下载数",
            description = "新加入的任务按此并发执行（默认 2）。",
            defaultValue = JsonPrimitive(2),
            validator = SettingValidators.intRange(1, 4),
            min = 1.0, max = 4.0, step = 1.0, unit = "个",
        ),
        SettingSchema(
            key = SettingKeys.RETRY_COUNT,
            type = SettingType.SLIDER,
            category = SettingCategory.DOWNLOAD,
            title = "同档网络重试次数",
            description = "同一档位遇到网络/5xx 错误时的重试次数；超时与 4xx 直接换档。",
            defaultValue = JsonPrimitive(1),
            validator = SettingValidators.intRange(0, 3),
            min = 0.0, max = 3.0, step = 1.0, unit = "次",
        ),
        SettingSchema(
            key = SettingKeys.NAMING_TEMPLATE,
            type = SettingType.TEXT,
            category = SettingCategory.DOWNLOAD,
            title = "文件命名模板",
            description = "变量：{title} {artists} {album} {quality} {source}；不允许路径分隔符。",
            defaultValue = JsonPrimitive("{artists} - {title} [{quality}]"),
            validator = SettingValidators.text(150) { template ->
                val t = template.trim()
                if (t.contains('/') || t.contains('\\')) {
                    "不能包含路径分隔符"
                } else {
                    val unknown = Regex("\\{([a-zA-Z]+)\\}").findAll(t).map { it.groupValues[1] }
                        .filter { it !in listOf("title", "artists", "album", "quality", "source") }.toSet()
                    when {
                        !t.contains("{title}") && !t.contains("{artists}") -> "至少包含 {title} 或 {artists}"
                        unknown.isNotEmpty() -> "未知变量：${unknown.joinToString("、") { "{$it}" }}"
                        else -> null
                    }
                }
            },
        ),
        SettingSchema(
            key = SettingKeys.MISMATCH_POLICY,
            type = SettingType.SELECT,
            category = SettingCategory.DOWNLOAD,
            title = "声明与文件格式不一致时",
            description = "脚本声明档位与文件实际码率/位深不一致时的处理策略。",
            defaultValue = JsonPrimitive("FALLBACK_NEXT"),
            validator = SettingValidators.oneOf(listOf("FALLBACK_NEXT", "KEEP_WITH_WARNING", "ABORT")),
            options = listOf(
                SelectOption("FALLBACK_NEXT", "回退下一档"),
                SelectOption("KEEP_WITH_WARNING", "保留并标记警告"),
                SelectOption("ABORT", "终止下载"),
            ),
        ),
        SettingSchema(
            key = SettingKeys.RESOLVE_TIMEOUT_MS,
            type = SettingType.DURATION,
            category = SettingCategory.DOWNLOAD,
            title = "脚本取址超时",
            description = "等待脚本返回 musicUrl 的最长时间（聚合脚本可能需要较久）。",
            defaultValue = JsonPrimitive(60_000),
            validator = SettingValidators.durationRange(5_000, 180_000),
            min = 5_000.0, max = 180_000.0, step = 1_000.0, unit = "ms",
        ),

        // ---------------- 网易云
        SettingSchema(
            key = SettingKeys.NETEASE_UA,
            type = SettingType.TEXT,
            category = SettingCategory.NETEASE,
            title = "网易云请求 User-Agent",
            description = "元数据请求与扫码登录共用固定 UA；扫码过程中请勿修改。",
            defaultValue = JsonPrimitive(LxHttpDefaults.USER_AGENT),
            validator = SettingValidators.text(300) { ua ->
                if (!ua.contains("Mozilla/5.0")) "UA 应包含 Mozilla/5.0" else null
            },
        ),
        SettingSchema(
            key = SettingKeys.NETEASE_POLL_MS,
            type = SettingType.DURATION,
            category = SettingCategory.NETEASE,
            title = "扫码轮询间隔",
            description = "过短可能触发风控（8821），建议 1200ms 及以上。",
            defaultValue = JsonPrimitive(1200),
            validator = SettingValidators.durationRange(800, 5_000),
            min = 800.0, max = 5_000.0, step = 100.0, unit = "ms",
        ),
        SettingSchema(
            key = SettingKeys.NETEASE_COVER_SIZE,
            type = SettingType.SELECT,
            category = SettingCategory.NETEASE,
            title = "封面尺寸",
            description = "通过网易云图片参数请求指定尺寸，不做本地缩放。",
            defaultValue = JsonPrimitive("640"),
            validator = SettingValidators.oneOf(listOf("640", "320", "200", "0")),
            options = listOf(
                SelectOption("640", "640 × 640"),
                SelectOption("320", "320 × 320"),
                SelectOption("200", "200 × 200"),
                SelectOption("0", "原图"),
            ),
        ),

        // ---------------- 标签
        SettingSchema(
            key = SettingKeys.TAG_MP3_SEPARATOR,
            type = SettingType.TEXT,
            category = SettingCategory.TAG,
            title = "MP3 多艺术家分隔符",
            description = "写入单个 TPE1 帧，值内用该分隔符连接（默认 /）。",
            defaultValue = JsonPrimitive("/"),
            validator = SettingValidators.text(5) { sep ->
                if (sep.any { it.isISOControl() }) "不能包含控制字符" else null
            },
        ),
        SettingSchema(
            key = SettingKeys.TAG_WRITE_LYRICS,
            type = SettingType.TOGGLE,
            category = SettingCategory.TAG,
            title = "写入歌词",
            description = "MP3 写入 USLT，FLAC 写入 LYRICS 注释。",
            defaultValue = JsonPrimitive(true),
        ),
        SettingSchema(
            key = SettingKeys.TAG_STRICT_VERIFY,
            type = SettingType.TOGGLE,
            category = SettingCategory.TAG,
            title = "严格核验模式",
            description = "开启后要求 L1 jaudiotagger 回读也通过；失败时保留原始下载文件并标记 TAG_VERIFY_FAILED。",
            defaultValue = JsonPrimitive(true),
        ),
        SettingSchema(
            key = SettingKeys.TAG_VERIFY_FAILURE_ACTION,
            type = SettingType.SELECT,
            category = SettingCategory.TAG,
            title = "核验失败处理",
            description = "默认提示用户手动重试或降级；也可自动降级为仅基础标签（仍会核验）或自动重试一次。",
            defaultValue = JsonPrimitive("MANUAL"),
            validator = SettingValidators.oneOf(listOf("MANUAL", "DOWNGRADE_BASIC", "RETRY")),
            options = listOf(
                SelectOption("MANUAL", "提示用户（重试 / 降级基础标签 / 保留原文件）"),
                SelectOption("DOWNGRADE_BASIC", "自动降级为仅基础标签"),
                SelectOption("RETRY", "自动重试一次"),
            ),
        ),

        // ---------------- 存储
        SettingSchema(
            key = SettingKeys.STORAGE_OUTPUT_DIR,
            type = SettingType.TEXT,
            category = SettingCategory.STORAGE,
            title = "输出目录",
            description = "留空使用平台默认音乐目录；桌面为本地路径，Android 可用下方 SAF 目录。",
            defaultValue = JsonPrimitive(""),
            validator = SettingValidators.text(400, allowEmpty = true) { path ->
                if (path.contains('\u0000')) "路径包含非法字符" else null
            },
        ),
        SettingSchema(
            key = SettingKeys.STORAGE_TEMP_DIR,
            type = SettingType.TEXT,
            category = SettingCategory.STORAGE,
            title = "临时目录",
            description = "留空使用应用数据目录下的 tmp；下载中的 .part 与标签副本存放于此。",
            defaultValue = JsonPrimitive(""),
            validator = SettingValidators.text(400, allowEmpty = true) { path ->
                if (path.contains('\u0000')) "路径包含非法字符" else null
            },
        ),
        SettingSchema(
            key = SettingKeys.STORAGE_KEEP_FAILED_TEMP,
            type = SettingType.TOGGLE,
            category = SettingCategory.STORAGE,
            title = "保留校验失败的临时文件",
            description = "默认关闭：下载完成或校验失败后立即清理任务临时目录（含标签副本），防止占满存储；断点续传的 .part 仅在任务可续传时保留，核验失败始终保留原始下载文件。",
            defaultValue = JsonPrimitive(false),
        ),
        SettingSchema(
            key = SettingKeys.STORAGE_HISTORY_ENABLED,
            type = SettingType.TOGGLE,
            category = SettingCategory.STORAGE,
            title = "持久化任务历史",
            description = "仅保存轻量任务记录（不做断点续传）。",
            defaultValue = JsonPrimitive(true),
        ),
        SettingSchema(
            key = SettingKeys.STORAGE_SAF_TREE_URI,
            type = SettingType.TEXT,
            category = SettingCategory.STORAGE,
            title = "Android SAF 输出目录",
            description = "Android 上通过系统目录选择器授权后写入的 tree URI；桌面忽略。",
            defaultValue = JsonPrimitive(""),
            validator = SettingValidators.text(600, allowEmpty = true) { uri ->
                if (uri.isNotBlank() && !uri.startsWith("content://")) "需为 content:// 开头的 SAF URI" else null
            },
            options = emptyList(),
        ),
    )

    /** 动态音源相关 schema：每个脚本声明的 sourceKey 生成启停、限流、档位开关，以及源顺序列表。 */
    fun sourceSchemas(sources: List<SourceDeclInfo>): List<SettingSchema> {
        val out = ArrayList<SettingSchema>()
        sources.forEach { source ->
            out.add(
                SettingSchema(
                    key = SettingKeys.sourceEnabled(source.key),
                    type = SettingType.TOGGLE,
                    category = SettingCategory.SOURCE,
                    title = "启用音源：${source.name}（${source.key}）",
                    description = "关闭后该音源不参与下载与档位并集计算。",
                    defaultValue = JsonPrimitive(true),
                ),
            )
            out.add(
                SettingSchema(
                    key = SettingKeys.sourceMaxCalls(source.key),
                    type = SettingType.SLIDER,
                    category = SettingCategory.SOURCE,
                    title = "${source.key} 限流上限",
                    description = "每个周期内允许脚本发起的上游 HTTP 解析次数。",
                    defaultValue = JsonPrimitive(SettingKeys.DEFAULT_LIMIT_MAX_CALLS),
                    validator = SettingValidators.intRange(1, 600),
                    min = 1.0, max = 600.0, step = 1.0, unit = "次",
                ),
            )
            out.add(
                SettingSchema(
                    key = SettingKeys.sourcePeriodMs(source.key),
                    type = SettingType.DURATION,
                    category = SettingCategory.SOURCE,
                    title = "${source.key} 限流周期",
                    description = "令牌桶补充周期。",
                    defaultValue = JsonPrimitive(SettingKeys.DEFAULT_LIMIT_PERIOD_MS),
                    validator = SettingValidators.durationRange(1_000, 3_600_000),
                    min = 1_000.0, max = 3_600_000.0, step = 1_000.0, unit = "ms",
                ),
            )
            out.add(
                SettingSchema(
                    key = SettingKeys.sourceBurst(source.key),
                    type = SettingType.SLIDER,
                    category = SettingCategory.SOURCE,
                    title = "${source.key} 突发容量",
                    description = "允许连续发起的请求数（burst）。",
                    defaultValue = JsonPrimitive(SettingKeys.DEFAULT_LIMIT_BURST),
                    validator = SettingValidators.intRange(1, 300),
                    min = 1.0, max = 300.0, step = 1.0, unit = "次",
                ),
            )
            source.supportedQualities.sortedBy { it.ordinal }.forEach { q ->
                out.add(
                    SettingSchema(
                        key = SettingKeys.sourceQuality(source.key, q),
                        type = SettingType.TOGGLE,
                        category = SettingCategory.SOURCE,
                        title = "${source.key} 档位：${q.lxKey}",
                        description = "仅可开关脚本声明支持的档位（D5 子集限制）；关闭后该档不进入回退链。",
                        defaultValue = JsonPrimitive(true),
                    ),
                )
            }
        }
        if (sources.isNotEmpty()) {
            val keys = sources.map { it.key }
            out.add(
                SettingSchema(
                    key = SettingKeys.SOURCE_ORDER,
                    type = SettingType.ORDERED_LIST,
                    category = SettingCategory.SOURCE,
                    title = "音源优先级顺序",
                    description = "多启用源时按此顺序尝试；靠前的源全部档位失败后自动换下一个启用源。",
                    defaultValue = JsonArray(keys.map { JsonPrimitive(it) }),
                    validator = SettingValidators.stringList(keys.toSet()),
                    options = keys.map { SelectOption(it, it) },
                ),
            )
        }
        return out
    }

    fun allSchemas(sources: List<SourceDeclInfo>): List<SettingSchema> =
        baseSchemas() + sourceSchemas(sources)
}
