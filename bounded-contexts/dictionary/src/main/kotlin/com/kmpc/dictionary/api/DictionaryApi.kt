package com.kmpc.dictionary.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.dictionary.application.DictionaryService
import com.kmpc.dictionary.application.DictionarySnapshotView
import com.kmpc.dictionary.application.PlatformDictDetailView
import com.kmpc.dictionary.application.PlatformDictTypeSummary
import com.kmpc.dictionary.application.TenantDictDetailView
import com.kmpc.dictionary.application.TenantDictTypeSummary
import com.kmpc.dictionary.domain.DictKind
import com.kmpc.dictionary.domain.DictTypeI18nText
import com.kmpc.dictionary.domain.DictTypeRecord
import com.kmpc.dictionary.domain.PlatformDictItemRecord
import com.kmpc.dictionary.domain.ResolvedDictItem
import com.kmpc.platform.persistence.tenant.TenantContext
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.context.annotation.Import
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@AutoConfiguration(afterName = ["com.kmpc.dictionary.infrastructure.autoconfigure.DictionaryAutoConfiguration"])
@ConditionalOnBean(DictionaryService::class)
@Import(
    DictionarySnapshotController::class,
    PlatformDictionaryController::class,
    TenantDictionaryController::class,
)
class DictionaryApiAutoConfiguration

// ── DTOs ──────────────────────────────────────────────────────────────────────

data class CreatePlatformDictTypeRequest(
    val dictCode: String,
    val defaultName: String,
    val description: String? = null,
    val i18n: Map<String, DictTypeI18nText>? = null,
)

data class UpdatePlatformDictTypeRequest(
    val defaultName: String,
    val description: String? = null,
    val enabled: Boolean = true,
    val i18n: Map<String, DictTypeI18nText>? = null,
    val version: Long? = null,
)

data class CreatePlatformDictItemRequest(
    val itemCode: String,
    val defaultLabel: String,
    val sortOrder: Int = 0,
    val tagColor: String? = null,
    val extra: Map<String, Any?>? = null,
    val enabled: Boolean = true,
    val i18n: Map<String, String>? = null,
)

data class UpdatePlatformDictItemRequest(
    val defaultLabel: String,
    val sortOrder: Int = 0,
    val tagColor: String? = null,
    val extra: Map<String, Any?>? = null,
    val enabled: Boolean = true,
    val i18n: Map<String, String>? = null,
    val version: Long? = null,
)

data class OverrideTenantDictItemRequest(
    val defaultLabel: String? = null,
    val sortOrder: Int? = null,
    val tagColor: String? = null,
    val extra: Map<String, Any?>? = null,
    val enabled: Boolean? = null,
    val i18n: Map<String, String>? = null,
)

data class CreateTenantCustomItemRequest(
    val itemCode: String,
    val defaultLabel: String,
    val sortOrder: Int = 0,
    val tagColor: String? = null,
    val extra: Map<String, Any?>? = null,
    val enabled: Boolean = true,
    val i18n: Map<String, String>? = null,
)

data class UpdateTenantCustomItemRequest(
    val defaultLabel: String,
    val sortOrder: Int = 0,
    val tagColor: String? = null,
    val extra: Map<String, Any?>? = null,
    val enabled: Boolean = true,
    val i18n: Map<String, String>? = null,
    val version: Long? = null,
)

// ── D1 ~ D2: 业务快照读控制器（已登录可读，X-Tenant-Id 可选）────────────────────

@RestController
class DictionarySnapshotController(
    private val service: DictionaryService,
) {
    @GetMapping("/api/dictionaries/snapshot")
    fun getSnapshot(
        @RequestHeader(name = "Accept-Language", required = false) acceptLanguage: String?,
    ): ApiResponse<DictionarySnapshotView> {
        val tenantId = TenantContext.current()
        return ApiResponse.ok(service.getSnapshot(tenantId, acceptLanguage))
    }

    @GetMapping("/api/dictionaries/{dictCode}/items")
    fun getSingleItems(
        @PathVariable dictCode: String,
        @RequestHeader(name = "Accept-Language", required = false) acceptLanguage: String?,
    ): ApiResponse<List<ResolvedDictItem>> {
        val tenantId = TenantContext.current()
        return ApiResponse.ok(service.getSingleDictItems(tenantId, dictCode, acceptLanguage))
    }
}

