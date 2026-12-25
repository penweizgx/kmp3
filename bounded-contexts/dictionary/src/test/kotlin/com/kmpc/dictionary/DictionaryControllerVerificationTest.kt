package com.kmpc.dictionary

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.dictionary.api.CreatePlatformDictItemRequest
import com.kmpc.dictionary.api.CreatePlatformDictTypeRequest
import com.kmpc.dictionary.api.CreateTenantCustomItemRequest
import com.kmpc.dictionary.api.DictionarySnapshotController
import com.kmpc.dictionary.api.OverrideTenantDictItemRequest
import com.kmpc.dictionary.api.PlatformDictionaryController
import com.kmpc.dictionary.api.TenantDictionaryController
import com.kmpc.dictionary.api.UpdatePlatformDictItemRequest
import com.kmpc.dictionary.application.DictionaryService
import com.kmpc.dictionary.application.PlatformDictionaryStore
import com.kmpc.dictionary.application.TenantDictionaryStore
import com.kmpc.dictionary.domain.DictKind
import com.kmpc.dictionary.domain.DictTypeI18nText
import com.kmpc.dictionary.domain.DictTypeRecord
import com.kmpc.dictionary.domain.PlatformDictItemRecord
import com.kmpc.dictionary.domain.TenantDictItemOverrideRecord
import com.kmpc.dictionary.domain.TenantDictItemSource
import com.kmpc.dictionary.infrastructure.cache.InMemoryDictionarySnapshotCache
import com.kmpc.platform.persistence.tenant.TenantContext
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 端到端控制器链路验证：
 * 覆盖无租户基线快照、租户上下文合并、中/英/日三语切换、平台更新全量失效、
 * 租户覆写/恢复默认、BUSINESS 独有项及错误码守卫。
 */
class DictionaryControllerVerificationTest {

    @Test
    fun `full workflow across platform, tenant, i18n, and snapshot controllers`() {
        val platformStore = InMemoryPlatformStore()
        val tenantStore = InMemoryTenantStore()
        val service = DictionaryService(platformStore, tenantStore, InMemoryDictionarySnapshotCache())

        val snapshotCtrl = DictionarySnapshotController(service)
        val platformCtrl = PlatformDictionaryController(service)
        val tenantCtrl = TenantDictionaryController(service)

        // 1. 预置 SYSTEM 字典 gender
        platformStore.seedSystem("gender", "性别")
        platformStore.seedSystemItem(
            "gender",
            "MALE",
            "男",
            10,
            null,
            mapOf("zh-CN" to "男", "en-US" to "Male", "ja-JP" to "男性"),
        )
        platformStore.seedSystemItem(
            "gender",
            "FEMALE",
            "女",
            20,
            null,
            mapOf("zh-CN" to "女", "en-US" to "Female", "ja-JP" to "女性"),
        )

        // 2. 平台创建 BUSINESS 字典 admission_channel 并添加基线项
        platformCtrl.createType(
            CreatePlatformDictTypeRequest(
                dictCode = "admission_channel",
                defaultName = "招生渠道",
                i18n = mapOf("en-US" to DictTypeI18nText("Admission Channel")),
            ),
        )
        platformCtrl.createItem(
            "admission_channel",
            CreatePlatformDictItemRequest(
                itemCode = "WECHAT",
                defaultLabel = "微信推广",
                sortOrder = 10,
                tagColor = "processing",
                i18n = mapOf("zh-CN" to "微信推广", "en-US" to "WeChat", "ja-JP" to "WeChat広告"),
            ),
        )

        // 3. 无租户上下文读取快照（如选租户页）-> 返回平台基线 + 多语言切换
        TenantContext.clear()
        val baseZh = snapshotCtrl.getSnapshot("zh-CN").data!!
        assertNull(baseZh.tenantId)
        assertEquals("男", baseZh.dictionaries["gender"]!!.first { it.code == "MALE" }.label)
        assertEquals("Male", snapshotCtrl.getSnapshot("en-US").data!!.dictionaries["gender"]!!.first { it.code == "MALE" }.label)
        assertEquals("男性", snapshotCtrl.getSnapshot("ja-JP").data!!.dictionaries["gender"]!!.first { it.code == "MALE" }.label)

        // 4. 在租户 1000001 下覆写 gender/MALE、停用 admission_channel/WECHAT、新增独有项 COMMUNITY
        TenantContext.runWith(1000001L) {
            tenantCtrl.overrideItem(
                "gender",
                "MALE",
                OverrideTenantDictItemRequest(
                    defaultLabel = "男生",
                    i18n = mapOf("zh-CN" to "男生", "en-US" to "Boy"),
                ),
            )
            tenantCtrl.overrideItem(
                "admission_channel",
                "WECHAT",
                OverrideTenantDictItemRequest(enabled = false),
            )
            tenantCtrl.createCustomItem(
                "admission_channel",
                CreateTenantCustomItemRequest(
                    itemCode = "COMMUNITY",
                    defaultLabel = "社区合作",
                    sortOrder = 5,
                    tagColor = "success",
                    i18n = mapOf("zh-CN" to "社区合作", "en-US" to "Community"),
                ),
            )

            // 租户 1000001 中文/英文命中覆写，日文回退平台基线 "男性"
            assertEquals("男生", snapshotCtrl.getSnapshot("zh-CN").data!!.dictionaries["gender"]!!.first { it.code == "MALE" }.label)
            assertEquals("Boy", snapshotCtrl.getSnapshot("en-US").data!!.dictionaries["gender"]!!.first { it.code == "MALE" }.label)
            assertEquals("男性", snapshotCtrl.getSnapshot("ja-JP").data!!.dictionaries["gender"]!!.first { it.code == "MALE" }.label)

            // BUSINESS 停用项仍在快照中供历史展示，CUSTOM 项按 sortOrder 排在前面
            val channels = snapshotCtrl.getSnapshot("zh-CN").data!!.dictionaries["admission_channel"]!!
            assertEquals(listOf("COMMUNITY", "WECHAT"), channels.map { it.code })
            assertTrue(channels[0].enabled)
            assertFalse(channels[1].enabled)

            // 管理明细正确标记来源
            val managed = tenantCtrl.getTypeDetail("admission_channel", "zh-CN").data!!
            assertEquals(TenantDictItemSource.CUSTOM, managed.items[0].source)
            assertEquals(TenantDictItemSource.OVERRIDE, managed.items[1].source)

            // 恢复默认后回到平台基线
            tenantCtrl.restoreOverride("gender", "MALE")
            assertEquals("男", snapshotCtrl.getSnapshot("zh-CN").data!!.dictionaries["gender"]!!.first { it.code == "MALE" }.label)
        }

        // 5. 平台修改基线后，全量缓存失效，租户 1000002 立刻看到新值
        platformCtrl.updateItem(
            "gender",
            "FEMALE",
            UpdatePlatformDictItemRequest(
                defaultLabel = "女性",
                sortOrder = 20,
                enabled = true,
                i18n = mapOf("zh-CN" to "女性", "en-US" to "Female", "ja-JP" to "女性"),
                version = 0L,
            ),
        )
        TenantContext.runWith(1000002L) {
            assertEquals("女性", snapshotCtrl.getSnapshot("zh-CN").data!!.dictionaries["gender"]!!.first { it.code == "FEMALE" }.label)
        }

        // 6. 无租户上下文调租户管理端点 -> 90007
        TenantContext.clear()
        val missingTenantEx = assertFailsWith<BizException> {
            tenantCtrl.listTypes("zh-CN")
        }
        assertEquals(ErrorCode.TENANT_CONTEXT_MISSING, missingTenantEx.errorCode)
    }

