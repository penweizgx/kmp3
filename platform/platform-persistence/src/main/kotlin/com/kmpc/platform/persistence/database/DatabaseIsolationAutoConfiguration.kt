package com.kmpc.platform.persistence.database

import com.kmpc.platform.persistence.jdbc.DruidDataSourceAutoConfiguration
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableCatalog
import com.kmpc.platform.persistence.tenant.TenantTableMetamodelValidator
import com.kmpc.platform.persistence.tenant.TenantTableRegistry
import com.kmpc.platform.persistence.tenant.TenantTableScope
import com.kmpc.platform.persistence.tenant.TenantTableValidationException
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.EntityManagerFactory
import jakarta.persistence.SharedCacheMode
import org.hibernate.cfg.JdbcSettings
import org.hibernate.cfg.SchemaToolingSettings
import org.hibernate.dialect.MySQLDialect
import org.springframework.beans.factory.InitializingBean
import org.springframework.beans.factory.ListableBeanFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.AutoConfigurationPackages
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer
import org.springframework.boot.jpa.autoconfigure.JpaProperties
import org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration
import org.springframework.boot.persistence.autoconfigure.EntityScanPackages
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.DependsOn
import org.springframework.context.annotation.Primary
import org.springframework.core.env.Environment
import org.springframework.core.io.ResourceLoader
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.orm.jpa.JpaTransactionManager
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean
import org.springframework.orm.jpa.SharedEntityManagerCreator
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypesScanner
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.EnableTransactionManagement
import org.springframework.transaction.support.TransactionSynchronizationManager
import javax.sql.DataSource

@AutoConfiguration(before = [DruidDataSourceAutoConfiguration::class, HibernateJpaAutoConfiguration::class, JdbcTemplateAutoConfiguration::class])
@ConditionalOnProperty(prefix = "kmpc.persistence.database-isolation", name = ["enabled"], havingValue = "true")
@EnableConfigurationProperties(DatabaseIsolationProperties::class, JpaProperties::class)
@EnableTransactionManagement
class DatabaseIsolationAutoConfiguration {
    @Bean
    fun databaseInstanceRegistry(properties: DatabaseIsolationProperties, environment: Environment): DatabaseInstanceRegistry =
        DatabaseInstanceRegistry(properties, environment)

    @Bean
    fun databaseMigrationService(
        registry: DatabaseInstanceRegistry,
        properties: DatabaseIsolationProperties,
    ): DatabaseMigrationService = DatabaseMigrationService(registry, properties)

    @Bean
    fun platformDatabaseInitializer(
        properties: DatabaseIsolationProperties,
        registry: DatabaseInstanceRegistry,
        migrationService: DatabaseMigrationService,
        resourceLoader: ResourceLoader,
    ): InitializingBean = InitializingBean {
        val legacySchema = properties.platformSchema
        if (!legacySchema.isNullOrBlank()) {
            // 保留 platform-schema 覆写路径，兼容既有定向 IT 只加载部分脚本的夹具配置。
            val resources = legacySchema.split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { resourceLoader.getResource(it) }
                .toTypedArray()
            if (resources.isNotEmpty()) {
                registry.provision(registry.platformLocation()) { connection ->
                    ResourceDatabasePopulator(*resources).populate(connection)
                }
            }
        } else if (properties.autoMigratePlatformOnStartup) {
            migrationService.migratePlatformOrThrow()
        }
    }

    @Bean(name = ["platformDataSource", "dataSource"])
    @Primary
    fun platformDataSource(registry: DatabaseInstanceRegistry): DataSource = CatalogDataSource(registry, "p_") {
        CatalogDataSource.Selection(registry.platformLocation())
    }

    @Bean
    fun tenantDataSource(
        registry: DatabaseInstanceRegistry,
        resolver: ObjectProvider<TenantDatabaseLocationResolver>,
    ): DataSource = CatalogDataSource(registry, "t_") {
        val tenantId = TenantContext.require()
        val location = checkNotNull(resolver.`object`.resolve(tenantId)) { "租户 $tenantId 没有可用的数据库地址" }
        check(location == registry.tenantLocation(tenantId, location.instanceKey)) { "租户 $tenantId 的数据库地址不合法" }
        CatalogDataSource.Selection(location, tenantId)
    }

    @Bean(name = ["platformJdbcTemplate", "jdbcTemplate"])
    @Primary
    fun platformJdbcTemplate(@Qualifier("platformDataSource") dataSource: DataSource): JdbcTemplate = JdbcTemplate(dataSource)

    @Bean
    fun tenantJdbcTemplate(@Qualifier("tenantDataSource") dataSource: DataSource): JdbcTemplate = JdbcTemplate(dataSource)

    @Bean(name = ["platformEntityManagerFactory", "entityManagerFactory"])
    @Primary
    @DependsOn("platformDatabaseInitializer")
    fun platformEntityManagerFactory(
        @Qualifier("platformDataSource") dataSource: DataSource,
        units: DatabaseManagedTypes,
        jpa: JpaProperties,
        customizers: ObjectProvider<HibernatePropertiesCustomizer>,
    ): LocalContainerEntityManagerFactoryBean = entityManagerFactory("platform", dataSource, units.platform, jpa, customizers)

