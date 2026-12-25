package com.kmpc.identityaccess.infrastructure.catalog

import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.identityaccess.application.role.MigrateTenantRolesToTemplatesCmd
import com.kmpc.identityaccess.application.role.MigrateTenantRolesToTemplatesHandler
import com.kmpc.identityaccess.application.role.TenantRoleMigrationReport
import com.kmpc.identityaccess.infrastructure.autoconfigure.IdentityAccessAutoConfiguration
import com.kmpc.identityaccess.infrastructure.autoconfigure.IdentityProperties
import com.kmpc.platform.persistence.database.DatabaseInstanceRegistry
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.boot.Banner
import org.springframework.boot.SpringApplication
import org.springframework.boot.WebApplicationType
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Configuration
import javax.sql.DataSource
import kotlin.test.assertEquals

class IdentityStartupOrderTest {
    @Test
    fun `空目录启动时登记完成后才迁移且不依赖 Bean 注册顺序`() {
        val permutations = listOf(
            listOf(0, 1, 2), listOf(0, 2, 1), listOf(1, 0, 2),
            listOf(1, 2, 0), listOf(2, 0, 1), listOf(2, 1, 0),
        )
        for (permutation in permutations) {
            val steps = mutableListOf<String>()
            val resources = mock(PermissionResourceRegistrar::class.java)
            val templates = mock(RoleTemplateRegistrar::class.java)
            val migrate = mock(MigrateTenantRolesToTemplatesHandler::class.java)
            val dataSource = mock(DataSource::class.java)
            val databases = DefaultListableBeanFactory().getBeanProvider(DatabaseInstanceRegistry::class.java)
            val tenants = mock(TenantViewPort::class.java)
            val tenantId = 9000601L
            val command = MigrateTenantRolesToTemplatesCmd(tenantId = tenantId, dryRun = true)

            doAnswer {
                steps += "resources"
                null
            }.`when`(resources).register()
            doAnswer {
                assertEquals(listOf("resources"), steps)
                steps += "templates"
                null
            }.`when`(templates).register()
            doAnswer {
                assertEquals(listOf("resources", "templates"), steps)
                steps += "migration"
                TenantRoleMigrationReport(tenantId, true, emptyList(), emptyList(), emptyList())
            }.`when`(migrate).handle(command)

            val configuration = IdentityAccessAutoConfiguration()
            val properties = IdentityProperties().apply {
                roleTemplateMigration.tenants = tenantId.toString()
            }
            val runners = listOf(
                configuration.identityPermissionCatalogRegistrationRunner(resources),
                configuration.identityRoleTemplateRegistrationRunner(templates),
                configuration.identityRoleTemplateMigrationRunner(migrate, dataSource, properties, databases, tenants),
            )
            val application = SpringApplication(RunnerConfiguration::class.java).apply {
                setWebApplicationType(WebApplicationType.NONE)
                setBannerMode(Banner.Mode.OFF)
                setLogStartupInfo(false)
                addInitializers(ApplicationContextInitializer<ConfigurableApplicationContext> { context ->
                    permutation.forEach { index ->
                        context.beanFactory.registerSingleton("startupRunner$index", runners[index])
                    }
                })
            }

            application.run().use {
                assertEquals(listOf("resources", "templates", "migration"), steps, "注册顺序：$permutation")
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    class RunnerConfiguration
}
