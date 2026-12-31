package com.kmpc.platformtenant.api

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.platform.persistence.database.BatchTenantMigrationResult
import com.kmpc.platform.persistence.database.DatabaseInstanceRegistry
import com.kmpc.platform.persistence.database.DatabaseIsolationProperties
import com.kmpc.platform.persistence.database.DatabaseMigrationService
import com.kmpc.platform.persistence.database.DatabaseMigrationStatus
import com.kmpc.platform.persistence.database.MigrationExecutionResult
import com.kmpc.platform.persistence.database.MigrationScriptInfo
import com.kmpc.platform.persistence.database.TenantDatabaseLocation
import com.kmpc.platform.persistence.database.TenantMigrationTarget
import com.kmpc.platformtenant.application.PlatformMigrationService
import com.kmpc.platformtenant.application.TenantDatabaseDirectoryPort
import com.kmpc.platformtenant.application.TenantNotFoundException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.springframework.mock.env.MockEnvironment

class PlatformMigrationControllerTest {

    private val admin = AccountPrincipal(
        accountId = 1L,
        tenantId = null,
        employeeId = null,
        employeeName = null,
        authorities = setOf("platform:tenant:list", "platform:onboarding:create"),
        tokenId = "t-admin",
        platformAdmin = true,
    )

    private val normalUser = AccountPrincipal(
        accountId = 2L,
        tenantId = 1000001L,
        employeeId = 100000100001L,
        employeeName = "测试员工",
        authorities = setOf("platform:tenant:list"),
        tokenId = "t-user",
        platformAdmin = false,
    )

    private fun fixture(): Pair<PlatformMigrationController, DatabaseInstanceRegistry> {
        val env = MockEnvironment().apply {
            setProperty("spring.datasource.url", "jdbc:mysql://127.0.0.1:3306/kmp5")
            setProperty("spring.datasource.username", "kmp5")
            setProperty("spring.datasource.password", "123456")
        }
        val props = DatabaseIsolationProperties()
        val registry = DatabaseInstanceRegistry(props, env)
        val directory = object : TenantDatabaseDirectoryPort {
            override fun resolve(tenantId: Long): TenantDatabaseLocation? =
                if (tenantId in setOf(1000001L, 1000002L, 1000003L)) {
                    TenantDatabaseLocation("default", "kmp_tenant_$tenantId")
                } else {
                    null
                }

            override fun findAllActiveLocations(): List<TenantMigrationTarget> = listOf(
                TenantMigrationTarget(1000001L, TenantDatabaseLocation("default", "kmp_tenant_1000001")),
                TenantMigrationTarget(1000002L, TenantDatabaseLocation("default", "kmp_tenant_1000002")),
                TenantMigrationTarget(1000003L, TenantDatabaseLocation("default", "kmp_tenant_1000003")),
            )
        }
        val migrations = object : DatabaseMigrationService(registry, props) {
            override fun inspectPlatform(): DatabaseMigrationStatus = statusOf("PLATFORM", null, "kmp_platform", 0, 0, true)

            override fun inspectTenant(tenantId: Long, location: TenantDatabaseLocation): DatabaseMigrationStatus = when (tenantId) {
                1000001L -> statusOf("TENANT", tenantId, location.databaseName, 1, 0, true)
                1000002L -> statusOf("TENANT", tenantId, location.databaseName, 0, 1, true)
                else -> statusOf("TENANT", tenantId, location.databaseName, 0, 0, false)
            }

            override fun migratePlatform(): MigrationExecutionResult =
                MigrationExecutionResult("PLATFORM", null, "default", "kmp_platform", 1, "6", true, null)

            override fun migrateTenant(location: TenantDatabaseLocation, tenantId: Long?): MigrationExecutionResult =
                MigrationExecutionResult("TENANT", tenantId, location.instanceKey, location.databaseName, 2, "8", true, null)

            override fun migrateTenants(targets: List<TenantMigrationTarget>): BatchTenantMigrationResult =
                BatchTenantMigrationResult(targets.size, targets.size, 0, targets.map { migrateTenant(it.location, it.tenantId) })
        }
        return PlatformMigrationController(PlatformMigrationService(migrations, directory)) to registry
    }

    private fun statusOf(
        scope: String,
        tenantId: Long?,
        db: String,
        pending: Int,
        failed: Int,
        reachable: Boolean,
    ): DatabaseMigrationStatus = DatabaseMigrationStatus(
        scope = scope,
        tenantId = tenantId,
        instanceKey = "default",
        databaseName = db,
        currentVersion = if (reachable) "6" else null,
        appliedCount = if (reachable) 6 else 0,
        pendingCount = pending,
        failedCount = failed,
        reachable = reachable,
        error = if (reachable) null else "数据库不存在",
        migrations = if (reachable) {
            listOf(MigrationScriptInfo("6", "init", "V006__test.sql", "SUCCESS", null, 12, 123))
        } else {
            emptyList()
        },
    )

    @Test
    fun `status 返回平台与各租户库汇总统计`() {
        val (controller, registry) = fixture()
        registry.use {
            val response = controller.status(admin).data!!
            assertEquals("PLATFORM", response.platform.scope)
            assertEquals(3, response.tenants.size)
            assertEquals(4, response.summary.totalDatabases)
            assertEquals(1, response.summary.pendingDatabases)
            assertEquals(1, response.summary.failedDatabases)
            assertEquals(1, response.summary.unreachableDatabases)
        }
    }

    @Test
    fun `非平台管理员与空凭据调用全部端点均被拒绝`() {
        val (controller, registry) = fixture()
        registry.use {
            listOf(normalUser, null).forEach { caller ->
                val ex1 = assertFailsWith<BizException> { controller.status(caller) }
                assertEquals(ErrorCode.ACCESS_DENIED, ex1.errorCode)
                val ex2 = assertFailsWith<BizException> { controller.tenantStatus(caller, 1000001L) }
                assertEquals(ErrorCode.ACCESS_DENIED, ex2.errorCode)
                val ex3 = assertFailsWith<BizException> { controller.migratePlatform(caller) }
                assertEquals(ErrorCode.ACCESS_DENIED, ex3.errorCode)
                val ex4 = assertFailsWith<BizException> { controller.migrateTenant(caller, 1000001L) }
                assertEquals(ErrorCode.ACCESS_DENIED, ex4.errorCode)
                val ex5 = assertFailsWith<BizException> { controller.migrateAllTenants(caller) }
                assertEquals(ErrorCode.ACCESS_DENIED, ex5.errorCode)
            }
        }
    }

    @Test
    fun `不存在的租户抛出 TenantNotFoundException`() {
        val (controller, registry) = fixture()
        registry.use {
            assertFailsWith<TenantNotFoundException> { controller.tenantStatus(admin, 9999999L) }
            assertFailsWith<TenantNotFoundException> { controller.migrateTenant(admin, 9999999L) }
        }
    }

    @Test
    fun `按需触发平台、单租户及批量迁移返回执行结果`() {
        val (controller, registry) = fixture()
        registry.use {
            assertEquals("6", controller.migratePlatform(admin).data!!.targetSchemaVersion)
            assertEquals("8", controller.migrateTenant(admin, 1000001L).data!!.targetSchemaVersion)
            val batch = controller.migrateAllTenants(admin).data!!
            assertEquals(3, batch.total)
            assertEquals(3, batch.succeeded)
            assertEquals(0, batch.failed)
        }
    }
}
