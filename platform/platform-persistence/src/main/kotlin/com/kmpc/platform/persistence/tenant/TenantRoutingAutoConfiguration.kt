package com.kmpc.platform.persistence.tenant

import jakarta.persistence.EntityManagerFactory
import jakarta.persistence.EntityManager
import javax.sql.DataSource
import org.aspectj.lang.annotation.Aspect
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.springframework.beans.factory.config.BeanFactoryPostProcessor
import org.springframework.beans.factory.support.BeanDefinitionRegistry
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.orm.jpa.SharedEntityManagerCreator

/**
 * 租户路由基座自动装配。
 *
 * 注册三项启动期能力，应用无需在自身包扫描路径下显式声明：
 * - [TenantTableMetamodelValidator]：校验全部 `@Entity` 的 `@TenantTable` 声明与表名前缀（修 V1 P0-5）。
 * - [WithoutTenantRoutingAspect]：赋予 [WithoutTenantRouting] 注解免路由语义。
 * - `HibernatePropertiesCustomizer`：自动挂载 [DruidTenantStatementInspector]。
 *
 * 本类通过 `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports` 注册，
 * 因此使用方（组合根 / 限界上下文模块）只要依赖本模块即自动生效。
 */
@AutoConfiguration
@ConditionalOnClass(SessionFactoryImplementor::class, EntityManagerFactory::class)
@ConditionalOnProperty(prefix = "kmpc.persistence.database-isolation", name = ["enabled"], havingValue = "false", matchIfMissing = true)
class TenantRoutingAutoConfiguration {

    @Bean(name = ["entityManager", "platformEntityManager", "tenantEntityManager"])
    @ConditionalOnMissingBean(EntityManager::class)
    fun legacySharedEntityManager(factory: EntityManagerFactory): EntityManager =
        SharedEntityManagerCreator.createSharedEntityManager(factory)

    companion object {
        @Bean
        @JvmStatic
        fun legacyDatabaseAliases(): BeanFactoryPostProcessor = BeanFactoryPostProcessor { beanFactory ->
            val registry = beanFactory as BeanDefinitionRegistry
            beanFactory.getBeanNamesForType(DataSource::class.java, true, false).singleOrNull()?.let {
                registry.registerAlias(it, "platformDataSource")
                registry.registerAlias(it, "tenantDataSource")
            }
            for (name in listOf("transactionManager", "entityManagerFactory", "jdbcTemplate")) {
                val suffix = name.replaceFirstChar(Char::uppercaseChar)
                registry.registerAlias(name, "platform$suffix")
                registry.registerAlias(name, "tenant$suffix")
            }
        }

        private const val STATEMENT_INSPECTOR_PROPERTY = "hibernate.session_factory.statement_inspector"
    }

    @Bean
    @ConditionalOnMissingBean
    fun tenantTableCatalog(
        entityManagerFactory: EntityManagerFactory,
    ): TenantTableCatalog = TenantTableCatalog(entityManagerFactory)

    @Bean
    @ConditionalOnMissingBean
    fun tenantTableMetamodelValidator(
        entityManagerFactory: EntityManagerFactory,
    ): TenantTableMetamodelValidator = TenantTableMetamodelValidator(entityManagerFactory)

    /**
     * 租户分表注册表：租户开通时"该克隆哪些表"的事实来源（由元模型推导，Phase 0.7）。
     *
     * 注意它**不是**校验器：校验器在启动期拒绝错标，本类在开通时回答清单。
     * 两者共用元模型采集，因此"标了注解"与"会被建表"必然一致。
     */
    @Bean
    @ConditionalOnMissingBean
    fun tenantTableRegistry(catalog: TenantTableCatalog): TenantTableRegistry = TenantTableRegistry(catalog)

    @Bean
    @ConditionalOnClass(Aspect::class)
    @ConditionalOnMissingBean
    fun withoutTenantRoutingAspect(): WithoutTenantRoutingAspect = WithoutTenantRoutingAspect()

    /**
     * 自动挂载租户 SQL 改写入口。
     *
     * 原先要求每个使用方在配置里写死
     * `spring.jpa.properties.hibernate.session_factory.statement_inspector=...`：
     * 漏写不会报错，只会**静默地不做租户路由**（最危险的失效模式）。改为基座自动装配后，
     * 有 Hibernate 就有租户路由；如确有需要，使用方仍可用同名属性显式覆盖。
     */
    @Bean
    @ConditionalOnMissingBean(name = ["tenantStatementInspectorCustomizer"])
    fun tenantStatementInspectorCustomizer(): HibernatePropertiesCustomizer =
        HibernatePropertiesCustomizer { properties ->
            if (!properties.containsKey(STATEMENT_INSPECTOR_PROPERTY)) {
                properties[STATEMENT_INSPECTOR_PROPERTY] = DruidTenantStatementInspector::class.java.name
            }
        }

}
