package com.kmpc.platform.persistence.jdbc

import com.alibaba.druid.pool.DruidDataSource
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
import org.springframework.context.annotation.Bean
import javax.sql.DataSource

/**
 * Druid 连接池自动装配（开发、测试、生产共用同一个实现）。
 *
 * 为什么手动装配而不是用 `druid-spring-boot-3-starter`：该 starter 依赖 Spring Boot 3 的包结构
 * （`DataSourceProperties` 等已迁到 `org.springframework.boot.jdbc.autoconfigure`），
 * 与 Spring Boot 4 不兼容，因此这里直接注册 `DruidDataSource`。
 *
 * 为什么放在平台模块而不是组合根：连接池是**所有**使用方（应用、各模块测试）的共同基座，
 * 放在这里可以保证"开发用 Druid、测试用 Hikari"这类行为漂移不再出现——
 * 连接校验、prepared statement 缓存等池层行为在测试与生产之间保持一致。
 *
 * 参数绑定沿用 `spring.datasource.druid.*` 前缀（与 Druid starter 的惯例一致）；
 * `spring.datasource.url/username/password/driver-class-name` 走 Spring Boot 的标准前缀，
 * 便于与 `spring.config.import` 共享的测试配置保持一致。
 */
@AutoConfiguration(before = [DataSourceAutoConfiguration::class])
@ConditionalOnClass(DruidDataSource::class)
@ConditionalOnProperty(prefix = "spring.datasource", name = ["url"])
class DruidDataSourceAutoConfiguration {

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(DataSource::class)
    @ConfigurationProperties("spring.datasource.druid")
    fun druidDataSource(
        @Value("\${spring.datasource.url}") url: String,
        @Value("\${spring.datasource.username:}") username: String,
        @Value("\${spring.datasource.password:}") password: String,
        @Value("\${spring.datasource.driver-class-name:}") driverClassName: String,
    ): DataSource {
        val dataSource = DruidDataSource()
        dataSource.url = url
        dataSource.username = username
        dataSource.password = password
        if (driverClassName.isNotBlank()) {
            dataSource.driverClassName = driverClassName
        }
        return dataSource
    }
}
