package com.kmpc.dictionary.application

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.dictionary.domain.DictKind
import com.kmpc.dictionary.domain.DictTypeI18nText
import com.kmpc.dictionary.domain.DictTypeRecord
import com.kmpc.dictionary.domain.DictionaryRules
import com.kmpc.dictionary.domain.PlatformDictItemRecord
import com.kmpc.dictionary.domain.ResolvedDictItem
import com.kmpc.dictionary.domain.TenantDictItemSource
import com.kmpc.dictionary.domain.TenantManagedDictItem

data class DictionarySnapshotView(
    val locale: String,
    val tenantId: Long?,
    val supportedLocales: List<String>,
    val dictionaries: Map<String, List<ResolvedDictItem>>,
)

data class PlatformDictTypeSummary(
    val dictCode: String,
    val kind: DictKind,
    val defaultName: String,
    val description: String?,
    val enabled: Boolean,
    val itemCount: Int,
    val i18n: Map<String, DictTypeI18nText>,
    val version: Long,
)

data class PlatformDictDetailView(
    val dictCode: String,
    val kind: DictKind,
    val defaultName: String,
    val description: String?,
    val enabled: Boolean,
    val i18n: Map<String, DictTypeI18nText>,
    val supportedLocales: List<String>,
    val items: List<PlatformDictItemRecord>,
)

data class TenantDictTypeSummary(
    val dictCode: String,
    val kind: DictKind,
    val name: String,
    val description: String?,
    val itemCount: Int,
    val overrideCount: Int,
    val customCount: Int,
)

data class TenantDictDetailView(
    val dictCode: String,
    val kind: DictKind,
    val name: String,
    val supportedLocales: List<String>,
    val items: List<TenantManagedDictItem>,
)

/**
 * 数据字典应用服务。
 *
 * 严格遵循 ADR-0009：不在本层开启跨库事务，平台库与租户库分别由各自的 Store 在独立本地事务中读写，
 * 最后在内存中完成合并与国际化解析。
 */