    private class InMemoryPlatformStore : PlatformDictionaryStore {
        private val seq = AtomicLong(1)
        private val types = linkedMapOf<String, DictTypeRecord>()
        private val items = linkedMapOf<String, MutableList<PlatformDictItemRecord>>()

        fun seedSystem(code: String, name: String) {
            val now = Instant.EPOCH
            types[code] = DictTypeRecord(seq.getAndIncrement(), code, DictKind.SYSTEM, name, null, true, 0L, emptyMap(), now, now)
        }

        fun seedSystemItem(dictCode: String, itemCode: String, defaultLabel: String, sortOrder: Int, tagColor: String?, i18n: Map<String, String>) {
            val now = Instant.EPOCH
            items.getOrPut(dictCode) { mutableListOf() } += PlatformDictItemRecord(
                seq.getAndIncrement(), dictCode, itemCode, defaultLabel, sortOrder, tagColor, null, true, 0L, i18n, now, now,
            )
        }

        override fun listTypes(kind: DictKind?, keyword: String?, enabled: Boolean?): List<DictTypeRecord> =
            types.values.filter { (kind == null || it.kind == kind) && (enabled == null || it.enabled == enabled) }

        override fun findType(dictCode: String): DictTypeRecord? = types[dictCode]
        override fun countItemsByDictCode(): Map<String, Int> = items.mapValues { it.value.size }
        override fun listItems(dictCode: String): List<PlatformDictItemRecord> = items[dictCode].orEmpty()
        override fun listAllItems(): Map<String, List<PlatformDictItemRecord>> = items.mapValues { it.value.toList() }
        override fun findItem(dictCode: String, itemCode: String): PlatformDictItemRecord? = items[dictCode]?.firstOrNull { it.itemCode == itemCode }

        override fun createType(dictCode: String, kind: DictKind, defaultName: String, description: String?, enabled: Boolean, i18n: Map<String, DictTypeI18nText>): DictTypeRecord {
            val now = Instant.EPOCH
            val rec = DictTypeRecord(seq.getAndIncrement(), dictCode, kind, defaultName, description, enabled, 0L, i18n, now, now)
            types[dictCode] = rec
            return rec
        }

