package com.kmpc.platform.persistence.database

import java.time.Instant
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationInfo

/** 单条 Flyway 迁移脚本的执行状态视图。 */
data class MigrationScriptInfo(
    val version: String?,
    val description: String,
    val script: String,
    val state: String,
    val installedOn: Instant?,
    val executionTimeMs: Int?,
    val checksum: Int?,
)

/** 单个数据库（平台库或某个租户库）的迁移巡检状态。 */
data class DatabaseMigrationStatus(
    val scope: String,
    val tenantId: Long?,
    val instanceKey: String,
    val databaseName: String,
    val currentVersion: String?,
    val appliedCount: Int,
    val pendingCount: Int,
    val failedCount: Int,
    val reachable: Boolean,
    val error: String?,
    val migrations: List<MigrationScriptInfo>,
)

/** 单库迁移执行结果。 */
data class MigrationExecutionResult(
    val scope: String,
    val tenantId: Long?,
    val instanceKey: String,
    val databaseName: String,
    val migrationsExecuted: Int,
    val targetSchemaVersion: String?,
    val success: Boolean,
    val error: String?,
)

/** 批量租户迁移执行汇总结果。 */
data class BatchTenantMigrationResult(
    val total: Int,
    val succeeded: Int,
    val failed: Int,
    val results: List<MigrationExecutionResult>,
)

/** 租户迁移目标定位信息。 */
data class TenantMigrationTarget(
    val tenantId: Long,
    val location: TenantDatabaseLocation,
)

/**
 * 面向 ADR-0009 独立库架构的编程式 Flyway 多库迁移与巡检服务。
 *
 * - 平台库使用 `properties.platformLocations`（默认 `classpath:db/platform`），历史表位于平台库 `flyway_schema_history`；
 * - 每个租户库使用 `properties.tenantLocations`（默认 `classpath:db/tenant`），历史表各自位于租户库 `flyway_schema_history`；
 * - 启用 `baselineOnMigrate(true)` + `baselineVersion("0")`，让存量无历史表的旧库在首次接管时平滑补跑幂等脚本并建立版本基线。
 */
