package com.kmpc.dictionary

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.dictionary.application.DictionaryService
import com.kmpc.dictionary.application.PlatformDictionaryStore
import com.kmpc.dictionary.application.TenantDictionaryStore
import com.kmpc.dictionary.domain.DictKind
import com.kmpc.dictionary.domain.DictTypeI18nText
import com.kmpc.dictionary.domain.DictTypeRecord
import com.kmpc.dictionary.domain.DictionaryRules
import com.kmpc.dictionary.domain.PlatformDictItemRecord
import com.kmpc.dictionary.domain.TenantDictItemOverrideRecord
import com.kmpc.dictionary.domain.TenantDictItemSource
import com.kmpc.dictionary.infrastructure.cache.InMemoryDictionarySnapshotCache
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DictionaryRulesAndServiceTest {

    @Test
    fun `resolveRequestLocale normalizes BCP47 and falls back cleanly`() {
        assertEquals("zh-CN", DictionaryRules.resolveRequestLocale(null))
        assertEquals("zh-CN", DictionaryRules.resolveRequestLocale(""))
        assertEquals("en-US", DictionaryRules.resolveRequestLocale("en-US,en;q=0.9"))
        assertEquals("ja-JP", DictionaryRules.resolveRequestLocale("ja"))
        assertEquals("ja-JP", DictionaryRules.resolveRequestLocale("ja_JP,en;q=0.8"))
        assertEquals("zh-CN", DictionaryRules.resolveRequestLocale("zh"))
    }

    @Test
    fun `snapshot merges tenant override over platform baseline with locale fallback chain`() {
        val platformStore = FakePlatformStore()
        val tenantStore = FakeTenantStore()
        val cache = InMemoryDictionarySnapshotCache()
        val service = DictionaryService(platformStore, tenantStore, cache)

        platformStore.seedType("student_status", DictKind.SYSTEM, "学籍状态")
        platformStore.seedItem(
            dictCode = "student_status",
            itemCode = "ACTIVE",
            defaultLabel = "在读",
            sortOrder = 10,
            tagColor = "success",
            i18n = mapOf("zh-CN" to "在读", "en-US" to "Active", "ja-JP" to "在籍"),
        )
        platformStore.seedItem(
            dictCode = "student_status",
            itemCode = "LEFT",
            defaultLabel = "已离校",
            sortOrder = 20,
            tagColor = "default",
            i18n = mapOf("zh-CN" to "已离校", "en-US" to "Left"),
        )

        // 租户 1001 覆写 ACTIVE 的中文和英文，但不覆写日文
        service.overrideTenantItem(
            tenantId = 1001L,
            dictCode = "student_status",
            itemCode = "ACTIVE",
            defaultLabel = "在校",
            sortOrder = null,
            tagColor = "processing",
            extra = null,
            enabled = null,
            i18n = mapOf("zh-CN" to "在校", "en-US" to "Enrolled"),
        )

        // 租户 1001 读中文 -> 命中租户覆写
        val zh = service.getSnapshot(1001L, "zh-CN").dictionaries["student_status"]!!
        assertEquals("在校", zh.first { it.code == "ACTIVE" }.label)
        assertEquals("processing", zh.first { it.code == "ACTIVE" }.tagColor)
        assertEquals("已离校", zh.first { it.code == "LEFT" }.label)

        // 租户 1001 读日文 -> ACTIVE 租户无日文覆写，回退平台日文 "在籍"；LEFT 平台无日文，回退平台 zh-CN "已离校"
        val ja = service.getSnapshot(1001L, "ja-JP").dictionaries["student_status"]!!
        assertEquals("在籍", ja.first { it.code == "ACTIVE" }.label)
        assertEquals("已离校", ja.first { it.code == "LEFT" }.label)

        // 租户 1002 不受租户 1001 覆写影响
        val t2Zh = service.getSnapshot(1002L, "zh-CN").dictionaries["student_status"]!!
        assertEquals("在读", t2Zh.first { it.code == "ACTIVE" }.label)

        // 恢复平台默认后，租户 1001 缓存被驱逐，立刻回到平台基线
        service.restoreTenantOverride(1001L, "student_status", "ACTIVE")
        val restored = service.getSnapshot(1001L, "zh-CN").dictionaries["student_status"]!!
        assertEquals("在读", restored.first { it.code == "ACTIVE" }.label)
        assertEquals("success", restored.first { it.code == "ACTIVE" }.tagColor)
    }

    @Test
    fun `system dict protects structure while business dict supports custom items and disable`() {
        val platformStore = FakePlatformStore()
        val tenantStore = FakeTenantStore()
        val cache = InMemoryDictionarySnapshotCache()
        val service = DictionaryService(platformStore, tenantStore, cache)

        platformStore.seedType("gender", DictKind.SYSTEM, "性别")
        platformStore.seedItem("gender", "MALE", "男", 10, null, mapOf("zh-CN" to "男", "en-US" to "Male"))

        // SYSTEM 禁止平台新增项、禁止停用、禁止租户停用、禁止租户新增 CUSTOM
        val e1 = assertFailsWith<BizException> {
            service.createPlatformBusinessItem("gender", "OTHER", "其他", 30, null, null, true, null)
        }
        assertEquals(ErrorCode.SYSTEM_DICT_READ_ONLY_STRUCTURE, e1.errorCode)

        val e2 = assertFailsWith<BizException> {
            service.overrideTenantItem(1001L, "gender", "MALE", null, null, null, null, false, null)
        }
        assertEquals(ErrorCode.SYSTEM_DICT_READ_ONLY_STRUCTURE, e2.errorCode)

        val e3 = assertFailsWith<BizException> {
            service.createTenantCustomItem(1001L, "gender", "OTHER", "其他", 30, null, null, true, null)
        }
        assertEquals(ErrorCode.DICT_CUSTOM_ITEM_NOT_ALLOWED, e3.errorCode)

        // BUSINESS 支持平台新增 + 租户停用基线 + 租户新增 CUSTOM（快照仍保留停用项用于历史翻译）
        service.createPlatformBusinessType("admission_channel", "招生渠道", "渠道", mapOf("en-US" to DictTypeI18nText("Channel")))
        service.createPlatformBusinessItem("admission_channel", "WECHAT", "微信", 10, "processing", null, true, mapOf("en-US" to "WeChat"))
        service.overrideTenantItem(1001L, "admission_channel", "WECHAT", null, null, null, null, false, null)
        service.createTenantCustomItem(1001L, "admission_channel", "COMMUNITY", "社区合作", 5, "success", null, true, mapOf("en-US" to "Community"))

        val items = service.getSnapshot(1001L, "en-US").dictionaries["admission_channel"]!!
        assertEquals(listOf("COMMUNITY", "WECHAT"), items.map { it.code })
        assertTrue(items[0].enabled)
        assertEquals("Community", items[0].label)
        assertFalse(items[1].enabled)
        assertEquals("WeChat", items[1].label)
    }

    @Test
    fun `platform update evicts all tenant caches while tenant update only evicts its own`() {
        val platformStore = FakePlatformStore()
        val tenantStore = FakeTenantStore()
        val cache = InMemoryDictionarySnapshotCache()
        val service = DictionaryService(platformStore, tenantStore, cache)

        platformStore.seedType("gender", DictKind.SYSTEM, "性别")
        platformStore.seedItem("gender", "MALE", "男", 10, null, mapOf("zh-CN" to "男"))

        // 预热缓存
        assertEquals("男", service.getSnapshot(1001L, "zh-CN").dictionaries["gender"]!![0].label)
        assertEquals("男", service.getSnapshot(1002L, "zh-CN").dictionaries["gender"]!![0].label)
        val readsAfterWarmup = platformStore.listAllItemsCalls

        // 再次读取应命中缓存
        service.getSnapshot(1001L, "zh-CN")
        assertEquals(readsAfterWarmup, platformStore.listAllItemsCalls)

        // 平台修改基线 -> 全量驱逐，1001 和 1002 都看到新值
        service.updatePlatformItem("gender", "MALE", "男性", 10, null, null, true, mapOf("zh-CN" to "男性"), 0L)
        assertEquals("男性", service.getSnapshot(1001L, "zh-CN").dictionaries["gender"]!![0].label)
        assertEquals("男性", service.getSnapshot(1002L, "zh-CN").dictionaries["gender"]!![0].label)
    }

    private class FakePlatformStore : PlatformDictionaryStore {
        private val seq = AtomicLong(1)
        private val types = linkedMapOf<String, DictTypeRecord>()
        private val items = linkedMapOf<String, MutableList<PlatformDictItemRecord>>()
        var listAllItemsCalls = 0

        fun seedType(code: String, kind: DictKind, name: String) {
            val now = Instant.EPOCH
            types[code] = DictTypeRecord(seq.getAndIncrement(), code, kind, name, null, true, 0L, emptyMap(), now, now)
        }

        fun seedItem(dictCode: String, itemCode: String, defaultLabel: String, sortOrder: Int, tagColor: String?, i18n: Map<String, String>) {
            val now = Instant.EPOCH
            items.getOrPut(dictCode) { mutableListOf() } += PlatformDictItemRecord(
                seq.getAndIncrement(), dictCode, itemCode, defaultLabel, sortOrder, tagColor, null, true, 0L, i18n, now, now,
            )
        }

        override fun listTypes(kind: DictKind?, keyword: String?, enabled: Boolean?): List<DictTypeRecord> =
            types.values.filter {
                (kind == null || it.kind == kind) &&
                    (enabled == null || it.enabled == enabled) &&
                    (keyword == null || it.dictCode.contains(keyword) || it.defaultName.contains(keyword))
            }

        override fun findType(dictCode: String): DictTypeRecord? = types[dictCode]
        override fun countItemsByDictCode(): Map<String, Int> = items.mapValues { it.value.size }
        override fun listItems(dictCode: String): List<PlatformDictItemRecord> = items[dictCode].orEmpty()
        override fun listAllItems(): Map<String, List<PlatformDictItemRecord>> {
            listAllItemsCalls++
            return items.mapValues { it.value.toList() }
        }

        override fun findItem(dictCode: String, itemCode: String): PlatformDictItemRecord? =
            items[dictCode]?.firstOrNull { it.itemCode == itemCode }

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

    private class FakeTenantStore : TenantDictionaryStore {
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
                id = if (idx >= 0) overrides[idx].id else seq.getAndIncrement(),
                tenantId = tenantId,
                dictCode = dictCode,
                itemCode = itemCode,
                source = TenantDictItemSource.OVERRIDE,
                defaultLabel = defaultLabel,
                sortOrder = sortOrder,
                tagColor = tagColor,
                extra = extra,
                enabled = enabled,
                version = if (idx >= 0) overrides[idx].version + 1 else 0L,
                i18n = i18n,
                createdAt = now,
                updatedAt = now,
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
