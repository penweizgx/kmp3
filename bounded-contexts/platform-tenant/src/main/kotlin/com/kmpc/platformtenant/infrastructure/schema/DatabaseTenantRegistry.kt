package com.kmpc.platformtenant.infrastructure.schema

import com.kmpc.platform.outbox.OutboxTenantRegistry
import com.kmpc.platform.persistence.database.DatabaseInstanceRegistry
import com.kmpc.platform.persistence.database.TenantDatabaseLocation
import com.kmpc.platform.persistence.database.TenantDatabaseLocationResolver
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper

class DatabaseTenantRegistry(
    private val platformJdbc: JdbcTemplate,
    private val instances: DatabaseInstanceRegistry,
) : TenantDatabaseLocationResolver, OutboxTenantRegistry {

    override fun resolve(tenantId: Long): TenantDatabaseLocation? {
        val key = platformJdbc.queryForList(
            "SELECT instance_key FROM p_tenant WHERE id = ? AND opt_deleted = 0",
            String::class.java,
            tenantId,
        ).singleOrNull() ?: return null
        return instances.tenantLocation(tenantId, key)
    }

    override fun findReadyAfter(afterTenantId: Long, limit: Int): List<Long> =
        platformJdbc.query(
            "SELECT id FROM p_tenant WHERE id > ? AND opt_deleted = 0 AND status <> 'CLOSED' ORDER BY id LIMIT ?",
            RowMapper { row, _ -> row.getLong(1) },
            afterTenantId,
            limit,
        )
}
