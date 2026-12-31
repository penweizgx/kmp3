package com.kmpc.accesslog.api

import com.kmpc.accesslog.application.issue.AccessLogIssueService
import com.kmpc.accesslog.application.query.AccessLogQueryService
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.context.annotation.Bean

@AutoConfiguration(
    afterName = ["com.kmpc.accesslog.infrastructure.autoconfigure.AccessLogAutoConfiguration"],
)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnBean(AccessLogQueryService::class)
class AccessLogApiAutoConfiguration {

    @Bean
    fun platformAccessLogController(queryService: AccessLogQueryService): PlatformAccessLogController =
        PlatformAccessLogController(queryService)

    @Bean
    fun tenantAccessLogController(queryService: AccessLogQueryService): TenantAccessLogController =
        TenantAccessLogController(queryService)

    @Bean
    @ConditionalOnBean(AccessLogIssueService::class)
    fun platformIssueController(issueService: AccessLogIssueService): PlatformIssueController =
        PlatformIssueController(issueService)
}
