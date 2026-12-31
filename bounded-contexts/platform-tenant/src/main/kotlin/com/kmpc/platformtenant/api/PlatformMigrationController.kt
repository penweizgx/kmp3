package com.kmpc.platformtenant.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.platform.persistence.database.BatchTenantMigrationResult
import com.kmpc.platform.persistence.database.DatabaseMigrationStatus
import com.kmpc.platform.persistence.database.MigrationExecutionResult
import com.kmpc.platformtenant.application.PlatformMigrationService
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** 迁移状态汇总计数。 */
data class MigrationOverviewSummary(
    val totalDatabases: Int,
    val pendingDatabases: Int,
    val failedDatabases: Int,
    val unreachableDatabases: Int,
)

/** 平台库 + 全部存量租户库的迁移巡检总览。 */
data class MigrationOverviewResponse(
    val platform: DatabaseMigrationStatus,
    val tenants: List<DatabaseMigrationStatus>,
    val summary: MigrationOverviewSummary,
)

/**
 * 平台级多库 Flyway 迁移巡检与运维触发接口（不带 `X-Tenant-Id`，仅 GET/POST）。
 *
 * 所有端点均同时要求 `@PreAuthorize` 既有平台权限码与 `principal.platformAdmin == true`（纵深防御）。
 */
@RestController
@RequestMapping("/api/platform/migrations")
open class PlatformMigrationController(
    private val migrationService: PlatformMigrationService,
) {
    /** 巡检平台库及全部存量活跃租户库的迁移版本状态。 */
    @GetMapping("/status")
    @PreAuthorize("hasAuthority('platform:tenant:list')")
    open fun status(
        @AuthenticationPrincipal principal: AccountPrincipal?,
    ): ApiResponse<MigrationOverviewResponse> {
        requirePlatformAdmin(principal)
        val platformStatus = migrationService.inspectPlatform()
        val tenantStatuses = migrationService.inspectAllTenants()
        val all = listOf(platformStatus) + tenantStatuses
        val summary = MigrationOverviewSummary(
            totalDatabases = all.size,
            pendingDatabases = all.count { it.reachable && it.pendingCount > 0 },
            failedDatabases = all.count { it.reachable && it.failedCount > 0 },
            unreachableDatabases = all.count { !it.reachable },
        )
        return ApiResponse.ok(
            MigrationOverviewResponse(
                platform = platformStatus,
                tenants = tenantStatuses,
                summary = summary,
            ),
        )
    }

    /** 巡检单个租户库的迁移历史明细。 */
    @GetMapping("/tenants/{tenantId}")
    @PreAuthorize("hasAuthority('platform:tenant:list')")
    open fun tenantStatus(
        @AuthenticationPrincipal principal: AccountPrincipal?,
        @PathVariable tenantId: Long,
    ): ApiResponse<DatabaseMigrationStatus> {
        requirePlatformAdmin(principal)
        return ApiResponse.ok(migrationService.inspectTenant(tenantId))
    }

    /** 按需触发平台库 Flyway 迁移。 */
    @PostMapping("/platform/migrate")
    @PreAuthorize("hasAuthority('platform:onboarding:create')")
    open fun migratePlatform(
        @AuthenticationPrincipal principal: AccountPrincipal?,
    ): ApiResponse<MigrationExecutionResult> {
        requirePlatformAdmin(principal)
        return ApiResponse.ok(migrationService.migratePlatform())
    }

    /** 按需触发单个租户库 Flyway 迁移。 */
    @PostMapping("/tenants/{tenantId}/migrate")
    @PreAuthorize("hasAuthority('platform:onboarding:create')")
    open fun migrateTenant(
        @AuthenticationPrincipal principal: AccountPrincipal?,
        @PathVariable tenantId: Long,
    ): ApiResponse<MigrationExecutionResult> {
        requirePlatformAdmin(principal)
        return ApiResponse.ok(migrationService.migrateTenant(tenantId))
    }

    /** 按需批量迁移全部活跃租户库（单库失败不中断其他租户）。 */
    @PostMapping("/tenants/migrate-all")
    @PreAuthorize("hasAuthority('platform:onboarding:create')")
    open fun migrateAllTenants(
        @AuthenticationPrincipal principal: AccountPrincipal?,
    ): ApiResponse<BatchTenantMigrationResult> {
        requirePlatformAdmin(principal)
        return ApiResponse.ok(migrationService.migrateAllTenants())
    }

    private fun requirePlatformAdmin(principal: AccountPrincipal?) {
        if (principal?.platformAdmin != true) {
            throw BizException(ErrorCode.ACCESS_DENIED)
        }
    }
}
