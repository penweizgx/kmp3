package com.kmpc.platformtenant.application

import com.kmpc.platform.persistence.database.BatchTenantMigrationResult
import com.kmpc.platform.persistence.database.DatabaseMigrationService
import com.kmpc.platform.persistence.database.DatabaseMigrationStatus
import com.kmpc.platform.persistence.database.MigrationExecutionResult
import com.kmpc.platform.persistence.database.TenantDatabaseLocation
import com.kmpc.platform.persistence.database.TenantMigrationTarget

/** 租户目标数据库定位只读端口（由 infrastructure 的 `DatabaseTenantRegistry` 实现）。 */
interface TenantDatabaseDirectoryPort {
    fun resolve(tenantId: Long): TenantDatabaseLocation?
    fun findAllActiveLocations(): List<TenantMigrationTarget>
}

/** 平台多库 Flyway 迁移巡检与触发应用服务（隔离 api 层与 infrastructure 层）。 */
open class PlatformMigrationService(
    private val migrations: DatabaseMigrationService,
    private val directory: TenantDatabaseDirectoryPort,
) {
    open fun inspectPlatform(): DatabaseMigrationStatus = migrations.inspectPlatform()

    open fun inspectAllTenants(): List<DatabaseMigrationStatus> =
        directory.findAllActiveLocations().map { target ->
            migrations.inspectTenant(target.tenantId, target.location)
        }

    open fun inspectTenant(tenantId: Long): DatabaseMigrationStatus {
        val location = directory.resolve(tenantId) ?: throw TenantNotFoundException(tenantId)
        return migrations.inspectTenant(tenantId, location)
    }

    open fun migratePlatform(): MigrationExecutionResult = migrations.migratePlatform()

    open fun migrateTenant(tenantId: Long): MigrationExecutionResult {
        val location = directory.resolve(tenantId) ?: throw TenantNotFoundException(tenantId)
        return migrations.migrateTenant(location, tenantId)
    }

    open fun migrateAllTenants(): BatchTenantMigrationResult =
        migrations.migrateTenants(directory.findAllActiveLocations())
}
