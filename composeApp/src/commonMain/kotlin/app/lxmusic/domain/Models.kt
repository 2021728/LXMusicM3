package app.lxmusic.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * 洛雪自定义源支持的四档音质（与脚本 inited.qualitys 的 key 一一对应）。
 * 未知/更高档位（hires/atmos/master 等）不进入回退链，但会被记录用于展示。
 */
enum class LxQuality(val lxKey: String) {
    Q128("128k"),
    Q320("320k"),
    FLAC("flac"),
    FLAC24("flac24bit");

    companion object {
        fun fromLxKey(key: String): LxQuality? = entries.firstOrNull { it.lxKey == key }
    }
}

data class SourceLimitConfig(
    val sourceKey: String,
    val maxCalls: Int,
    val period: Duration,
    val burst: Int = maxCalls,
) {
    init {
        require(maxCalls > 0) { "maxCalls must be > 0" }
        require(period.isPositive()) { "period must be > 0" }
        require(burst > 0) { "burst must be > 0" }
    }
}

val DefaultSourceLimitConfig = SourceLimitConfig(
    sourceKey = "*",
    maxCalls = 120,
    period = 60.seconds,
    burst = 30,
)

data class LxScriptMetadata(
    val name: String,
    val description: String = "",
    val version: String = "",
    val author: String = "",
    val homepage: String = "",
    val fileName: String? = null,
)

data class LxSourceDeclaration(
    val key: String,
    val name: String,
    val type: String = "music",
    val actions: List<String> = listOf("musicUrl"),
    val qualitys: List<String> = emptyList(),
) {
    val supportedQualities: Set<LxQuality>
        get() = qualitys.mapNotNull { LxQuality.fromLxKey(it) }.toSet()

    val unknownQualities: Set<String>
        get() = qualitys.filter { LxQuality.fromLxKey(it) == null }.toSet()
}

data class LxInitedPayload(
    val sources: Map<String, LxSourceDeclaration>,
    val openDevTools: Boolean = false,
)

/**
 * 领域层的音源条目：key 为洛雪源 key（wy/kw/tx/kg/mg 等），来源于某个脚本。
 * userOverrideQualities 只能是 supportedQualities 的子集（D5）。
 */
data class LxSource(
    val scriptId: String,
    val key: String,
    val name: String,
    val supportedQualities: Set<LxQuality>,
    val unknownQualities: Set<String> = emptySet(),
    val userOverrideQualities: Set<LxQuality>? = null,
    val enabled: Boolean = true,
) {
    val effectiveQualities: Set<LxQuality>
        get() = supportedQualities.intersect(userOverrideQualities ?: supportedQualities)
}

@Serializable
data class Song(
    val uid: String,
    val title: String,
    val artists: List<String>,
    val album: String,
    val albumArtist: String? = null,
    val durationMs: Long? = null,
    val coverUrl: String? = null,
    val lyrics: String? = null,
    val musicInfo: JsonElement,
)
