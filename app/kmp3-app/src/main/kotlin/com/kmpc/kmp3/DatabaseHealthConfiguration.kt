package com.kmpc.kmp3

import javax.sql.DataSource
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.jdbc.health.DataSourceHealthIndicator
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("kmpc.persistence.database-isolation.enabled", havingValue = "true")
class DatabaseHealthConfiguration {
    // 健康端点没有租户上下文，平台库探测也不能被单个租户库的故障拖垮。
    @Bean
    @ConditionalOnProperty("management.health.db.enabled", matchIfMissing = true, havingValue = "true")
    fun dbHealthContributor(@Qualifier("platformDataSource") dataSource: DataSource): DataSourceHealthIndicator =
        DataSourceHealthIndicator(dataSource, "SELECT 1")
}