// ── D3 ~ D8: 平台字典基线管理控制器（免 X-Tenant-Id）───────────────────────────

@RestController
class PlatformDictionaryController(
    private val service: DictionaryService,
) {
    @GetMapping("/api/platform/dictionaries")
    @PreAuthorize("hasAuthority('platform:dict:read')")
    fun listTypes(
        @RequestParam(required = false) kind: DictKind?,
        @RequestParam(required = false) keyword: String?,
        @RequestParam(required = false) enabled: Boolean?,
    ): ApiResponse<List<PlatformDictTypeSummary>> =
        ApiResponse.ok(service.listPlatformTypes(kind, keyword, enabled))

    @PostMapping("/api/platform/dictionaries")
    @PreAuthorize("hasAuthority('platform:dict:manage')")
    fun createType(
        @RequestBody request: CreatePlatformDictTypeRequest,
    ): ApiResponse<DictTypeRecord> =
        ApiResponse.ok(
            service.createPlatformBusinessType(
                dictCode = request.dictCode,
                defaultName = request.defaultName,
                description = request.description,
                i18n = request.i18n,
            ),
        )

    @PostMapping("/api/platform/dictionaries/{dictCode}/update")
    @PreAuthorize("hasAuthority('platform:dict:manage')")
    fun updateType(
        @PathVariable dictCode: String,
        @RequestBody request: UpdatePlatformDictTypeRequest,
    ): ApiResponse<DictTypeRecord> =
        ApiResponse.ok(
            service.updatePlatformType(
                dictCode = dictCode,
                defaultName = request.defaultName,
                description = request.description,
                enabled = request.enabled,
                i18n = request.i18n,
                expectedVersion = request.version,
            ),
        )

    @GetMapping("/api/platform/dictionaries/{dictCode}/items")
    @PreAuthorize("hasAuthority('platform:dict:read')")
    fun getTypeDetail(
        @PathVariable dictCode: String,
    ): ApiResponse<PlatformDictDetailView> =
        ApiResponse.ok(service.getPlatformTypeDetail(dictCode))

    @PostMapping("/api/platform/dictionaries/{dictCode}/items")
    @PreAuthorize("hasAuthority('platform:dict:manage')")
    fun createItem(
        @PathVariable dictCode: String,
        @RequestBody request: CreatePlatformDictItemRequest,
    ): ApiResponse<PlatformDictItemRecord> =
        ApiResponse.ok(
            service.createPlatformBusinessItem(
                dictCode = dictCode,
                itemCode = request.itemCode,
                defaultLabel = request.defaultLabel,
                sortOrder = request.sortOrder,
                tagColor = request.tagColor,
                extra = request.extra,
                enabled = request.enabled,
                i18n = request.i18n,
            ),
        )

    @PostMapping("/api/platform/dictionaries/{dictCode}/items/{itemCode}/update")
    @PreAuthorize("hasAuthority('platform:dict:manage')")
    fun updateItem(
        @PathVariable dictCode: String,
        @PathVariable itemCode: String,
        @RequestBody request: UpdatePlatformDictItemRequest,
    ): ApiResponse<PlatformDictItemRecord> =
        ApiResponse.ok(
            service.updatePlatformItem(
                dictCode = dictCode,
                itemCode = itemCode,
                defaultLabel = request.defaultLabel,
                sortOrder = request.sortOrder,
                tagColor = request.tagColor,
                extra = request.extra,
                enabled = request.enabled,
                i18n = request.i18n,
                expectedVersion = request.version,
            ),
        )
}

