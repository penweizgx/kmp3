package com.kmpc.platform.persistence.jpa

import com.kmpc.platform.persistence.tenant.DruidTenantStatementInspector
import com.kmpc.platform.persistence.tenant.TenantRoutingAutoConfiguration
import jakarta.persistence.EntityManagerFactory
import jakarta.persistence.metamodel.Metamodel
import org.hibernate.cfg.MappingSettings
import org.hibernate.type.format.jackson.Jackson3JsonFormatMapper
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.time.LocalDate
import java.util.function.Supplier
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JsonFormatMappingAutoConfigurationTest {
    private val runner = ApplicationContextRunner().withConfiguration(
        AutoConfigurations.of(JsonFormatMappingAutoConfiguration::class.java),
    )

    private val value = StoredPayload(
        actorId = 9007199254740993,
        name = "操作人",
        date = LocalDate.of(2026, 11, 25),
        occurredAt = Instant.parse("2026-11-25T08:30:00.123456Z"),
        action = StoredAction.CORRECT,
        note = null,
    )

    @Test
    fun `无显式属性时自动配置提供与既有无参映射器兼容的持久化格式`() {
        runner.run { context ->
            assertNull(context.startupFailure)
            val properties = mutableMapOf<String, Any>()
            context.getBean(HibernatePropertiesCustomizer::class.java).customize(properties)
            val mapper = assertIs<Jackson3JsonFormatMapper>(properties[MappingSettings.JSON_FORMAT_MAPPER])
            val existingMapper = Jackson3JsonFormatMapper()
            val oldJson = existingMapper.toString(value, StoredPayload::class.java)
            val newJson = mapper.toString(value, StoredPayload::class.java)
            val treeReader = JsonMapper.builder().build()
            val oldTree = treeReader.readTree(oldJson)
            assertEquals(oldTree, treeReader.readTree(newJson))
            assertTrue(oldTree.get("date").isArray)
            assertTrue(oldTree.get("occurredAt").isNumber)
            assertEquals("CORRECT", oldTree.get("action").asString())
            assertTrue(oldTree.get("note").isNull)
            assertEquals(value, mapper.fromString<StoredPayload>(oldJson, StoredPayload::class.java))
            assertEquals(value, existingMapper.fromString<StoredPayload>(newJson, StoredPayload::class.java))
        }
    }

    @Test
    fun `默认映射器保留既有 unknown 和非空字段拒绝以及 primitive null 语义`() {
        runner.run { context ->
            val properties = mutableMapOf<String, Any>()
            context.getBean(HibernatePropertiesCustomizer::class.java).customize(properties)
            val mapper = assertIs<Jackson3JsonFormatMapper>(properties[MappingSettings.JSON_FORMAT_MAPPER])
            val existingMapper = Jackson3JsonFormatMapper()
            val valid = existingMapper.toString(value, StoredPayload::class.java)
            val unknown = valid.dropLast(1) + ",\"unknownField\":true}"
            val missingName = valid.replace("\"name\":\"操作人\"", "\"name\":null")
            val nullActor = valid.replace("\"actorId\":9007199254740993", "\"actorId\":null")
            for (reader in listOf(existingMapper, mapper)) {
                assertFailsWith<IllegalArgumentException> {
                    reader.fromString<StoredPayload>(unknown, StoredPayload::class.java)
                }
                assertFailsWith<IllegalArgumentException> {
                    reader.fromString<StoredPayload>(missingName, StoredPayload::class.java)
                }
                assertEquals(0L, reader.fromString<StoredPayload>(nullActor, StoredPayload::class.java).actorId)
            }
        }
    }

    @Test
    fun `两个默认 customizer 与无关 customizer 共存且不会关闭租户路由`() {
        routingRunner().withUserConfiguration(UnrelatedCustomizer::class.java).run { context ->
            assertNull(context.startupFailure)
            assertTrue(context.containsBean("tenantStatementInspectorCustomizer"))
            assertTrue(context.containsBean("jsonFormatMapperCustomizer"))
            val properties = mutableMapOf<String, Any>()
            context.getBeansOfType(HibernatePropertiesCustomizer::class.java).values.forEach { it.customize(properties) }
            assertEquals(DruidTenantStatementInspector::class.java.name, properties[INSPECTOR])
            assertIs<Jackson3JsonFormatMapper>(properties[MappingSettings.JSON_FORMAT_MAPPER])
            assertEquals(true, properties[UNRELATED])
        }
    }

    @Test
    fun `显式 Hibernate 属性不会被任一默认 customizer 覆盖`() {
        routingRunner().run { context ->
            val explicitMapper = Jackson3JsonFormatMapper()
            val explicitInspector = Any()
            val properties = mutableMapOf<String, Any>(
                MappingSettings.JSON_FORMAT_MAPPER to explicitMapper,
                INSPECTOR to explicitInspector,
            )
            context.getBeansOfType(HibernatePropertiesCustomizer::class.java).values.forEach { it.customize(properties) }
            assertSame(explicitMapper, properties[MappingSettings.JSON_FORMAT_MAPPER])
            assertSame(explicitInspector, properties[INSPECTOR])
        }
    }

    @Test
    fun `同名 JSON customizer 替换默认时租户路由仍自动挂载`() {
        routingRunner().withUserConfiguration(JsonCustomizerOverride::class.java).run { context ->
            assertNull(context.startupFailure)
            val properties = mutableMapOf<String, Any>()
            val customizers = context.getBeansOfType(HibernatePropertiesCustomizer::class.java)
            assertEquals(setOf("jsonFormatMapperCustomizer", "tenantStatementInspectorCustomizer"), customizers.keys)
            customizers.values.forEach { it.customize(properties) }
            assertEquals("explicit-json", properties[MappingSettings.JSON_FORMAT_MAPPER])
            assertEquals(DruidTenantStatementInspector::class.java.name, properties[INSPECTOR])
        }
    }

    @Test
    fun `同名租户 customizer 替换默认时 JSON 默认仍存在`() {
        routingRunner().withUserConfiguration(TenantCustomizerOverride::class.java).run { context ->
            assertNull(context.startupFailure)
            val properties = mutableMapOf<String, Any>()
            context.getBeansOfType(HibernatePropertiesCustomizer::class.java).values.forEach { it.customize(properties) }
            assertEquals("explicit-inspector", properties[INSPECTOR])
            assertIs<Jackson3JsonFormatMapper>(properties[MappingSettings.JSON_FORMAT_MAPPER])
        }
    }

    private fun routingRunner() = runner
        .withConfiguration(AutoConfigurations.of(TenantRoutingAutoConfiguration::class.java))
        .withBean(EntityManagerFactory::class.java, Supplier {
            val factory = Mockito.mock(EntityManagerFactory::class.java)
            val metamodel = Mockito.mock(Metamodel::class.java)
            Mockito.`when`(metamodel.managedTypes).thenReturn(emptySet())
            Mockito.`when`(factory.metamodel).thenReturn(metamodel)
            factory
        })

    @Configuration(proxyBeanMethods = false)
    class UnrelatedCustomizer {
        @Bean
        fun unrelatedHibernateCustomizer(): HibernatePropertiesCustomizer = HibernatePropertiesCustomizer {
            it[UNRELATED] = true
        }
    }

    @Configuration(proxyBeanMethods = false)
    class JsonCustomizerOverride {
        @Bean
        fun jsonFormatMapperCustomizer(): HibernatePropertiesCustomizer = HibernatePropertiesCustomizer {
            it[MappingSettings.JSON_FORMAT_MAPPER] = "explicit-json"
        }
    }

    @Configuration(proxyBeanMethods = false)
    class TenantCustomizerOverride {
        @Bean
        fun tenantStatementInspectorCustomizer(): HibernatePropertiesCustomizer = HibernatePropertiesCustomizer {
            it[INSPECTOR] = "explicit-inspector"
        }
    }

    data class StoredPayload(
        val actorId: Long,
        val name: String,
        val date: LocalDate,
        val occurredAt: Instant,
        val action: StoredAction,
        val note: String?,
    )

    enum class StoredAction {
        CORRECT;

        override fun toString(): String = name.lowercase()
    }

    companion object {
        private const val INSPECTOR = "hibernate.session_factory.statement_inspector"
        private const val UNRELATED = "test.unrelated.customizer"
    }
}
