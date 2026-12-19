package app.lxmusic.data.download

import app.lxmusic.data.script.ScriptCardState
import app.lxmusic.data.script.ScriptLoadStatus
import app.lxmusic.data.script.ScriptsUiState
import app.lxmusic.domain.LxQuality
import app.lxmusic.domain.SourceChoice
import app.lxmusic.domain.SourceLimitConfig
import app.lxmusic.settings.SettingKeys
import app.lxmusic.settings.SettingsRepository
import app.lxmusic.settings.SourceDeclInfo
import kotlin.time.Duration.Companion.milliseconds

/**
 * 从脚本声明 + 用户设置推导当前可用的音源与档位：
 * - 档位覆盖只可能是脚本 supportedQualities 的子集（D5）；
 * - 未知档位（hires/atmos/master 等）不进入回退链；
 * - 仅 READY 的脚本、且启用状态的音源参与。
 */
object SourceCatalog {

    fun declInfos(scripts: List<ScriptCardState>): List<SourceDeclInfo> {
        val map = LinkedHashMap<String, SourceDeclInfo>()
        scripts.filter { it.status == ScriptLoadStatus.READY }.forEach { card ->
            card.sources.forEach { source ->
                val merged = map[source.key]?.supportedQualities.orEmpty() + source.supportedQualities
                map[source.key] = SourceDeclInfo(source.key, source.name, merged)
            }
        }
        return map.values.toList()
    }

    fun allSourceChoices(scripts: List<ScriptCardState>, settings: SettingsRepository?): List<SourceChoice> {
        val out = ArrayList<SourceChoice>()
        scripts.filter { it.status == ScriptLoadStatus.READY }.forEach { card ->
            card.sources.forEach { source ->
                val effective = source.supportedQualities.filter { q ->
                    settings == null || settings.bool(SettingKeys.sourceQuality(source.key, q), true)
                }.toSet()
                out.add(
                    SourceChoice(
                        scriptId = card.id,
                        sourceKey = source.key,
                        name = source.name,
                        effectiveQualities = effective,
                    ),
                )
            }
        }
        return out
    }

    fun isEnabled(sourceKey: String, settings: SettingsRepository?): Boolean =
        settings == null || settings.bool(SettingKeys.sourceEnabled(sourceKey), true)

    /** 启用音源按用户设定的 source.order 排序；未出现在顺序表中的排在其后并保持声明顺序。 */
    fun enabledSources(scripts: List<ScriptCardState>, settings: SettingsRepository?): List<SourceChoice> {
        val all = allSourceChoices(scripts, settings).filter { isEnabled(it.sourceKey, settings) }
        val order = settings?.stringList(SettingKeys.SOURCE_ORDER).orEmpty()
        if (order.isEmpty()) return all
        val index = order.withIndex().associate { it.value to it.index }
        return all.withIndex().sortedWith(
            compareBy<IndexedValue<SourceChoice>> { index[it.value.sourceKey] ?: Int.MAX_VALUE }
                .thenBy { it.index },
        ).map { it.value }
    }

    /** 所有启用音源有效档位的交集，并按用户偏好顺序排序（UI 只展示这些档位）。 */
    fun availableQualities(scripts: ScriptsUiState, settings: SettingsRepository?): List<LxQuality> {
        val enabled = enabledSources(scripts.scripts, settings)
        if (enabled.isEmpty()) return emptyList()
        val intersection = enabled.map { it.effectiveQualities }.reduce { acc, set -> acc.intersect(set) }
        val order = settings?.stringList(SettingKeys.PREFERRED_ORDER).orEmpty()
            .mapNotNull { LxQuality.fromLxKey(it) }
            .ifEmpty { LxQuality.entries.reversed() }
        return order.filter { it in intersection }.distinct()
    }

    fun rateLimitConfigs(scripts: List<ScriptCardState>, settings: SettingsRepository?): List<SourceLimitConfig> {
        val configs = ArrayList<SourceLimitConfig>()
        configs.add(
            SourceLimitConfig(
                sourceKey = app.lxmusic.domain.DefaultSourceLimitConfig.sourceKey,
                maxCalls = SettingKeys.DEFAULT_LIMIT_MAX_CALLS,
                period = SettingKeys.DEFAULT_LIMIT_PERIOD_MS.milliseconds,
                burst = SettingKeys.DEFAULT_LIMIT_BURST,
            ),
        )
        val keys = declInfos(scripts).map { it.key }
        keys.forEach { key ->
            val maxCalls = settings?.int(SettingKeys.sourceMaxCalls(key), SettingKeys.DEFAULT_LIMIT_MAX_CALLS)
                ?: SettingKeys.DEFAULT_LIMIT_MAX_CALLS
            val periodMs = settings?.long(SettingKeys.sourcePeriodMs(key), SettingKeys.DEFAULT_LIMIT_PERIOD_MS)
                ?: SettingKeys.DEFAULT_LIMIT_PERIOD_MS
            val burst = settings?.int(SettingKeys.sourceBurst(key), SettingKeys.DEFAULT_LIMIT_BURST)
                ?: SettingKeys.DEFAULT_LIMIT_BURST
            configs.add(
                SourceLimitConfig(
                    sourceKey = key,
                    maxCalls = maxCalls.coerceAtLeast(1),
                    period = periodMs.coerceAtLeast(1000).milliseconds,
                    burst = burst.coerceAtLeast(1),
                ),
            )
        }
        return configs
    }
}