// ── D9 ~ D14: 租户字典配置控制器（必带 X-Tenant-Id）────────────────────────────

@RestController
class TenantDictionaryController(
    private val service: DictionaryService,
) {
    private fun requireTenantId(): Long =
        TenantContext.current() ?: throw BizException(ErrorCode.TENANT_CONTEXT_MISSING)

    @GetMapping("/api/dictionaries/tenant")
    @PreAuthorize("hasAuthority('tenant:dict:read')")
    fun listTypes(
        @RequestHeader(name = "Accept-Language", required = false) acceptLanguage: String?,
    ): ApiResponse<List<TenantDictTypeSummary>> =
        ApiResponse.ok(service.listTenantTypes(requireTenantId(), acceptLanguage))

    @GetMapping("/api/dictionaries/tenant/{dictCode}/items")
    @PreAuthorize("hasAuthority('tenant:dict:read')")
    fun getTypeDetail(
        @PathVariable dictCode: String,
        @RequestHeader(name = "Accept-Language", required = false) acceptLanguage: String?,
    ): ApiResponse<TenantDictDetailView> =
        ApiResponse.ok(service.getTenantTypeDetail(requireTenantId(), dictCode, acceptLanguage))

    @PostMapping("/api/dictionaries/tenant/{dictCode}/items/{itemCode}/override")
    @PreAuthorize("hasAuthority('tenant:dict:manage')")
    fun overrideItem(
        @PathVariable dictCode: String,
        @PathVariable itemCode: String,
        @RequestBody request: OverrideTenantDictItemRequest,
    ): ApiResponse<Unit> {
        service.overrideTenantItem(
            tenantId = requireTenantId(),
            dictCode = dictCode,
            itemCode = itemCode,
            defaultLabel = request.defaultLabel,
            sortOrder = request.sortOrder,
            tagColor = request.tagColor,
            extra = request.extra,
            enabled = request.enabled,
            i18n = request.i18n,
        )
        return ApiResponse.ok(Unit)
    }

    @PostMapping("/api/dictionaries/tenant/{dictCode}/items/{itemCode}/override/restore")
    @PreAuthorize("hasAuthority('tenant:dict:manage')")
    fun restoreOverride(
        @PathVariable dictCode: String,
        @PathVariable itemCode: String,
    ): ApiResponse<Unit> {
        service.restoreTenantOverride(requireTenantId(), dictCode, itemCode)
        return ApiResponse.ok(Unit)
    }

    @PostMapping("/api/dictionaries/tenant/{dictCode}/items/custom")
    @PreAuthorize("hasAuthority('tenant:dict:manage')")
    fun createCustomItem(
        @PathVariable dictCode: String,
        @RequestBody request: CreateTenantCustomItemRequest,
    ): ApiResponse<Unit> {
        service.createTenantCustomItem(
            tenantId = requireTenantId(),
            dictCode = dictCode,
            itemCode = request.itemCode,
            defaultLabel = request.defaultLabel,
            sortOrder = request.sortOrder,
            tagColor = request.tagColor,
            extra = request.extra,
            enabled = request.enabled,
            i18n = request.i18n,
        )
        return ApiResponse.ok(Unit)
    }

    @PostMapping("/api/dictionaries/tenant/{dictCode}/items/custom/{itemCode}/update")
    @PreAuthorize("hasAuthority('tenant:dict:manage')")
    fun updateCustomItem(
        @PathVariable dictCode: String,
        @PathVariable itemCode: String,
        @RequestBody request: UpdateTenantCustomItemRequest,
    ): ApiResponse<Unit> {
        service.updateTenantCustomItem(
            tenantId = requireTenantId(),
            dictCode = dictCode,
            itemCode = itemCode,
            defaultLabel = request.defaultLabel,
            sortOrder = request.sortOrder,
            tagColor = request.tagColor,
            extra = request.extra,
            enabled = request.enabled,
            i18n = request.i18n,
            expectedVersion = request.version,
        )
        return ApiResponse.ok(Unit)
    }
}