class DictionaryService(
    private val platformStore: PlatformDictionaryStore,
    private val tenantStore: TenantDictionaryStore,
    private val cache: DictionarySnapshotCache,
) {

    fun getSnapshot(tenantId: Long?, acceptLanguage: String?): DictionarySnapshotView {
        val locale = DictionaryRules.resolveRequestLocale(acceptLanguage)
        val cached = cache.get(tenantId, locale)
        if (cached != null) {
            return DictionarySnapshotView(
                locale = locale,
                tenantId = tenantId,
                supportedLocales = DictionaryRules.SUPPORTED_LOCALES,
                dictionaries = cached,
            )
        }

        val types = platformStore.listTypes(enabled = true)
        val platformItemsByDict = platformStore.listAllItems()
        val tenantOverridesByDict = if (tenantId != null) {
            tenantStore.listAllOverrides(tenantId)
        } else {
            emptyMap()
        }

        val dictionaries = linkedMapOf<String, List<ResolvedDictItem>>()
        for (type in types) {
            val platformItems = platformItemsByDict[type.dictCode].orEmpty()
            val tenantOverrides = tenantOverridesByDict[type.dictCode].orEmpty()
            dictionaries[type.dictCode] = DictionaryRules.mergeForSnapshot(
                type = type,
                platformItems = platformItems,
                tenantOverrides = tenantOverrides,
                locale = locale,
            )
        }

        cache.put(tenantId, locale, dictionaries)
        return DictionarySnapshotView(
            locale = locale,
            tenantId = tenantId,
            supportedLocales = DictionaryRules.SUPPORTED_LOCALES,
            dictionaries = dictionaries,
        )
    }

    fun getSingleDictItems(tenantId: Long?, dictCode: String, acceptLanguage: String?): List<ResolvedDictItem> {
        val code = DictionaryRules.requireValidDictCode(dictCode)
        val snapshot = getSnapshot(tenantId, acceptLanguage)
        return snapshot.dictionaries[code]
            ?: throw BizException(ErrorCode.DICT_TYPE_NOT_FOUND, "字典类型不存在：$code")
    }

    // ── 平台管理 ──────────────────────────────────────────────────────────────

    fun listPlatformTypes(kind: DictKind?, keyword: String?, enabled: Boolean?): List<PlatformDictTypeSummary> {
        val types = platformStore.listTypes(kind = kind, keyword = keyword?.trim()?.takeIf { it.isNotEmpty() }, enabled = enabled)
        val counts = platformStore.countItemsByDictCode()
        return types.map {
            PlatformDictTypeSummary(
                dictCode = it.dictCode,
                kind = it.kind,
                defaultName = it.defaultName,
                description = it.description,
                enabled = it.enabled,
                itemCount = counts[it.dictCode] ?: 0,
                i18n = it.i18n,
                version = it.version,
            )
        }
    }

    fun createPlatformBusinessType(
        dictCode: String,
        defaultName: String,
        description: String?,
        i18n: Map<String, DictTypeI18nText>?,
    ): DictTypeRecord {
        val code = DictionaryRules.requireValidDictCode(dictCode)
        val name = DictionaryRules.requireNonBlankLabel(defaultName, "defaultName")
        val cleanI18n = DictionaryRules.sanitizeTypeI18nMap(i18n)
        if (platformStore.findType(code) != null) {
            throw BizException(ErrorCode.DICT_TYPE_ALREADY_EXISTS, "字典编码已存在：$code")
        }
        val created = platformStore.createType(
            dictCode = code,
            kind = DictKind.BUSINESS,
            defaultName = name,
            description = description?.trim()?.takeIf { it.isNotEmpty() },
            enabled = true,
            i18n = cleanI18n,
        )
        cache.evictAll()
        return created
    }

    fun updatePlatformType(
        dictCode: String,
        defaultName: String,
        description: String?,
        enabled: Boolean,
        i18n: Map<String, DictTypeI18nText>?,
        expectedVersion: Long?,
    ): DictTypeRecord {
        val code = DictionaryRules.requireValidDictCode(dictCode)
        val existing = platformStore.findType(code)
            ?: throw BizException(ErrorCode.DICT_TYPE_NOT_FOUND, "字典类型不存在：$code")
        if (existing.kind == DictKind.SYSTEM && !enabled) {
            throw BizException(ErrorCode.SYSTEM_DICT_READ_ONLY_STRUCTURE, "系统字典不允许停用：$code")
        }
        val name = DictionaryRules.requireNonBlankLabel(defaultName, "defaultName")
        val cleanI18n = DictionaryRules.sanitizeTypeI18nMap(i18n)
        val updated = platformStore.updateType(
            dictCode = code,
            defaultName = name,
            description = description?.trim()?.takeIf { it.isNotEmpty() },
            enabled = enabled,
            i18n = cleanI18n,
            expectedVersion = expectedVersion,
        )
        cache.evictAll()
        return updated
    }

    fun getPlatformTypeDetail(dictCode: String): PlatformDictDetailView {
        val code = DictionaryRules.requireValidDictCode(dictCode)
        val type = platformStore.findType(code)
            ?: throw BizException(ErrorCode.DICT_TYPE_NOT_FOUND, "字典类型不存在：$code")
        val items = platformStore.listItems(code)
        return PlatformDictDetailView(
            dictCode = type.dictCode,
            kind = type.kind,
            defaultName = type.defaultName,
            description = type.description,
            enabled = type.enabled,
            i18n = type.i18n,
            supportedLocales = DictionaryRules.SUPPORTED_LOCALES,
            items = items,
        )
    }

    fun createPlatformBusinessItem(
        dictCode: String,
        itemCode: String,
        defaultLabel: String,
        sortOrder: Int,
        tagColor: String?,
        extra: Map<String, Any?>?,
        enabled: Boolean,
        i18n: Map<String, String>?,
    ): PlatformDictItemRecord {
        val code = DictionaryRules.requireValidDictCode(dictCode)
        val item = DictionaryRules.requireValidItemCode(itemCode)
        val type = platformStore.findType(code)
            ?: throw BizException(ErrorCode.DICT_TYPE_NOT_FOUND, "字典类型不存在：$code")
        if (type.kind == DictKind.SYSTEM) {
            throw BizException(ErrorCode.SYSTEM_DICT_READ_ONLY_STRUCTURE, "系统字典不允许后台新增字典项：$code")
        }
        if (platformStore.findItem(code, item) != null) {
            throw BizException(ErrorCode.DICT_ITEM_ALREADY_EXISTS, "字典项已存在：$code/$item")
        }
        val label = DictionaryRules.requireNonBlankLabel(defaultLabel)
        val cleanI18n = DictionaryRules.sanitizeI18nMap(i18n)
        val created = platformStore.createItem(
            dictCode = code,
            itemCode = item,
            defaultLabel = label,
            sortOrder = sortOrder,
            tagColor = tagColor?.trim()?.takeIf { it.isNotEmpty() },
            extra = extra,
            enabled = enabled,
            i18n = cleanI18n,
        )
        cache.evictAll()
        return created
    }

    fun updatePlatformItem(
        dictCode: String,
        itemCode: String,
        defaultLabel: String,
        sortOrder: Int,
        tagColor: String?,
        extra: Map<String, Any?>?,
        enabled: Boolean,
        i18n: Map<String, String>?,
        expectedVersion: Long?,
    ): PlatformDictItemRecord {
        val code = DictionaryRules.requireValidDictCode(dictCode)
        val item = DictionaryRules.requireValidItemCode(itemCode)
        val type = platformStore.findType(code)
            ?: throw BizException(ErrorCode.DICT_TYPE_NOT_FOUND, "字典类型不存在：$code")
        platformStore.findItem(code, item)
            ?: throw BizException(ErrorCode.DICT_ITEM_NOT_FOUND, "字典项不存在：$code/$item")
        if (type.kind == DictKind.SYSTEM && !enabled) {
            throw BizException(ErrorCode.SYSTEM_DICT_READ_ONLY_STRUCTURE, "系统字典项不允许停用：$code/$item")
        }
        val label = DictionaryRules.requireNonBlankLabel(defaultLabel)
        val cleanI18n = DictionaryRules.sanitizeI18nMap(i18n)
        val updated = platformStore.updateItem(
            dictCode = code,
            itemCode = item,
            defaultLabel = label,
            sortOrder = sortOrder,
            tagColor = tagColor?.trim()?.takeIf { it.isNotEmpty() },
            extra = extra,
            enabled = enabled,
            i18n = cleanI18n,
            expectedVersion = expectedVersion,
        )
        cache.evictAll()
        return updated
    }

    // ── 租户管理 ──────────────────────────────────────────────────────────────

    fun listTenantTypes(tenantId: Long, acceptLanguage: String?): List<TenantDictTypeSummary> {
        val locale = DictionaryRules.resolveRequestLocale(acceptLanguage)
        val types = platformStore.listTypes(enabled = true)
        val platformCounts = platformStore.countItemsByDictCode()
        val overridesByDict = tenantStore.listAllOverrides(tenantId)
        return types.map { type ->
            val ovs = overridesByDict[type.dictCode].orEmpty()
            val overrideCount = ovs.count { it.source == TenantDictItemSource.OVERRIDE }
            val customCount = if (type.kind == DictKind.BUSINESS) {
                ovs.count { it.source == TenantDictItemSource.CUSTOM }
            } else {
                0
            }
            TenantDictTypeSummary(
                dictCode = type.dictCode,
                kind = type.kind,
                name = DictionaryRules.resolveTypeName(type, locale),
                description = type.description,
                itemCount = (platformCounts[type.dictCode] ?: 0) + customCount,
                overrideCount = overrideCount,
                customCount = customCount,
            )
        }
    }

    fun getTenantTypeDetail(tenantId: Long, dictCode: String, acceptLanguage: String?): TenantDictDetailView {
        val code = DictionaryRules.requireValidDictCode(dictCode)
        val locale = DictionaryRules.resolveRequestLocale(acceptLanguage)
        val type = platformStore.findType(code)?.takeIf { it.enabled }
            ?: throw BizException(ErrorCode.DICT_TYPE_NOT_FOUND, "字典类型不存在：$code")
        val platformItems = platformStore.listItems(code)
        val overrides = tenantStore.listOverrides(tenantId, code)
        val merged = DictionaryRules.mergeForTenantManagement(type, platformItems, overrides)
        return TenantDictDetailView(
            dictCode = type.dictCode,
            kind = type.kind,
            name = DictionaryRules.resolveTypeName(type, locale),
            supportedLocales = DictionaryRules.SUPPORTED_LOCALES,
            items = merged,
        )
    }

    fun overrideTenantItem(
        tenantId: Long,
        dictCode: String,
        itemCode: String,
        defaultLabel: String?,
        sortOrder: Int?,
        tagColor: String?,
        extra: Map<String, Any?>?,
        enabled: Boolean?,
        i18n: Map<String, String>?,
    ) {
        val code = DictionaryRules.requireValidDictCode(dictCode)
        val item = DictionaryRules.requireValidItemCode(itemCode)
        val type = platformStore.findType(code)?.takeIf { it.enabled }
            ?: throw BizException(ErrorCode.DICT_TYPE_NOT_FOUND, "字典类型不存在：$code")
        platformStore.findItem(code, item)
            ?: throw BizException(ErrorCode.DICT_ITEM_NOT_FOUND, "平台基线字典项不存在：$code/$item")
        if (type.kind == DictKind.SYSTEM && enabled == false) {
            throw BizException(ErrorCode.SYSTEM_DICT_READ_ONLY_STRUCTURE, "系统字典项不允许租户停用：$code/$item")
        }
        val cleanDefault = defaultLabel?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanDefault != null && cleanDefault.length > 128) {
            throw BizException(ErrorCode.PARAM_INVALID, "defaultLabel 长度不能超过 128")
        }
        val cleanI18n = DictionaryRules.sanitizeI18nMap(i18n)
        tenantStore.upsertOverride(
            tenantId = tenantId,
            dictCode = code,
            itemCode = item,
            defaultLabel = cleanDefault,
            sortOrder = sortOrder,
            tagColor = tagColor?.trim()?.takeIf { it.isNotEmpty() },
            extra = extra,
            enabled = if (type.kind == DictKind.SYSTEM) null else enabled,
            i18n = cleanI18n,
        )
        cache.evictTenant(tenantId)
    }

    fun restoreTenantOverride(tenantId: Long, dictCode: String, itemCode: String) {
        val code = DictionaryRules.requireValidDictCode(dictCode)
        val item = DictionaryRules.requireValidItemCode(itemCode)
        platformStore.findType(code)
            ?: throw BizException(ErrorCode.DICT_TYPE_NOT_FOUND, "字典类型不存在：$code")
        val existing = tenantStore.findOverride(tenantId, code, item)
        if (existing != null && existing.source == TenantDictItemSource.OVERRIDE) {
            tenantStore.deleteOverride(tenantId, code, item)
            cache.evictTenant(tenantId)
        }
    }

    fun createTenantCustomItem(
        tenantId: Long,
        dictCode: String,
        itemCode: String,
        defaultLabel: String,
        sortOrder: Int,
        tagColor: String?,
        extra: Map<String, Any?>?,
        enabled: Boolean,
        i18n: Map<String, String>?,
    ) {
        val code = DictionaryRules.requireValidDictCode(dictCode)
        val item = DictionaryRules.requireValidItemCode(itemCode)
        val type = platformStore.findType(code)?.takeIf { it.enabled }
            ?: throw BizException(ErrorCode.DICT_TYPE_NOT_FOUND, "字典类型不存在：$code")
        if (type.kind != DictKind.BUSINESS) {
            throw BizException(ErrorCode.DICT_CUSTOM_ITEM_NOT_ALLOWED, "仅业务字典允许租户新增独有项：$code")
        }
        if (platformStore.findItem(code, item) != null || tenantStore.findOverride(tenantId, code, item) != null) {
            throw BizException(ErrorCode.DICT_ITEM_ALREADY_EXISTS, "字典项编码已存在：$code/$item")
        }
        val label = DictionaryRules.requireNonBlankLabel(defaultLabel)
        val cleanI18n = DictionaryRules.sanitizeI18nMap(i18n)
        tenantStore.createCustomItem(
            tenantId = tenantId,
            dictCode = code,
            itemCode = item,
            defaultLabel = label,
            sortOrder = sortOrder,
            tagColor = tagColor?.trim()?.takeIf { it.isNotEmpty() },
            extra = extra,
            enabled = enabled,
            i18n = cleanI18n,
        )
        cache.evictTenant(tenantId)
    }

    fun updateTenantCustomItem(
        tenantId: Long,
        dictCode: String,
        itemCode: String,
        defaultLabel: String,
        sortOrder: Int,
        tagColor: String?,
        extra: Map<String, Any?>?,
        enabled: Boolean,
        i18n: Map<String, String>?,
        expectedVersion: Long?,
    ) {
        val code = DictionaryRules.requireValidDictCode(dictCode)
        val item = DictionaryRules.requireValidItemCode(itemCode)
        val type = platformStore.findType(code)?.takeIf { it.enabled }
            ?: throw BizException(ErrorCode.DICT_TYPE_NOT_FOUND, "字典类型不存在：$code")
        if (type.kind != DictKind.BUSINESS) {
            throw BizException(ErrorCode.DICT_CUSTOM_ITEM_NOT_ALLOWED, "仅业务字典支持租户独有项：$code")
        }
        val existing = tenantStore.findOverride(tenantId, code, item)
        if (existing == null || existing.source != TenantDictItemSource.CUSTOM) {
            throw BizException(ErrorCode.DICT_ITEM_NOT_FOUND, "租户独有字典项不存在：$code/$item")
        }
        val label = DictionaryRules.requireNonBlankLabel(defaultLabel)
        val cleanI18n = DictionaryRules.sanitizeI18nMap(i18n)
        tenantStore.updateCustomItem(
            tenantId = tenantId,
            dictCode = code,
            itemCode = item,
            defaultLabel = label,
            sortOrder = sortOrder,
            tagColor = tagColor?.trim()?.takeIf { it.isNotEmpty() },
            extra = extra,
            enabled = enabled,
            i18n = cleanI18n,
            expectedVersion = expectedVersion,
        )
        cache.evictTenant(tenantId)
    }
}