        override fun updateType(dictCode: String, defaultName: String, description: String?, enabled: Boolean, i18n: Map<String, DictTypeI18nText>, expectedVersion: Long?): DictTypeRecord {
            val cur = types[dictCode]!!
            val updated = cur.copy(defaultName = defaultName, description = description, enabled = enabled, i18n = i18n, version = cur.version + 1)
            types[dictCode] = updated
            return updated
        }

        override fun createItem(dictCode: String, itemCode: String, defaultLabel: String, sortOrder: Int, tagColor: String?, extra: Map<String, Any?>?, enabled: Boolean, i18n: Map<String, String>): PlatformDictItemRecord {
            val now = Instant.EPOCH
            val rec = PlatformDictItemRecord(seq.getAndIncrement(), dictCode, itemCode, defaultLabel, sortOrder, tagColor, extra, enabled, 0L, i18n, now, now)
            items.getOrPut(dictCode) { mutableListOf() } += rec
            return rec
        }

        override fun updateItem(dictCode: String, itemCode: String, defaultLabel: String, sortOrder: Int, tagColor: String?, extra: Map<String, Any?>?, enabled: Boolean, i18n: Map<String, String>, expectedVersion: Long?): PlatformDictItemRecord {
            val list = items[dictCode]!!
            val idx = list.indexOfFirst { it.itemCode == itemCode }
            val cur = list[idx]
            val updated = cur.copy(defaultLabel = defaultLabel, sortOrder = sortOrder, tagColor = tagColor, extra = extra, enabled = enabled, i18n = i18n, version = cur.version + 1)
            list[idx] = updated
            return updated
        }
    }

    private class InMemoryTenantStore : TenantDictionaryStore {
        private val seq = AtomicLong(1000)
        private val overrides = mutableListOf<TenantDictItemOverrideRecord>()

        override fun listAllOverrides(tenantId: Long): Map<String, List<TenantDictItemOverrideRecord>> =
            overrides.filter { it.tenantId == tenantId }.groupBy { it.dictCode }

        override fun listOverrides(tenantId: Long, dictCode: String): List<TenantDictItemOverrideRecord> =
            overrides.filter { it.tenantId == tenantId && it.dictCode == dictCode }

        override fun findOverride(tenantId: Long, dictCode: String, itemCode: String): TenantDictItemOverrideRecord? =
            overrides.firstOrNull { it.tenantId == tenantId && it.dictCode == dictCode && it.itemCode == itemCode }

        override fun upsertOverride(tenantId: Long, dictCode: String, itemCode: String, defaultLabel: String?, sortOrder: Int?, tagColor: String?, extra: Map<String, Any?>?, enabled: Boolean?, i18n: Map<String, String>): TenantDictItemOverrideRecord {
            val idx = overrides.indexOfFirst { it.tenantId == tenantId && it.dictCode == dictCode && it.itemCode == itemCode }
            val now = Instant.EPOCH
            val rec = TenantDictItemOverrideRecord(
                if (idx >= 0) overrides[idx].id else seq.getAndIncrement(),
                tenantId, dictCode, itemCode, TenantDictItemSource.OVERRIDE, defaultLabel, sortOrder, tagColor, extra, enabled,
                if (idx >= 0) overrides[idx].version + 1 else 0L, i18n, now, now,
            )
            if (idx >= 0) overrides[idx] = rec else overrides += rec
            return rec
        }

        override fun deleteOverride(tenantId: Long, dictCode: String, itemCode: String): Boolean =
            overrides.removeIf { it.tenantId == tenantId && it.dictCode == dictCode && it.itemCode == itemCode && it.source == TenantDictItemSource.OVERRIDE }

        override fun createCustomItem(tenantId: Long, dictCode: String, itemCode: String, defaultLabel: String, sortOrder: Int, tagColor: String?, extra: Map<String, Any?>?, enabled: Boolean, i18n: Map<String, String>): TenantDictItemOverrideRecord {
            val now = Instant.EPOCH
            val rec = TenantDictItemOverrideRecord(seq.getAndIncrement(), tenantId, dictCode, itemCode, TenantDictItemSource.CUSTOM, defaultLabel, sortOrder, tagColor, extra, enabled, 0L, i18n, now, now)
            overrides += rec
            return rec
        }

        override fun updateCustomItem(tenantId: Long, dictCode: String, itemCode: String, defaultLabel: String, sortOrder: Int, tagColor: String?, extra: Map<String, Any?>?, enabled: Boolean, i18n: Map<String, String>, expectedVersion: Long?): TenantDictItemOverrideRecord {
            val idx = overrides.indexOfFirst { it.tenantId == tenantId && it.dictCode == dictCode && it.itemCode == itemCode && it.source == TenantDictItemSource.CUSTOM }
            val cur = overrides[idx]
            val updated = cur.copy(defaultLabel = defaultLabel, sortOrder = sortOrder, tagColor = tagColor, extra = extra, enabled = enabled, i18n = i18n, version = cur.version + 1)
            overrides[idx] = updated
            return updated
        }
    }
}
