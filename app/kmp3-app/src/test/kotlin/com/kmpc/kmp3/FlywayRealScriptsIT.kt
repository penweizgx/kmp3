package com.kmpc.kmp3

import com.kmpc.platform.persistence.database.DatabaseInstanceRegistry
import com.kmpc.platform.persistence.database.DatabaseIsolationProperties
import com.kmpc.platform.persistence.database.DatabaseMigrationService
import com.kmpc.platform.persistence.database.TenantDatabaseLocation
import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.springframework.core.io.support.PathMatchingResourcePatternResolver
import org.springframework.mock.env.MockEnvironment

/**
 * 用真实 MySQL 验证随包发布的全部 Flyway 脚本：
 * - `classpath:db/platform`（V001 起）
 * - `classpath:db/tenant`（V001 起，含 PREPARE/EXECUTE 动态 DDL）
 *
 * 使用 `kmp_platform_test_*` 库名以复用本地受限测试账号的授权范围，并在结束后清理临时库。
 */
class FlywayRealScriptsIT {

    private val url = System.getenv("DB_URL")
        ?: "jdbc:mysql://127.0.0.1:3306/kmp5?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true"
    private val username = System.getenv("DB_USERNAME") ?: "kmp5"
    private val password = System.getenv("DB_PASSWORD") ?: "123456"
    private val adminUsername = System.getenv("KMPC_TEST_MYSQL_ADMIN_USERNAME") ?: username
    private val adminPassword = System.getenv("KMPC_TEST_MYSQL_ADMIN_PASSWORD") ?: password
    private val platformDb = "kmp_platform_test_990101"
    private val tenantDb = "kmp_platform_test_990102"
    private val createdDbs = mutableListOf<String>()

    @AfterTest
    fun cleanup() {
        if (createdDbs.isEmpty()) return
        runCatching {
            DriverManager.getConnection(url, adminUsername, adminPassword).use { conn ->
                conn.createStatement().use { stmt ->
                    createdDbs.forEach { db -> stmt.executeUpdate("DROP DATABASE IF EXISTS `$db`") }
                }
            }
        }
        createdDbs.clear()
    }

    @Test
    fun `真实平台与租户 SQL 脚本可被 Flyway 完整执行并幂等重跑`() {
        val resolver = PathMatchingResourcePatternResolver()
        val expectedPlatformCount = resolver.getResources("classpath*:db/platform/V*.sql").size
        val expectedTenantCount = resolver.getResources("classpath*:db/tenant/V*.sql").size
        assertTrue(expectedPlatformCount >= 6, "期望至少 6 个平台脚本，实际 $expectedPlatformCount")
        assertTrue(expectedTenantCount >= 7, "期望至少 7 个租户脚本，实际 $expectedTenantCount")

        val setup = runCatching {
            DriverManager.getConnection(url, adminUsername, adminPassword).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeUpdate("DROP DATABASE IF EXISTS `$platformDb`")
                    stmt.executeUpdate("DROP DATABASE IF EXISTS `$tenantDb`")
                    stmt.executeUpdate("CREATE DATABASE `$platformDb` CHARACTER SET utf8mb4")
                    stmt.executeUpdate("CREATE DATABASE `$tenantDb` CHARACTER SET utf8mb4")
                    createdDbs += platformDb
                    createdDbs += tenantDb
                }
            }
        }
        assumeTrue(setup.isSuccess) { "跳过真实脚本 Flyway 验证：${setup.exceptionOrNull()?.message}" }

        val env = MockEnvironment().apply {
            setProperty("spring.datasource.url", url)
            setProperty("spring.datasource.username", username)
            setProperty("spring.datasource.password", password)
            setProperty("kmpc.persistence.database-isolation.admin-username", adminUsername)
            setProperty("kmpc.persistence.database-isolation.admin-password", adminPassword)
        }
        val props = DatabaseIsolationProperties().apply {
            platformDatabase = platformDb
        }
        DatabaseInstanceRegistry(props, env).use { registry ->
            val service = DatabaseMigrationService(registry, props)

            // 1. 平台库全部版本
            val platformFirst = service.migratePlatform()
            assertTrue(platformFirst.success, platformFirst.error)
            assertEquals(expectedPlatformCount, platformFirst.migrationsExecuted)
            val platformSecond = service.migratePlatform()
            assertTrue(platformSecond.success, platformSecond.error)
            assertEquals(0, platformSecond.migrationsExecuted)
            val platformStatus = service.inspectPlatform()
            assertTrue(platformStatus.reachable)
            assertEquals(expectedPlatformCount, platformStatus.appliedCount)
            assertEquals(0, platformStatus.pendingCount)
            assertEquals(0, platformStatus.failedCount)

            // 2. 租户库全部版本（含动态 ALTER）
            val tenantLoc = TenantDatabaseLocation("default", tenantDb)
            val tenantFirst = service.migrateTenant(tenantLoc, 990102L)
            assertTrue(tenantFirst.success, tenantFirst.error)
            assertEquals(expectedTenantCount, tenantFirst.migrationsExecuted)
            val tenantSecond = service.migrateTenant(tenantLoc, 990102L)
            assertTrue(tenantSecond.success, tenantSecond.error)
            assertEquals(0, tenantSecond.migrationsExecuted)
            val tenantStatus = service.inspectTenant(990102L, tenantLoc)
            assertTrue(tenantStatus.reachable)
            assertEquals(expectedTenantCount, tenantStatus.appliedCount)
            assertEquals(0, tenantStatus.pendingCount)
            assertEquals(0, tenantStatus.failedCount)
        }
    }
}