    @Bean
    fun tenantEntityManagerFactory(
        @Qualifier("tenantDataSource") dataSource: DataSource,
        units: DatabaseManagedTypes,
        jpa: JpaProperties,
        customizers: ObjectProvider<HibernatePropertiesCustomizer>,
    ): LocalContainerEntityManagerFactoryBean = entityManagerFactory("tenant", dataSource, units.tenant, jpa, customizers)

    @Bean(name = ["platformEntityManager", "entityManager"])
    @Primary
    fun platformEntityManager(@Qualifier("platformEntityManagerFactory") factory: EntityManagerFactory): EntityManager =
        SharedEntityManagerCreator.createSharedEntityManager(factory)

    @Bean
    fun tenantEntityManager(@Qualifier("tenantEntityManagerFactory") factory: EntityManagerFactory): EntityManager =
        SharedEntityManagerCreator.createSharedEntityManager(factory)

    @Bean(name = ["platformTransactionManager", "transactionManager"])
    @Primary
    fun platformTransactionManager(
        @Qualifier("platformEntityManagerFactory") factory: EntityManagerFactory,
        @Qualifier("tenantEntityManagerFactory") otherFactory: EntityManagerFactory,
    ): JpaTransactionManager = LocalDatabaseTransactionManager(factory, otherFactory)

    @Bean
    fun tenantTransactionManager(
        @Qualifier("tenantEntityManagerFactory") factory: EntityManagerFactory,
        @Qualifier("platformEntityManagerFactory") otherFactory: EntityManagerFactory,
    ): JpaTransactionManager = LocalDatabaseTransactionManager(factory, otherFactory)

    @Bean
    fun databaseManagedTypes(beanFactory: ListableBeanFactory, resourceLoader: ResourceLoader): DatabaseManagedTypes {
        val packages = EntityScanPackages.get(beanFactory).packageNames.ifEmpty { AutoConfigurationPackages.get(beanFactory) }
        val scanned = PersistenceManagedTypesScanner(resourceLoader).scan(*packages.toTypedArray())
        val platform = mutableListOf<String>()
        val tenant = mutableListOf<String>()
        for (className in scanned.managedClassNames) {
            val type = Class.forName(className, false, resourceLoader.classLoader)
            if (!type.isAnnotationPresent(Entity::class.java)) {
                platform += className
                tenant += className
                continue
            }
            when (type.getAnnotation(TenantTable::class.java)?.scope) {
                TenantTableScope.PLATFORM -> platform += className
                TenantTableScope.TENANT -> tenant += className
                null -> throw TenantTableValidationException("实体 $className 缺少 @TenantTable")
            }
        }
        return DatabaseManagedTypes(
            PersistenceManagedTypes.of(platform, scanned.managedPackages),
            PersistenceManagedTypes.of(tenant, scanned.managedPackages),
        )
    }

    @Bean
    fun tenantTableCatalog(@Qualifier("tenantEntityManagerFactory") factory: EntityManagerFactory): TenantTableCatalog =
        TenantTableCatalog(factory)

    @Bean
    fun tenantTableMetamodelValidator(
        @Qualifier("tenantEntityManagerFactory") factory: EntityManagerFactory,
    ): TenantTableMetamodelValidator = TenantTableMetamodelValidator(factory)

    @Bean
    fun platformTableMetamodelValidator(
        @Qualifier("platformEntityManagerFactory") factory: EntityManagerFactory,
    ): TenantTableMetamodelValidator = TenantTableMetamodelValidator(factory)

    @Bean
    fun tenantTableRegistry(catalog: TenantTableCatalog): TenantTableRegistry = TenantTableRegistry(catalog)

    private fun entityManagerFactory(
        unitName: String,
        source: DataSource,
        managedTypes: PersistenceManagedTypes,
        jpa: JpaProperties,
        customizers: ObjectProvider<HibernatePropertiesCustomizer>,
    ): LocalContainerEntityManagerFactoryBean {
        val settings = jpa.properties.toMutableMap<String, Any>()
        customizers.orderedStream().forEach { it.customize(settings) }
        settings[JdbcSettings.DIALECT] = MySQLDialect::class.java.name
        settings[JdbcSettings.ALLOW_METADATA_ON_BOOT] = false
        settings[SchemaToolingSettings.HBM2DDL_AUTO] = "none"

        return LocalContainerEntityManagerFactoryBean().apply {
            setPersistenceUnitName(unitName)
            setDataSource(source)
            setManagedTypes(managedTypes)
            setSharedCacheMode(SharedCacheMode.NONE)
            jpaVendorAdapter = HibernateJpaVendorAdapter()
            setJpaPropertyMap(settings)
        }
    }
}

data class DatabaseManagedTypes(val platform: PersistenceManagedTypes, val tenant: PersistenceManagedTypes)

private class LocalDatabaseTransactionManager(
    factory: EntityManagerFactory,
    private val otherFactory: EntityManagerFactory,
) : JpaTransactionManager(factory) {
    override fun doBegin(transaction: Any, definition: TransactionDefinition) {
        check(!TransactionSynchronizationManager.hasResource(otherFactory)) { "一个业务事务只能访问一个数据库" }
        super.doBegin(transaction, definition)
    }
}
