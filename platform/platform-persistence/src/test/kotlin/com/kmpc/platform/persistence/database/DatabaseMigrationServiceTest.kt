package com.kmpc.platform.persistence.database

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.springframework.mock.env.MockEnvironment

class DatabaseMigrationServiceTest {

    @Test
    fun `catalogUrl 替换库名并强制关闭 cachePrepStmts`() {
        val url = "jdbc:mysql://127.0.0.1:3306/kmp5?useUnicode=true&cachePrepStmts=true&serverTimezone=Asia/Shanghai"
        val rewritten = DatabaseInstanceRegistry.catalogUrl(url, "kmp_tenant_1000001")
        assertEquals(
            "jdbc:mysql://127.0.0.1:3306/kmp_tenant_1000001?useUnicode=true&serverTimezone=Asia/Shanghai&cachePrepStmts=false",
            rewritten,
        )
    }

    @Test
    fun `catalogUrl 拒绝非法库名与非 MySQL URL`() {
        assertFailsWith<IllegalArgumentException> {
            DatabaseInstanceRegistry.catalogUrl("jdbc:mysql://127.0.0.1:3306/kmp5", "bad-name;DROP")
        }
        assertFailsWith<IllegalArgumentException> {
            DatabaseInstanceRegistry.catalogUrl("jdbc:postgresql://127.0.0.1:5432/db", "kmp_platform")
        }
    }

    @Test
    fun `DatabaseIsolationProperties 默认值覆盖平台和租户脚本目录`() {
        val props = DatabaseIsolationProperties()
        assertEquals(listOf("classpath:db/platform"), props.platformLocations)
        assertEquals(listOf("classpath:db/tenant"), props.tenantLocations)
        assertFalse(props.autoMigrateTenantsOnStartup)
    }

    @Test
    fun `migrateTenants 单库失败不影响其他租户继续执行`() {
        val env = MockEnvironment().apply {
            setProperty("spring.datasource.url", "jdbc:mysql://127.0.0.1:3306/kmp5")
            setProperty("spring.datasource.username", "kmp5")
            setProperty("spring.datasource.password", "123456")
        }
        val props = DatabaseIsolationProperties().apply {
            platformDatabase = "kmp_platform"
        }
        val registry = DatabaseInstanceRegistry(props, env)
        val service = object : DatabaseMigrationService(registry, props) {
            override fun migrateTenant(location: TenantDatabaseLocation, tenantId: Long?): MigrationExecutionResult {
                if (tenantId == 1000002L) {
                    return MigrationExecutionResult(
                        scope = SCOPE_TENANT,
                        tenantId = tenantId,
                        instanceKey = location.instanceKey,
                        databaseName = location.databaseName,
                        migrationsExecuted = 0,
                        targetSchemaVersion = null,
                        success = false,
                        error = "connection refused",
                    )
                }
                return MigrationExecutionResult(
                    scope = SCOPE_TENANT,
                    tenantId = tenantId,
                    instanceKey = location.instanceKey,
                    databaseName = location.databaseName,
                    migrationsExecuted = 2,
                    targetSchemaVersion = "2",
                    success = true,
                    error = null,
                )
            }
        }
        registry.use {
            val result = service.migrateTenants(
                listOf(
                    TenantMigrationTarget(1000001L, TenantDatabaseLocation("default", "kmp_tenant_1000001")),
                    TenantMigrationTarget(1000002L, TenantDatabaseLocation("default", "kmp_tenant_1000002")),
                    TenantMigrationTarget(1000003L, TenantDatabaseLocation("default", "kmp_tenant_1000003")),
                ),
            )
            assertEquals(3, result.total)
            assertEquals(2, result.succeeded)
            assertEquals(1, result.failed)
            assertTrue(result.results[0].success)
            assertFalse(result.results[1].success)
            assertTrue(result.results[2].success)
        }
    }
}
