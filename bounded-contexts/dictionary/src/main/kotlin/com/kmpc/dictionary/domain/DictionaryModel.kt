package com.kmpc.dictionary.domain

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import java.time.Instant

/** 字典分类：系统锁定枚举 vs 业务可配置。 */
enum class DictKind {
    SYSTEM,
    BUSINESS,
}

/** 租户字典项来源。 */
enum class TenantDictItemSource {
    PLATFORM,
    OVERRIDE,
    CUSTOM,
}

data class DictTypeI18nText(
    val name: String,
    val description: String? = null,
)

data class DictTypeRecord(
    val id: Long,
    val dictCode: String,
    val kind: DictKind,
    val defaultName: String,
    val description: String?,
    val enabled: Boolean,
    val version: Long,
    val i18n: Map<String, DictTypeI18nText>,
    val createdAt: Instant,
    val updatedAt: Instant,
)

data class PlatformDictItemRecord(
    val id: Long,
    val dictCode: String,
    val itemCode: String,
    val defaultLabel: String,
    val sortOrder: Int,
    val tagColor: String?,
    val extra: Map<String, Any?>?,
    val enabled: Boolean,
    val version: Long,
    val i18n: Map<String, String>,
    val createdAt: Instant,
    val updatedAt: Instant,
)

data class TenantDictItemOverrideRecord(
    val id: Long,
    val tenantId: Long,
    val dictCode: String,
    val itemCode: String,
    val source: TenantDictItemSource,
    val defaultLabel: String?,
    val sortOrder: Int?,
    val tagColor: String?,
    val extra: Map<String, Any?>?,
    val enabled: Boolean?,
    val version: Long,
    val i18n: Map<String, String>,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** 解析后的单语言字典项（面向业务快照）。 */
data class ResolvedDictItem(
    val code: String,
    val label: String,
    val sortOrder: Int,
    val enabled: Boolean,
    val tagColor: String?,
    val extra: Map<String, Any?>?,
)

/** 租户管理视角的合并项（含来源与基线/覆写明细）。 */
data class TenantManagedDictItem(
    val itemCode: String,
    val source: TenantDictItemSource,
    val effective: EffectiveDictItemValues,
    val platformBaseline: EffectiveDictItemValues?,
    val override: TenantOverrideValues?,
)

data class EffectiveDictItemValues(
    val defaultLabel: String,
    val i18n: Map<String, String>,
    val sortOrder: Int,
    val tagColor: String?,
    val extra: Map<String, Any?>?,
    val enabled: Boolean,
)

data class TenantOverrideValues(
    val defaultLabel: String?,
    val i18n: Map<String, String>,
    val sortOrder: Int?,
    val tagColor: String?,
    val extra: Map<String, Any?>?,
    val enabled: Boolean?,
    val version: Long,
)

/** 纯领域规则：编码校验、语言规范化、租户覆写合并与国际化回退。 */
object DictionaryRules {
    const val DEFAULT_LOCALE = "zh-CN"
    val SUPPORTED_LOCALES: List<String> = listOf("zh-CN", "en-US", "ja-JP")

    private val DICT_CODE_REGEX = Regex("^[a-z][a-z0-9_]{1,63}$")
    private val ITEM_CODE_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9_\\-]{0,63}$")
    private val LOCALE_REGEX = Regex("^[a-z]{2,3}(-[A-Z][a-z]{3})?(-([A-Z]{2}|[0-9]{3}))?$")

    fun requireValidDictCode(code: String): String {
        val trimmed = code.trim()
        if (!DICT_CODE_REGEX.matches(trimmed)) {
            throw BizException(ErrorCode.PARAM_INVALID, "字典编码必须为小写字母开头的下划线命名（2~64 位）：$code")
        }
        return trimmed
    }

    fun requireValidItemCode(code: String): String {
        val trimmed = code.trim()
        if (!ITEM_CODE_REGEX.matches(trimmed)) {
            throw BizException(ErrorCode.PARAM_INVALID, "字典项编码格式不合法（1~64 位字母/数字/下划线/短横线）：$code")
        }
        return trimmed
    }

    fun requireValidLocale(locale: String): String {
        val normalized = normalizeLocaleTag(locale)
        if (!LOCALE_REGEX.matches(normalized)) {
            throw BizException(ErrorCode.DICT_LOCALE_INVALID, "语言标识格式不合法：$locale")
        }
        return normalized
    }

    fun requireNonBlankLabel(label: String?, fieldName: String = "defaultLabel"): String {
        val trimmed = label?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > 128) {
            throw BizException(ErrorCode.PARAM_INVALID, "$fieldName 不能为空且长度不超过 128")
        }
        return trimmed
    }

    fun sanitizeI18nMap(raw: Map<String, String>?): Map<String, String> {
        if (raw.isNullOrEmpty()) return emptyMap()
        val result = linkedMapOf<String, String>()
        raw.forEach { (locale, value) ->
            val normalizedLocale = requireValidLocale(locale)
            val trimmed = value.trim()
            if (trimmed.isNotEmpty()) {
                if (trimmed.length > 128) {
                    throw BizException(ErrorCode.PARAM_INVALID, "翻译文本长度不能超过 128（$normalizedLocale）")
                }
                result[normalizedLocale] = trimmed
            }
        }
        return result
    }

    fun sanitizeTypeI18nMap(raw: Map<String, DictTypeI18nText>?): Map<String, DictTypeI18nText> {
        if (raw.isNullOrEmpty()) return emptyMap()
        val result = linkedMapOf<String, DictTypeI18nText>()
        raw.forEach { (locale, value) ->
            val normalizedLocale = requireValidLocale(locale)
            val name = value.name.trim()
            if (name.isNotEmpty()) {
                if (name.length > 128) {
                    throw BizException(ErrorCode.PARAM_INVALID, "字典名称长度不能超过 128（$normalizedLocale）")
                }
                result[normalizedLocale] = DictTypeI18nText(
                    name = name,
                    description = value.description?.trim()?.takeIf { it.isNotEmpty() },
                )
            }
        }
        return result
    }

    /**
     * 解析 HTTP `Accept-Language` 请求头为标准 BCP 47 语种。
     * 示例：`ja-JP,ja;q=0.9,en-US;q=0.8` -> `ja-JP`；`en` -> `en-US`；空 -> `zh-CN`。
     */
    fun resolveRequestLocale(acceptLanguage: String?): String {
        if (acceptLanguage.isNullOrBlank()) return DEFAULT_LOCALE
        val primary = acceptLanguage
            .split(",")
            .mapNotNull { part ->
                val token = part.substringBefore(";").trim()
                token.takeIf { it.isNotEmpty() && it != "*" }
            }
            .firstOrNull() ?: return DEFAULT_LOCALE

        val normalized = normalizeLocaleTag(primary)
        if (LOCALE_REGEX.matches(normalized)) {
            return when (normalized.lowercase()) {
                "zh", "zh-hans" -> "zh-CN"
                "en" -> "en-US"
                "ja" -> "ja-JP"
                else -> normalized
            }
        }
        return DEFAULT_LOCALE
    }

    private fun normalizeLocaleTag(raw: String): String {
        val parts = raw.trim().replace("_", "-").split("-").filter { it.isNotEmpty() }
        if (parts.isEmpty()) return ""
        return parts.mapIndexed { index, part ->
            when {
                index == 0 -> part.lowercase()
                part.length == 4 -> part.lowercase().replaceFirstChar { it.uppercaseChar() }
                part.length == 2 -> part.uppercase()
                else -> part
            }
        }.joinToString("-")
    }

    /**
     * 运行时合并平台基线与租户覆写/扩展，并按语种回退链生成最终展示文案。
     * 回退链：租户当前语种 -> 平台当前语种 -> 租户 defaultLabel -> 平台 zh-CN -> 平台 defaultLabel -> 原始 code。
     */
    fun mergeForSnapshot(
        type: DictTypeRecord,
        platformItems: List<PlatformDictItemRecord>,
        tenantOverrides: List<TenantDictItemOverrideRecord>,
        locale: String,
    ): List<ResolvedDictItem> {
        val overrideByCode = tenantOverrides.associateBy { it.itemCode }
        val merged = mutableListOf<ResolvedDictItem>()

        for (platform in platformItems) {
            val ov = overrideByCode[platform.itemCode]?.takeIf { it.source == TenantDictItemSource.OVERRIDE }
            val effectiveEnabled = if (type.kind == DictKind.SYSTEM) {
                true
            } else {
                ov?.enabled ?: platform.enabled
            }
            val effectiveSort = ov?.sortOrder ?: platform.sortOrder
            val effectiveColor = ov?.tagColor ?: platform.tagColor
            val effectiveExtra = ov?.extra ?: platform.extra
            val resolvedLabel = resolveLabel(
                itemCode = platform.itemCode,
                locale = locale,
                tenantI18n = ov?.i18n.orEmpty(),
                platformI18n = platform.i18n,
                tenantDefault = ov?.defaultLabel,
                platformDefault = platform.defaultLabel,
            )
            merged += ResolvedDictItem(
                code = platform.itemCode,
                label = resolvedLabel,
                sortOrder = effectiveSort,
                enabled = effectiveEnabled,
                tagColor = effectiveColor,
                extra = effectiveExtra,
            )
        }

        if (type.kind == DictKind.BUSINESS) {
            val platformCodes = platformItems.mapTo(HashSet()) { it.itemCode }
            tenantOverrides
                .filter { it.source == TenantDictItemSource.CUSTOM && it.itemCode !in platformCodes }
                .forEach { custom ->
                    val label = resolveLabel(
                        itemCode = custom.itemCode,
                        locale = locale,
                        tenantI18n = custom.i18n,
                        platformI18n = emptyMap(),
                        tenantDefault = custom.defaultLabel,
                        platformDefault = null,
                    )
                    merged += ResolvedDictItem(
                        code = custom.itemCode,
                        label = label,
                        sortOrder = custom.sortOrder ?: 0,
                        enabled = custom.enabled ?: true,
                        tagColor = custom.tagColor,
                        extra = custom.extra,
                    )
                }
        }

        return merged.sortedWith(compareBy<ResolvedDictItem> { it.sortOrder }.thenBy { it.code })
    }

    /** 租户管理页视图：合并平台基线与租户覆写/扩展，保留完整多语言与来源标记。 */
    fun mergeForTenantManagement(
        type: DictTypeRecord,
        platformItems: List<PlatformDictItemRecord>,
        tenantOverrides: List<TenantDictItemOverrideRecord>,
    ): List<TenantManagedDictItem> {
        val overrideByCode = tenantOverrides.associateBy { it.itemCode }
        val result = mutableListOf<TenantManagedDictItem>()

        for (platform in platformItems) {
            val ov = overrideByCode[platform.itemCode]?.takeIf { it.source == TenantDictItemSource.OVERRIDE }
            val baselineValues = EffectiveDictItemValues(
                defaultLabel = platform.defaultLabel,
                i18n = platform.i18n,
                sortOrder = platform.sortOrder,
                tagColor = platform.tagColor,
                extra = platform.extra,
                enabled = platform.enabled,
            )
            if (ov == null) {
                result += TenantManagedDictItem(
                    itemCode = platform.itemCode,
                    source = TenantDictItemSource.PLATFORM,
                    effective = baselineValues,
                    platformBaseline = baselineValues,
                    override = null,
                )
            } else {
                val mergedI18n = LinkedHashMap(platform.i18n).apply { putAll(ov.i18n) }
                val effective = EffectiveDictItemValues(
                    defaultLabel = ov.defaultLabel ?: platform.defaultLabel,
                    i18n = mergedI18n,
                    sortOrder = ov.sortOrder ?: platform.sortOrder,
                    tagColor = ov.tagColor ?: platform.tagColor,
                    extra = ov.extra ?: platform.extra,
                    enabled = if (type.kind == DictKind.SYSTEM) true else (ov.enabled ?: platform.enabled),
                )
                result += TenantManagedDictItem(
                    itemCode = platform.itemCode,
                    source = TenantDictItemSource.OVERRIDE,
                    effective = effective,
                    platformBaseline = baselineValues,
                    override = TenantOverrideValues(
                        defaultLabel = ov.defaultLabel,
                        i18n = ov.i18n,
                        sortOrder = ov.sortOrder,
                        tagColor = ov.tagColor,
                        extra = ov.extra,
                        enabled = ov.enabled,
                        version = ov.version,
                    ),
                )
            }
        }

        if (type.kind == DictKind.BUSINESS) {
            val platformCodes = platformItems.mapTo(HashSet()) { it.itemCode }
            tenantOverrides
                .filter { it.source == TenantDictItemSource.CUSTOM && it.itemCode !in platformCodes }
                .forEach { custom ->
                    val effective = EffectiveDictItemValues(
                        defaultLabel = custom.defaultLabel ?: custom.itemCode,
                        i18n = custom.i18n,
                        sortOrder = custom.sortOrder ?: 0,
                        tagColor = custom.tagColor,
                        extra = custom.extra,
                        enabled = custom.enabled ?: true,
                    )
                    result += TenantManagedDictItem(
                        itemCode = custom.itemCode,
                        source = TenantDictItemSource.CUSTOM,
                        effective = effective,
                        platformBaseline = null,
                        override = TenantOverrideValues(
                            defaultLabel = custom.defaultLabel,
                            i18n = custom.i18n,
                            sortOrder = custom.sortOrder,
                            tagColor = custom.tagColor,
                            extra = custom.extra,
                            enabled = custom.enabled,
                            version = custom.version,
                        ),
                    )
                }
        }

        return result.sortedWith(compareBy<TenantManagedDictItem> { it.effective.sortOrder }.thenBy { it.itemCode })
    }

    fun resolveTypeName(type: DictTypeRecord, locale: String): String {
        return lookupLocale(type.i18n, locale)?.name
            ?: type.i18n[DEFAULT_LOCALE]?.name
            ?: type.defaultName
    }

    private fun resolveLabel(
        itemCode: String,
        locale: String,
        tenantI18n: Map<String, String>,
        platformI18n: Map<String, String>,
        tenantDefault: String?,
        platformDefault: String?,
    ): String {
        return lookupLocale(tenantI18n, locale)
            ?: lookupLocale(platformI18n, locale)
            ?: tenantDefault?.takeIf { it.isNotBlank() }
            ?: platformI18n[DEFAULT_LOCALE]?.takeIf { it.isNotBlank() }
            ?: platformDefault?.takeIf { it.isNotBlank() }
            ?: itemCode
    }

    private fun <V> lookupLocale(map: Map<String, V>, locale: String): V? {
        map[locale]?.let { return it }
        val langPrefix = locale.substringBefore("-").lowercase()
        return map.entries.firstOrNull { it.key.substringBefore("-").lowercase() == langPrefix }?.value
    }
}
