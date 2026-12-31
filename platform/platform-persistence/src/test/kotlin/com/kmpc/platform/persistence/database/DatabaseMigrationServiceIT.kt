package com.kmpc.platform.persistence.database

import java.sql.DriverManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.springframework.mock.env.MockEnvironment

class DatabaseMigrationServiceIT {

    private val url = System.getenv("DB_URL")
        ?: "jdbc:mysql://127.0.0.1:3306/kmp5?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true"
    private val username = System.getenv("DB_USERNAME") ?: "kmp5"
    private val password = System.getenv("DB_PASSWORD") ?: "123456"
    private val adminUsername = System.getenv("KMPC_TEST_MYSQL_ADMIN_USERNAME") ?: username
    private val adminPassword = System.getenv("KMPC_TEST_MYSQL_ADMIN_PASSWORD") ?: password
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
    fun `Flyway 支持新库迁移、幂等重跑、巡检以及无历史表存量库基线接管`() {
        val freshDb = "kmp_platform_test_990001"
        val legacyDb = "kmp_platform_test_990002"
        val setup = runCatching {
            DriverManager.getConnection(url, adminUsername, adminPassword).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeUpdate("DROP DATABASE IF EXISTS `$freshDb`")
                    stmt.executeUpdate("CREATE DATABASE `$freshDb` CHARACTER SET utf8mb4")
                    stmt.executeUpdate("DROP DATABASE IF EXISTS `$legacyDb`")
                    stmt.executeUpdate("CREATE DATABASE `$legacyDb` CHARACTER SET utf8mb4")
                    createdDbs += freshDb
                    createdDbs += legacyDb
                }
                // 在 legacyDb 上新建 statement 建好旧表，模拟没有 flyway_schema_history 的存量老库
                conn.catalog = legacyDb
                conn.createStatement().use { stmt ->
                    stmt.executeUpdate("CREATE TABLE fw_test_item (id BIGINT NOT NULL PRIMARY KEY, name VARCHAR(64) NOT NULL)")
                    stmt.executeUpdate("INSERT INTO fw_test_item (id, name) VALUES (1, 'old-row')")
                }
            }
        }
        assumeTrue(setup.isSuccess) { "跳过 Flyway 多库 IT：${setup.exceptionOrNull()?.message}" }

        val env = MockEnvironment().apply {
            setProperty("spring.datasource.url", url)
            setProperty("spring.datasource.username", username)
            setProperty("spring.datasource.password", password)
            setProperty("kmpc.persistence.database-isolation.admin-username", adminUsername)
            setProperty("kmpc.persistence.database-isolation.admin-password", adminPassword)
        }
        val props = DatabaseIsolationProperties().apply {
            platformDatabase = freshDb
            platformLocations = listOf("classpath:db/flyway-test")
            tenantLocations = listOf("classpath:db/flyway-test")
        }
        DatabaseInstanceRegistry(props, env).use { registry ->
            val service = DatabaseMigrationService(registry, props)

            // 1. 新库首次迁移
            val first = service.migratePlatform()
            assertTrue(first.success, first.error)
            assertEquals(2, first.migrationsExecuted)
            assertEquals("002", first.targetSchemaVersion)

            // 2. 重复迁移应幂等跳过
            val second = service.migratePlatform()
            assertTrue(second.success, second.error)
            assertEquals(0, second.migrationsExecuted)

            // 3. 巡检新库应为 0 pending / 0 failed
            val status = service.inspectPlatform()
            assertTrue(status.reachable)
            assertEquals("002", status.currentVersion)
            assertEquals(2, status.appliedCount)
            assertEquals(0, status.pendingCount)
            assertEquals(0, status.failedCount)

            // 4. 存量旧库接管：baseline(0) + 幂等执行 V001 & V002，原有数据保持完好
            val legacyResult = service.migrateTenant(TenantDatabaseLocation("default", legacyDb), 990002L)
            assertTrue(legacyResult.success, legacyResult.error)
            assertEquals("002", legacyResult.targetSchemaVersion)
            val legacyStatus = service.inspectTenant(990002L, TenantDatabaseLocation("default", legacyDb))
            assertTrue(legacyStatus.reachable)
            assertEquals(0, legacyStatus.pendingCount)
            assertEquals(0, legacyStatus.failedCount)
            DriverManager.getConnection(
                DatabaseInstanceRegistry.catalogUrl(url, legacyDb),
                adminUsername,
                adminPassword,
            ).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("SELECT name, note FROM fw_test_item WHERE id = 1").use { rs ->
                        assertTrue(rs.next())
                        assertEquals("old-row", rs.getString(1))
                    }
                }
            }

            // 5. 巡检不存在的库应返回 reachable = false，且不会建库
            val missingDb = "kmp_platform_test_990099"
            val missing = service.inspectTenant(990099L, TenantDatabaseLocation("default", missingDb))
            assertFalse(missing.reachable)
            assertFalse(registry.databaseExists(TenantDatabaseLocation("default", missingDb)))
        }
    }
}