open class DatabaseMigrationService(
    private val registry: DatabaseInstanceRegistry,
    private val properties: DatabaseIsolationProperties,
) {
    /** 迁移平台库；失败时返回 `success = false` 与错误信息。 */
    open fun migratePlatform(): MigrationExecutionResult =
        executeMigration(
            scope = SCOPE_PLATFORM,
            tenantId = null,
            location = registry.platformLocation(),
            locations = properties.platformLocations,
        )

    /** 启动阶段迁移平台库；若失败直接抛出异常阻止带缺陷版本启动。 */
    open fun migratePlatformOrThrow(): MigrationExecutionResult {
        val location = registry.platformLocation()
        registry.ensureDatabaseExists(location)
        val output = configureFlyway(location, properties.platformLocations).migrate()
        return MigrationExecutionResult(
            scope = SCOPE_PLATFORM,
            tenantId = null,
            instanceKey = location.instanceKey,
            databaseName = location.databaseName,
            migrationsExecuted = output.migrationsExecuted,
            targetSchemaVersion = output.targetSchemaVersion,
            success = output.success,
            error = null,
        )
    }

    /** 迁移单个租户库。 */
    open fun migrateTenant(location: TenantDatabaseLocation, tenantId: Long? = null): MigrationExecutionResult =
        executeMigration(
            scope = SCOPE_TENANT,
            tenantId = tenantId,
            location = location,
            locations = properties.tenantLocations,
        )

    /** 批量迁移多个租户库：单库失败不影响其他租户继续执行。 */
    open fun migrateTenants(targets: List<TenantMigrationTarget>): BatchTenantMigrationResult {
        val results = targets.map { target -> migrateTenant(target.location, target.tenantId) }
        val succeeded = results.count { it.success }
        return BatchTenantMigrationResult(
            total = results.size,
            succeeded = succeeded,
            failed = results.size - succeeded,
            results = results,
        )
    }

    /** 只读巡检平台库迁移状态。 */
    open fun inspectPlatform(): DatabaseMigrationStatus =
        inspect(
            scope = SCOPE_PLATFORM,
            tenantId = null,
            location = registry.platformLocation(),
            locations = properties.platformLocations,
        )

    /** 只读巡检指定租户库迁移状态（目标库不存在时不会创建库）。 */
    open fun inspectTenant(tenantId: Long, location: TenantDatabaseLocation): DatabaseMigrationStatus =
        inspect(
            scope = SCOPE_TENANT,
            tenantId = tenantId,
            location = location,
            locations = properties.tenantLocations,
        )

    private fun executeMigration(
        scope: String,
        tenantId: Long?,
        location: TenantDatabaseLocation,
        locations: List<String>,
    ): MigrationExecutionResult = try {
        registry.ensureDatabaseExists(location)
        val output = configureFlyway(location, locations).migrate()
        MigrationExecutionResult(
            scope = scope,
            tenantId = tenantId,
            instanceKey = location.instanceKey,
            databaseName = location.databaseName,
            migrationsExecuted = output.migrationsExecuted,
            targetSchemaVersion = output.targetSchemaVersion,
            success = output.success,
            error = null,
        )
    } catch (ex: Exception) {
        MigrationExecutionResult(
            scope = scope,
            tenantId = tenantId,
            instanceKey = location.instanceKey,
            databaseName = location.databaseName,
            migrationsExecuted = 0,
            targetSchemaVersion = null,
            success = false,
            error = ex.message ?: ex.javaClass.simpleName,
        )
    }

    private fun inspect(
        scope: String,
        tenantId: Long?,
        location: TenantDatabaseLocation,
        locations: List<String>,
    ): DatabaseMigrationStatus = try {
        if (!registry.databaseExists(location)) {
            DatabaseMigrationStatus(
                scope = scope,
                tenantId = tenantId,
                instanceKey = location.instanceKey,
                databaseName = location.databaseName,
                currentVersion = null,
                appliedCount = 0,
                pendingCount = 0,
                failedCount = 0,
                reachable = false,
                error = "数据库不存在",
                migrations = emptyList(),
            )
        } else {
            val info = configureFlyway(location, locations).info()
            val all = info.all()
            DatabaseMigrationStatus(
                scope = scope,
                tenantId = tenantId,
                instanceKey = location.instanceKey,
                databaseName = location.databaseName,
                currentVersion = info.current()?.version?.version,
                appliedCount = info.applied().size,
                pendingCount = info.pending().size,
                failedCount = all.count { it.state.isFailed },
                reachable = true,
                error = null,
                migrations = all.map(::toScriptInfo),
            )
        }
    } catch (ex: Exception) {
        DatabaseMigrationStatus(
            scope = scope,
            tenantId = tenantId,
            instanceKey = location.instanceKey,
            databaseName = location.databaseName,
            currentVersion = null,
            appliedCount = 0,
            pendingCount = 0,
            failedCount = 0,
            reachable = false,
            error = ex.message ?: ex.javaClass.simpleName,
            migrations = emptyList(),
        )
    }

    private fun configureFlyway(location: TenantDatabaseLocation, locations: List<String>): Flyway =
        Flyway.configure()
            .dataSource(registry.migrationDataSource(location))
            .locations(*locations.toTypedArray())
            .baselineOnMigrate(true)
            .baselineVersion("0")
            .outOfOrder(false)
            .load()

    private fun toScriptInfo(item: MigrationInfo): MigrationScriptInfo = MigrationScriptInfo(
        version = item.version?.version,
        description = item.description.orEmpty(),
        script = item.script.orEmpty(),
        state = item.state.name,
        installedOn = item.installedOn?.toInstant(),
        executionTimeMs = item.executionTime,
        checksum = item.checksum,
    )

    companion object {
        const val SCOPE_PLATFORM = "PLATFORM"
        const val SCOPE_TENANT = "TENANT"
    }
}
