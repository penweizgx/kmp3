package com.kmpc.platform.persistence.database

import com.alibaba.druid.pool.DruidDataSource
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.core.env.Environment
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.Connection
import java.sql.DriverManager
import javax.sql.DataSource

@ConfigurationProperties("kmpc.persistence.database-isolation")
class DatabaseIsolationProperties {
    var platformInstance: String? = null
    var platformDatabase: String = "kmp_platform"
    var defaultTenantInstance: String? = null
    var platformSchema: String? = null
    var platformLocations: List<String> = listOf("classpath:db/platform")
    var tenantLocations: List<String> = listOf("classpath:db/tenant")
    var autoMigratePlatformOnStartup: Boolean = true
    var autoMigrateTenantsOnStartup: Boolean = false
    var instances: Map<String, MysqlInstanceProperties> = emptyMap()
}

class MysqlInstanceProperties {
    var url: String = ""
    var username: String = ""
    var password: String = ""
    var adminUsername: String? = null
    var adminPassword: String? = null
}

data class TenantDatabaseLocation(val instanceKey: String, val databaseName: String)

fun interface TenantDatabaseLocationResolver {
    fun resolve(tenantId: Long): TenantDatabaseLocation?
}

class DatabaseInstanceRegistry(
    properties: DatabaseIsolationProperties,
    environment: Environment,
) : AutoCloseable {
    private val configurations = properties.instances.ifEmpty {
        mapOf("default" to MysqlInstanceProperties().apply {
            url = environment.getRequiredProperty("spring.datasource.url")
            username = environment.getProperty("spring.datasource.username", "")
            password = environment.getProperty("spring.datasource.password", "")
            adminUsername = environment.getProperty("kmpc.persistence.database-isolation.admin-username")
            adminPassword = environment.getProperty("kmpc.persistence.database-isolation.admin-password")
        })
    }
    private val defaultTenantInstance = properties.defaultTenantInstance ?: configurations.keys.singleOrNull()
    private val platform = TenantDatabaseLocation(
        properties.platformInstance ?: configurations.keys.singleOrNull()
            ?: error("多实例模式必须指定 platform-instance"),
        properties.platformDatabase,
    )

    init {
        configurations.keys.forEach { require(INSTANCE_KEY.matches(it)) { "MySQL 实例键不合法" } }
        configurations.values.forEach { neutralUrl(it.url) }
        requireInstance(platform.instanceKey)
        requireCatalog(platform.databaseName)
        defaultTenantInstance?.let(::requireInstance)
    }

    private val pools = configurations.mapValues { (key, configuration) ->
        DruidDataSource().apply {
            Binder.get(environment).bind("spring.datasource.druid", Bindable.ofInstance(this))
            name = "kmp-$key"
            url = neutralUrl(configuration.url)
            username = configuration.username
            password = configuration.password
            // Connector/J 可缓存预编译语句。共享 catalog 时先关闭 Druid 的语句池。
            isPoolPreparedStatements = false
        }
    }

    fun platformLocation(): TenantDatabaseLocation = platform

    fun tenantLocation(tenantId: Long, instanceKey: String?): TenantDatabaseLocation {
        require(tenantId > 0) { "租户 ID 必须为正整数" }
        val key = instanceKey ?: defaultTenantInstance
            ?: throw IllegalArgumentException("多实例模式必须指定租户实例")
        requireInstance(key)
        return TenantDatabaseLocation(key, "kmp_tenant_$tenantId")
    }

    /** 仅检查库是否已存在，绝不创建库（供只读迁移状态巡检使用）。 */
    fun databaseExists(location: TenantDatabaseLocation): Boolean {
        val configuration = requireInstance(location.instanceKey)
        val catalog = requireCatalog(location.databaseName)
        return DriverManager.getConnection(
            neutralUrl(configuration.url),
            configuration.adminUsername ?: configuration.username,
            configuration.adminPassword ?: configuration.password,
        ).use { connection ->
            connection.prepareStatement("SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?").use { ps ->
                ps.setString(1, catalog)
                ps.executeQuery().use { rs -> rs.next() }
            }
        }
    }

    /** 确保目标库存在：若库已存在则跳过 CREATE DATABASE，兼容无建库权限的受限账号。 */
    fun ensureDatabaseExists(location: TenantDatabaseLocation) {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) { "数据库初始化必须在业务事务外" }
        val configuration = requireInstance(location.instanceKey)
        val catalog = requireCatalog(location.databaseName)
        DriverManager.getConnection(
            neutralUrl(configuration.url),
            configuration.adminUsername ?: configuration.username,
            configuration.adminPassword ?: configuration.password,
        ).use { connection ->
            val exists = connection.prepareStatement(
                "SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?",
            ).use { ps ->
                ps.setString(1, catalog)
                ps.executeQuery().use { rs -> rs.next() }
            }
            if (!exists) {
                connection.createStatement().use { statement ->
                    statement.executeUpdate("CREATE DATABASE IF NOT EXISTS `$catalog` CHARACTER SET utf8mb4")
                }
            }
        }
    }

    /** 为 Flyway 迁移/巡检构造短生命周期无池化数据源，绕开业务连接池与 DatabaseSqlGuard。 */
    fun migrationDataSource(location: TenantDatabaseLocation): DataSource {
        val configuration = requireInstance(location.instanceKey)
        val catalog = requireCatalog(location.databaseName)
        return DriverManagerDataSource(
            catalogUrl(configuration.url, catalog),
            configuration.adminUsername ?: configuration.username,
            configuration.adminPassword ?: configuration.password,
        )
    }

    /** 开户和部署初始化使用短连接，业务连接池始终只持有运行账号。 */
    fun provision(location: TenantDatabaseLocation, initialize: (Connection) -> Unit) {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) { "数据库初始化必须在业务事务外" }
        val configuration = requireInstance(location.instanceKey)
        val catalog = requireCatalog(location.databaseName)
        DriverManager.getConnection(
            neutralUrl(configuration.url),
            configuration.adminUsername ?: configuration.username,
            configuration.adminPassword ?: configuration.password,
        ).use { connection ->
            val exists = connection.prepareStatement(
                "SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?",
            ).use { ps ->
                ps.setString(1, catalog)
                ps.executeQuery().use { rs -> rs.next() }
            }
            if (!exists) {
                connection.createStatement().use { statement ->
                    statement.executeUpdate("CREATE DATABASE IF NOT EXISTS `$catalog` CHARACTER SET utf8mb4")
                }
            }
            connection.catalog = catalog
            initialize(connection)
        }
    }

    internal fun poolAt(location: TenantDatabaseLocation): DruidDataSource {
        requireCatalog(location.databaseName)
        return pools[location.instanceKey] ?: throw IllegalArgumentException("未知 MySQL 实例 ${location.instanceKey}")
    }

    private fun requireInstance(key: String): MysqlInstanceProperties =
        configurations[key] ?: throw IllegalArgumentException("未知 MySQL 实例 $key")

    override fun close() {
        pools.values.forEach(DruidDataSource::close)
    }

    internal companion object {
        private val INSTANCE_KEY = Regex("[a-z][a-z0-9_-]{0,63}")
        private val CATALOG = Regex("[a-z][a-z0-9_]{0,63}")
        private val MYSQL_URL = Regex("(jdbc:mysql://[^/?]+)(?:/[^?]*)?(\\?.*)?")

        fun requireCatalog(name: String): String = name.also {
            require(CATALOG.matches(it)) { "MySQL 数据库名不合法" }
        }

        internal fun catalogUrl(url: String, catalog: String): String {
            requireCatalog(catalog)
            val parts = MYSQL_URL.matchEntire(url) ?: throw IllegalArgumentException("MySQL 实例 URL 不合法")
            val query = parts.groupValues[2].removePrefix("?").split('&').filter { it.isNotEmpty() }
                .filterNot { it.substringBefore('=').equals("cachePrepStmts", ignoreCase = true) }
            return parts.groupValues[1] + "/$catalog?" + (query + "cachePrepStmts=false").joinToString("&")
        }

        fun neutralUrl(url: String): String = catalogUrl(url, "information_schema")
    }
}
