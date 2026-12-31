package com.kmpc.platformtenant.infrastructure.schema

import com.kmpc.platform.outbox.OutboxTenantRegistry
import com.kmpc.platform.persistence.database.DatabaseInstanceRegistry
import com.kmpc.platform.persistence.database.TenantDatabaseLocation
import com.kmpc.platform.persistence.database.TenantDatabaseLocationResolver
import com.kmpc.platform.persistence.database.TenantMigrationTarget
import com.kmpc.platformtenant.application.TenantDatabaseDirectoryPort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper

open class DatabaseTenantRegistry(
    private val platformJdbc: JdbcTemplate,
    private val instances: DatabaseInstanceRegistry,
) : TenantDatabaseLocationResolver, OutboxTenantRegistry, TenantDatabaseDirectoryPort {

    override fun resolve(tenantId: Long): TenantDatabaseLocation? {
        val key = platformJdbc.queryForList(
            "SELECT instance_key FROM p_tenant WHERE id = ? AND opt_deleted = 0",
            String::class.java,
            tenantId,
        ).singleOrNull() ?: return null
        return instances.tenantLocation(tenantId, key)
    }

    /** 列出所有未删除且未注销的租户及其目标数据库定位信息（供批量迁移与巡检使用）。 */
    override fun findAllActiveLocations(): List<TenantMigrationTarget> =
        platformJdbc.query(
            "SELECT id, instance_key FROM p_tenant WHERE opt_deleted = 0 AND status <> 'CLOSED' ORDER BY id",
            RowMapper { row, _ ->
                val tenantId = row.getLong(1)
                val instanceKey = row.getString(2)
                TenantMigrationTarget(tenantId, instances.tenantLocation(tenantId, instanceKey))
            },
        )

    override fun findReadyAfter(afterTenantId: Long, limit: Int): List<Long> =
        platformJdbc.query(
            "SELECT id FROM p_tenant WHERE id > ? AND opt_deleted = 0 AND status <> 'CLOSED' ORDER BY id LIMIT ?",
            RowMapper { row, _ -> row.getLong(1) },
            afterTenantId,
            limit,
        )
}
