package com.kmpc.platform.persistence.database.fixture

import com.kmpc.platform.persistence.database.DatabaseInstanceRegistry
import com.kmpc.platform.persistence.database.TenantDatabaseLocationResolver
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.persistence.tenant.TenantContextMissingException
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Profile
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

private const val PLATFORM_DB = "kmp_platform_test_9299101"
private const val TENANT_A = 9299101L
private const val TENANT_B = 9299102L
private const val MISSING_TENANT = 9299103L
private const val ISOLATION_FIXTURE = "database-isolation-fixture"

@SpringBootTest(
    classes = [DatabaseIsolationTestApplication::class],
    properties = [
        "spring.config.import=classpath:kmp3-test-datasource.properties",
        "spring.sql.init.mode=never",
        "spring.datasource.druid.max-active=1",
        "spring.datasource.druid.min-idle=0",
        "kmpc.persistence.database-isolation.enabled=true",
        "kmpc.persistence.database-isolation.auto-migrate-platform-on-startup=false",
        "kmpc.persistence.database-isolation.platform-database=$PLATFORM_DB",
        "kmpc.persistence.database-isolation.admin-username=\${KMPC_TEST_MYSQL_ADMIN_USERNAME:\${spring.datasource.username}}",
        "kmpc.persistence.database-isolation.admin-password=\${KMPC_TEST_MYSQL_ADMIN_PASSWORD:\${spring.datasource.password}}",
    ],
)
@ActiveProfiles(ISOLATION_FIXTURE)
class DatabaseIsolationIT {
    @Autowired lateinit var registry: DatabaseInstanceRegistry
    @Autowired @Qualifier("platformDataSource") lateinit var platform: DataSource
    @Autowired @Qualifier("tenantDataSource") lateinit var tenant: DataSource
    @Autowired @Qualifier("platformEntityManager") lateinit var platformEntityManager: EntityManager
    @Autowired @Qualifier("tenantEntityManager") lateinit var tenantEntityManager: EntityManager
    @Autowired @Qualifier("platformTransactionManager") lateinit var platformManager: PlatformTransactionManager
    @Autowired @Qualifier("tenantTransactionManager") lateinit var tenantManager: PlatformTransactionManager
    @Value("\${spring.datasource.url}") lateinit var jdbcUrl: String
    @Value("\${kmpc.persistence.database-isolation.admin-username}") lateinit var adminUsername: String
    @Value("\${kmpc.persistence.database-isolation.admin-password}") lateinit var adminPassword: String

    @Test
    fun `单实例池在提交回滚和切库失败时安全轮转三个数据库`() {
        val tenantA = registry.tenantLocation(TENANT_A, null)
        val tenantB = registry.tenantLocation(TENANT_B, null)
        val platformLocation = registry.platformLocation()
        val missing = registry.tenantLocation(MISSING_TENANT, null)
        val created = mutableListOf<String>()
        try {
            admin().use { connection ->
                connection.metaData.catalogs.use { catalogs ->
                    val existing = buildSet { while (catalogs.next()) add(catalogs.getString(1)) }
                    check(missing.databaseName !in existing) { "缺库用例所需数据库已存在" }
                }
                for (location in listOf(platformLocation, tenantA, tenantB)) {
                    connection.createStatement().use { it.executeUpdate("CREATE DATABASE `${location.databaseName}`") }
                    created += location.databaseName
                    registry.provision(location) { db ->
                        val table = if (location == platformLocation) "p_probe" else "t_probe"
                        db.createStatement().use { it.executeUpdate("CREATE TABLE $table (id BIGINT PRIMARY KEY, label VARCHAR(32))") }
                    }
                }
            }

            val sharedConnectionId = platform.connection.use { connection ->
                assertEquals(platformLocation.databaseName, connection.catalog)
                connection.connectionId()
            }
            TransactionTemplate(platformManager).executeWithoutResult {
                platformEntityManager.persist(PlatformProbe(1, "platform"))
            }
            TenantContext.runWith(TENANT_A) {
                tenant.connection.use { connection ->
                    assertEquals(tenantA.databaseName, connection.catalog)
                    assertEquals(sharedConnectionId, connection.connectionId())
                    assertFailsWith<SQLException> { connection.catalog = tenantB.databaseName }
                    assertFailsWith<SQLException> {
                        connection.prepareStatement("SELECT * FROM t_probe JOIN $PLATFORM_DB.p_probe")
                    }
                    assertFailsWith<IllegalStateException> { TenantContext.runWith(TENANT_B) {} }
                }
                TransactionTemplate(tenantManager).executeWithoutResult {
                    tenantEntityManager.persist(TenantProbe(1, "a"))
                }
            }
            TenantContext.runWith(TENANT_B) {
                TransactionTemplate(tenantManager).executeWithoutResult { status ->
                    assertNull(tenantEntityManager.find(TenantProbe::class.java, 1L))
                    tenantEntityManager.persist(TenantProbe(1, "b"))
                    tenantEntityManager.flush()
                    status.setRollbackOnly()
                }
                assertNull(tenantEntityManager.find(TenantProbe::class.java, 1L))
            }
            assertFailsWith<TenantContextMissingException> { tenant.connection }
            TenantContext.runWith(MISSING_TENANT) {
                assertFailsWith<SQLException> { tenant.connection }
            }
            platform.connection.use { connection ->
                assertEquals(platformLocation.databaseName, connection.catalog)
                assertNotEquals(sharedConnectionId, connection.connectionId())
            }
            assertEquals("platform", platformEntityManager.find(PlatformProbe::class.java, 1L)?.label)
            TenantContext.runWith(TENANT_A) {
                assertEquals("a", tenantEntityManager.find(TenantProbe::class.java, 1L)?.label)
            }
        } finally {
            admin().use { connection ->
                connection.createStatement().use { statement ->
                    created.asReversed().forEach { statement.executeUpdate("DROP DATABASE `$it`") }
                }
            }
        }
    }

    private fun admin(): Connection = DriverManager.getConnection(jdbcUrl, adminUsername, adminPassword)

    private fun Connection.connectionId(): Long = createStatement().use { statement ->
        statement.executeQuery("SELECT CONNECTION_ID()").use { result ->
            check(result.next())
            result.getLong(1)
        }
    }
}

@SpringBootConfiguration(proxyBeanMethods = false)
@EnableAutoConfiguration
@EntityScan(basePackageClasses = [PlatformProbe::class])
@Profile(ISOLATION_FIXTURE)
class DatabaseIsolationTestApplication {
    @Bean
    fun tenantDatabaseLocationResolver(registry: DatabaseInstanceRegistry): TenantDatabaseLocationResolver =
        TenantDatabaseLocationResolver { id -> registry.tenantLocation(id, null) }
}

@Entity
@Table(name = "p_probe")
@TenantTable(TenantTableScope.PLATFORM)
class PlatformProbe(@Id var id: Long, var label: String)

@Entity
@Table(name = "t_probe")
@TenantTable
class TenantProbe(@Id var id: Long, var label: String)
