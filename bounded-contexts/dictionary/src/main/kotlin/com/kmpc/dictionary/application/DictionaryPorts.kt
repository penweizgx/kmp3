package com.kmpc.dictionary.application

import com.kmpc.dictionary.domain.DictKind
import com.kmpc.dictionary.domain.DictTypeI18nText
import com.kmpc.dictionary.domain.DictTypeRecord
import com.kmpc.dictionary.domain.PlatformDictItemRecord
import com.kmpc.dictionary.domain.ResolvedDictItem
import com.kmpc.dictionary.domain.TenantDictItemOverrideRecord

/** 平台库读写端口（仅操作 p_dict_* 表，独立事务）。 */
interface PlatformDictionaryStore {
    fun listTypes(kind: DictKind? = null, keyword: String? = null, enabled: Boolean? = null): List<DictTypeRecord>
    fun findType(dictCode: String): DictTypeRecord?
    fun countItemsByDictCode(): Map<String, Int>
    fun listItems(dictCode: String): List<PlatformDictItemRecord>
    fun listAllItems(): Map<String, List<PlatformDictItemRecord>>
    fun findItem(dictCode: String, itemCode: String): PlatformDictItemRecord?
    fun createType(
        dictCode: String,
        kind: DictKind,
        defaultName: String,
        description: String?,
        enabled: Boolean,
        i18n: Map<String, DictTypeI18nText>,
    ): DictTypeRecord

    fun updateType(
        dictCode: String,
        defaultName: String,
        description: String?,
        enabled: Boolean,
        i18n: Map<String, DictTypeI18nText>,
        expectedVersion: Long?,
    ): DictTypeRecord

    fun createItem(
        dictCode: String,
        itemCode: String,
        defaultLabel: String,
        sortOrder: Int,
        tagColor: String?,
        extra: Map<String, Any?>?,
        enabled: Boolean,
        i18n: Map<String, String>,
    ): PlatformDictItemRecord

    fun updateItem(
        dictCode: String,
        itemCode: String,
        defaultLabel: String,
        sortOrder: Int,
        tagColor: String?,
        extra: Map<String, Any?>?,
        enabled: Boolean,
        i18n: Map<String, String>,
        expectedVersion: Long?,
    ): PlatformDictItemRecord
}

/** 租户库读写端口（仅操作 t_dict_* 表，独立事务）。 */
interface TenantDictionaryStore {
    fun listAllOverrides(tenantId: Long): Map<String, List<TenantDictItemOverrideRecord>>
    fun listOverrides(tenantId: Long, dictCode: String): List<TenantDictItemOverrideRecord>
    fun findOverride(tenantId: Long, dictCode: String, itemCode: String): TenantDictItemOverrideRecord?
    fun upsertOverride(
        tenantId: Long,
        dictCode: String,
        itemCode: String,
        defaultLabel: String?,
        sortOrder: Int?,
        tagColor: String?,
        extra: Map<String, Any?>?,
        enabled: Boolean?,
        i18n: Map<String, String>,
    ): TenantDictItemOverrideRecord

    fun deleteOverride(tenantId: Long, dictCode: String, itemCode: String): Boolean

    fun createCustomItem(
        tenantId: Long,
        dictCode: String,
        itemCode: String,
        defaultLabel: String,
        sortOrder: Int,
        tagColor: String?,
        extra: Map<String, Any?>?,
        enabled: Boolean,
        i18n: Map<String, String>,
    ): TenantDictItemOverrideRecord

    fun updateCustomItem(
        tenantId: Long,
        dictCode: String,
        itemCode: String,
        defaultLabel: String,
        sortOrder: Int,
        tagColor: String?,
        extra: Map<String, Any?>?,
        enabled: Boolean,
        i18n: Map<String, String>,
        expectedVersion: Long?,
    ): TenantDictItemOverrideRecord
}

/** 快照缓存端口：按 (tenantId?, locale) 缓存解析后的全量快照。 */
interface DictionarySnapshotCache {
    fun get(tenantId: Long?, locale: String): Map<String, List<ResolvedDictItem>>?
    fun put(tenantId: Long?, locale: String, snapshot: Map<String, List<ResolvedDictItem>>)
    fun evictTenant(tenantId: Long)
    fun evictAll()
}
