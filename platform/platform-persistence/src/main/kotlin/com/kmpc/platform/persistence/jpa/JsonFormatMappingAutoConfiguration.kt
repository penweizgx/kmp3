package com.kmpc.platform.persistence.jpa

import org.hibernate.cfg.MappingSettings
import org.hibernate.type.format.jackson.Jackson3JsonFormatMapper
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer
import org.springframework.context.annotation.Bean
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule

/** 固定使用带 Kotlin 支持的 Jackson 3，保留 Hibernate 的 JSON 兼容默认值及模块发现规则。 */
@AutoConfiguration
@ConditionalOnClass(Jackson3JsonFormatMapper::class, KotlinModule::class)
class JsonFormatMappingAutoConfiguration {

    /** 仅提供默认值，使用方的同名 Bean 或显式 Hibernate 属性优先。 */
    @Bean
    @ConditionalOnMissingBean(name = ["jsonFormatMapperCustomizer"])
    fun jsonFormatMapperCustomizer(): HibernatePropertiesCustomizer = HibernatePropertiesCustomizer { properties ->
        if (!properties.containsKey(MappingSettings.JSON_FORMAT_MAPPER)) {
            properties[MappingSettings.JSON_FORMAT_MAPPER] = Jackson3JsonFormatMapper(
                JsonMapper.builderWithJackson2Defaults()
                    .findAndAddModules(Jackson3JsonFormatMapper::class.java.classLoader)
                    .addModule(KotlinModule.Builder().build())
                    .build(),
            )
        }
    }
}
