package app.lxmusic.settings

import app.lxmusic.data.download.SourceCatalog
import app.lxmusic.data.script.ScriptCardState
import app.lxmusic.data.script.ScriptLoadStatus
import app.lxmusic.data.script.ScriptsUiState
import app.lxmusic.data.script.SourceCardState
import app.lxmusic.domain.LxQuality
import app.lxmusic.domain.LxScriptMetadata
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SettingsTest {

    private fun sourceCard(key: String, name: String, qualities: Set<LxQuality>, unknown: List<String> = emptyList()) = SourceCardState(
        key = key,
        name = name,
        type = "music",
        actions = listOf("musicUrl"),
        declaredQualities = qualities.map { it.lxKey } + unknown,
        supportedQualities = qualities.toList(),
        unknownQualities = unknown,
    )

    private fun scriptsState(vararg cards: Pair<String, List<SourceCardState>>): ScriptsUiState = ScriptsUiState(
        scripts = cards.mapIndexed { i, (name, sources) ->
            ScriptCardState(
                id = "script$i",
                fileName = "$name.js",
                metadata = LxScriptMetadata(name = name),
                status = ScriptLoadStatus.READY,
                sources = sources,
            )
        },
    )

    @Test
    fun settingValueValidationPersistsAndResets() = runBlocking {
        val store = InMemorySettingsStore()
        val repo = SettingsRepository(store)
        repo.initialize()
        assertTrue(repo.state.value.loaded)
        // 默认值
        assertEquals(2, repo.int(SettingKeys.CONCURRENCY, -1))
        assertEquals(listOf("flac24bit", "flac", "320k", "128k"), repo.stringList(SettingKeys.PREFERRED_ORDER))
        assertEquals("FALLBACK_NEXT", repo.string(SettingKeys.MISMATCH_POLICY))

        // 非法值被 validator 拒绝且不落盘
        assertTrue(repo.setLong(SettingKeys.CONCURRENCY, 99).isFailure)
        assertEquals(2, repo.int(SettingKeys.CONCURRENCY, -1))
        assertTrue(repo.setString(SettingKeys.NAMING_TEMPLATE, "../evil").isFailure)
        assertTrue(repo.setString(SettingKeys.NAMING_TEMPLATE, "no-title-var").isFailure)
        assertTrue(repo.setString(SettingKeys.MISMATCH_POLICY, "WHATEVER").isFailure)

        // 合法值保存并可被新仓库读取
        assertTrue(repo.setLong(SettingKeys.CONCURRENCY, 3).isSuccess)
        assertEquals(3, repo.int(SettingKeys.CONCURRENCY, -1))
        assertTrue(repo.setString(SettingKeys.MISMATCH_POLICY, "ABORT").isSuccess)
        assertTrue(repo.setLong(SettingKeys.RESOLVE_TIMEOUT_MS, 45_000).isSuccess)
        val repo2 = SettingsRepository(store)
        repo2.initialize()
        assertEquals(3, repo2.int(SettingKeys.CONCURRENCY, -1))
        assertEquals("ABORT", repo2.string(SettingKeys.MISMATCH_POLICY))
        assertEquals(45_000, repo2.long(SettingKeys.RESOLVE_TIMEOUT_MS, -1))

        // 恢复默认 = 清空覆盖值
        repo2.resetToDefaults()
        assertEquals(2, repo2.int(SettingKeys.CONCURRENCY, -1))
        assertEquals("FALLBACK_NEXT", repo2.string(SettingKeys.MISMATCH_POLICY))
        assertTrue(store.load().isEmpty())
    }

    @Test
    fun addingOneSchemaMakesItAvailableAndValidatedWithoutUiChanges() = runBlocking {
        val custom = SettingSchema(
            key = "custom.demoToggle",
            type = SettingType.TOGGLE,
            category = SettingCategory.TAG,
            title = "新增测试开关",
            defaultValue = JsonPrimitive(false),
        )
        val customNumber = SettingSchema(
            key = "custom.demoNumber",
            type = SettingType.SLIDER,
            category = SettingCategory.TAG,
            title = "新增测试数值",
            defaultValue = JsonPrimitive(5),
            validator = SettingValidators.intRange(1, 10),
            min = 1.0, max = 10.0, step = 1.0,
        )
        val base = SettingsSchemaBuilder.baseSchemas() + custom + customNumber
        val repo = SettingsRepository(InMemorySettingsStore(), baseSchemas = base)
        repo.initialize()
        assertTrue(repo.schema("custom.demoToggle") != null)
        assertTrue(repo.schema("custom.demoNumber") != null)
        assertFalse(repo.bool("custom.demoToggle", true))
        assertEquals(5, repo.int("custom.demoNumber", -1))
        assertTrue(repo.setBool("custom.demoToggle", true).isSuccess)
        assertTrue(repo.bool("custom.demoToggle", false))
        assertTrue(repo.setLong("custom.demoNumber", 11).isFailure)
        assertTrue(repo.setLong("custom.demoNumber", 8).isSuccess)
        assertEquals(8, repo.int("custom.demoNumber", -1))
    }

    @Test
    fun sourceSchemasAreDynamicAndQualityOverrideIsSubsetOnly() = runBlocking {
        val store = InMemorySettingsStore()
        val repo = SettingsRepository(store)
        repo.initialize()
        val decls = listOf(
            SourceDeclInfo("wy", "网易云", setOf(LxQuality.FLAC, LxQuality.Q320)),
            SourceDeclInfo("tx", "QQ音乐", setOf(LxQuality.Q128, LxQuality.FLAC)),
        )
        repo.setDynamicSchemas(SettingsSchemaBuilder.sourceSchemas(decls))
        assertNotNull(repo.schema(SettingKeys.sourceEnabled("wy")))
        assertNotNull(repo.schema(SettingKeys.sourceMaxCalls("wy")))
        assertNotNull(repo.schema(SettingKeys.sourceQuality("wy", LxQuality.FLAC)))
        assertNotNull(repo.schema(SettingKeys.SOURCE_ORDER))
        // 脚本未声明的档位不允许出现在 schema 中，直接设置也会被拒绝（D5）
        assertTrue(repo.schema(SettingKeys.sourceQuality("wy", LxQuality.Q128)) == null)
        assertTrue(repo.setBool(SettingKeys.sourceQuality("wy", LxQuality.Q128), false).isFailure)
        assertTrue(repo.setBool(SettingKeys.sourceQuality("wy", LxQuality.FLAC), false).isSuccess)
        assertFalse(repo.bool(SettingKeys.sourceQuality("wy", LxQuality.FLAC), true))
        assertEquals(listOf("wy", "tx"), repo.stringList(SettingKeys.SOURCE_ORDER))
        // 顺序列表不允许未知项
        assertTrue(repo.set(SettingKeys.SOURCE_ORDER, JsonArray(listOf(JsonPrimitive("wy"), JsonPrimitive("kg")))).isFailure)
        assertTrue(repo.set(SettingKeys.SOURCE_ORDER, JsonArray(listOf(JsonPrimitive("tx"), JsonPrimitive("wy")))).isSuccess)
        assertEquals(listOf("tx", "wy"), repo.stringList(SettingKeys.SOURCE_ORDER))
    }

    @Test
    fun sourceCatalogComputesUnionAndOrderAndRateLimitConfig() = runBlocking {
        val repo = SettingsRepository(InMemorySettingsStore())
        repo.initialize()
        val decls = listOf(
            SourceDeclInfo("wy", "网易云", LxQuality.entries.toSet()),
            SourceDeclInfo("tx", "QQ音乐", setOf(LxQuality.FLAC, LxQuality.Q320, LxQuality.Q128)),
        )
        repo.setDynamicSchemas(SettingsSchemaBuilder.sourceSchemas(decls))
        val state = scriptsState(
            "gd" to listOf(
                sourceCard("wy", "网易云", setOf(LxQuality.FLAC24, LxQuality.FLAC, LxQuality.Q320, LxQuality.Q128), unknown = listOf("hires", "atmos")),
                sourceCard("tx", "QQ音乐", setOf(LxQuality.FLAC, LxQuality.Q320, LxQuality.Q128)),
            ),
        )
        // 默认：两源启用 → 并集为四档（即使 tx 未声明 FLAC24，wy 声明了也要显示），且按偏好顺序排序
        assertEquals(
            listOf(LxQuality.FLAC24, LxQuality.FLAC, LxQuality.Q320, LxQuality.Q128),
            SourceCatalog.availableQualities(state, repo),
        )
        // 未知档位只展示，不进回退链
        assertEquals(setOf("hires", "atmos"), state.scripts[0].sources[0].unknownQualities.toSet())
        // 启用源顺序遵循 source.order
        assertEquals(listOf("wy", "tx"), SourceCatalog.enabledSources(state.scripts, repo).map { it.sourceKey })
        assertTrue(repo.set(SettingKeys.SOURCE_ORDER, JsonArray(listOf(JsonPrimitive("tx"), JsonPrimitive("wy")))).isSuccess)
        assertEquals(listOf("tx", "wy"), SourceCatalog.enabledSources(state.scripts, repo).map { it.sourceKey })

        // 关闭 tx 后只剩 wy：并集仍为四档
        assertTrue(repo.setBool(SettingKeys.sourceEnabled("tx"), false).isSuccess)
        assertEquals(
            listOf(LxQuality.FLAC24, LxQuality.FLAC, LxQuality.Q320, LxQuality.Q128),
            SourceCatalog.availableQualities(state, repo),
        )
        // 关闭 wy 的 FLAC24 档位覆盖 → wy 有效档位子集，tx 已禁用，并集不再含 FLAC24
        assertTrue(repo.setBool(SettingKeys.sourceQuality("wy", LxQuality.FLAC24), false).isSuccess)
        assertEquals(listOf(LxQuality.FLAC, LxQuality.Q320, LxQuality.Q128), SourceCatalog.availableQualities(state, repo))
        // 重新启用 tx：并集仍为 FLAC/Q320/Q128（两源皆无 FLAC24）
        assertTrue(repo.setBool(SettingKeys.sourceEnabled("tx"), true).isSuccess)
        assertEquals(listOf(LxQuality.FLAC, LxQuality.Q320, LxQuality.Q128), SourceCatalog.availableQualities(state, repo))
        val wy = SourceCatalog.enabledSources(state.scripts, repo).first()
        assertEquals(setOf(LxQuality.FLAC, LxQuality.Q320, LxQuality.Q128), wy.effectiveQualities)

        // 限流配置实时来自设置
        assertTrue(repo.setLong(SettingKeys.sourceMaxCalls("wy"), 10).isSuccess)
        assertTrue(repo.setLong(SettingKeys.sourcePeriodMs("wy"), 30_000).isSuccess)
        assertTrue(repo.setLong(SettingKeys.sourceBurst("wy"), 5).isSuccess)
        val cfg = SourceCatalog.rateLimitConfigs(state.scripts, repo).first { it.sourceKey == "wy" }
        assertEquals(10, cfg.maxCalls)
        assertEquals(30_000, cfg.period.inWholeMilliseconds)
        assertEquals(5, cfg.burst)
        val defaultCfg = SourceCatalog.rateLimitConfigs(state.scripts, repo).first { it.sourceKey == "*" }
        assertEquals(120, defaultCfg.maxCalls)
        assertEquals(60_000, defaultCfg.period.inWholeMilliseconds)
        assertEquals(30, defaultCfg.burst)
    }

    @Test
    fun neteaseRuntimeConfigReadsSettings() = runBlocking {
        val repo = SettingsRepository(InMemorySettingsStore())
        repo.initialize()
        val defaults = repo.neteaseRuntimeConfig()
        assertEquals(1200, defaults.pollIntervalMs)
        assertEquals(640, defaults.coverSize)
        assertTrue(defaults.userAgent.contains("Mozilla/5.0"))
        assertTrue(repo.setString(SettingKeys.NETEASE_POLL_MS, "??").isFailure)
        assertTrue(repo.setLong(SettingKeys.NETEASE_POLL_MS, 1500).isSuccess)
        assertTrue(repo.setString(SettingKeys.NETEASE_COVER_SIZE, "0").isSuccess)
        assertTrue(repo.setString(SettingKeys.NETEASE_UA, "CustomUA").isFailure)
        val updated = repo.neteaseRuntimeConfig()
        assertEquals(1500, updated.pollIntervalMs)
        assertEquals(null, updated.coverSize)
    }
}
