package com.kmpc.platformtenant.infrastructure.schema

import com.kmpc.platform.persistence.database.DatabaseInstanceRegistry
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.persistence.tenant.TenantTableRegistry
import com.kmpc.platformtenant.domain.port.PreparedTenantSchema
import com.kmpc.platformtenant.domain.port.TenantSchemaPort
import java.sql.Connection
import javax.sql.DataSource
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.springframework.transaction.support.TransactionSynchronizationManager

class DatabaseTenantSchemaPort(
    private val instances: DatabaseInstanceRegistry,
    private val tenantDataSource: DataSource,
    private val tables: TenantTableRegistry,
) : TenantSchemaPort {

    private val initializer = ResourceDatabasePopulator(
        ClassPathResource("db/tenant/V001__tenant.sql"),
        ClassPathResource("db/tenant/V002__billing.sql"),
        ClassPathResource("db/tenant/V003__admissions.sql"),
        ClassPathResource("db/tenant/V004__billing_admission.sql"),
        ClassPathResource("db/tenant/V005__dictionary.sql"),
        ClassPathResource("db/tenant/V006__student_campus.sql"),
        ClassPathResource("db/tenant/V007__campus_grant.sql"),
    )

    override fun createTables(tenantId: Long): List<String> = prepare(tenantId, null).tables

    override fun prepare(tenantId: Long, instanceKey: String?): PreparedTenantSchema {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) { "租户建库须在业务事务外执行" }
        val location = instances.tenantLocation(tenantId, instanceKey)
        val requiredTables = tables.tenantLogicalTables()
        check(requiredTables.isNotEmpty()) { "租户持久化模型未声明表" }
        instances.provision(location) { connection ->
            initializer.populate(connection)
            val missing = requiredTables - readBusinessTables(connection)
            check(missing.isEmpty()) { "租户库 ${location.databaseName} 缺少表：$missing" }
        }
        return PreparedTenantSchema(location.instanceKey, requiredTables.toList())
    }

    override fun existingTables(tenantId: Long): List<String> =
        TenantContext.runWith(tenantId) {
            tenantDataSource.connection.use { readBusinessTables(it).sorted() }
        }

    private fun readBusinessTables(connection: Connection): Set<String> =
        connection.metaData.getTables(connection.catalog, null, "%", arrayOf("TABLE")).use { rows ->
            buildSet {
                while (rows.next()) {
                    val name = rows.getString("TABLE_NAME")
                    if (name.startsWith("t_")) add(name)
                }
            }
        }
}
