package com.kmpc.accesslog.infrastructure.autoconfigure

import com.kmpc.accesslog.application.issue.AccessLogIssueService
import com.kmpc.accesslog.application.port.AccessLogHourlyStatPort
import com.kmpc.accesslog.application.port.AccessLogIssueRepositoryPort
import com.kmpc.accesslog.application.port.AccessLogQueryPort
import com.kmpc.accesslog.application.port.AccessLogWriterPort
import com.kmpc.accesslog.application.port.GitHubIssueClientPort
import com.kmpc.accesslog.application.port.IpRegionLookupPort
import com.kmpc.accesslog.application.query.AccessLogQueryService
import com.kmpc.accesslog.domain.ClientIpResolver
import com.kmpc.accesslog.domain.RequestParamSanitizer
import com.kmpc.accesslog.infrastructure.async.AccessLogHourlyAggregationJob
import com.kmpc.accesslog.infrastructure.async.AccessLogRetentionJob
import com.kmpc.accesslog.infrastructure.async.AsyncAccessLogDispatcher
import com.kmpc.accesslog.infrastructure.github.GitHubAppIssueClient
import com.kmpc.accesslog.infrastructure.github.GitHubAppProperties
import com.kmpc.accesslog.infrastructure.ip2region.Ip2RegionLookupService
import com.kmpc.accesslog.infrastructure.persistence.JdbcAccessLogHourlyStatRepository
import com.kmpc.accesslog.infrastructure.persistence.JdbcAccessLogIssueRepository
import com.kmpc.accesslog.infrastructure.persistence.JdbcAccessLogRepository
import com.kmpc.accesslog.infrastructure.resource.AccessLogResourceCatalog
import com.kmpc.accesslog.infrastructure.web.AccessLogFilter
import com.kmpc.contracts.port.ResourceCatalogPort
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.core.Ordered
import org.springframework.core.io.ResourceLoader
import org.springframework.jdbc.core.JdbcTemplate

@AutoConfiguration(
    afterName = [
        "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration",
        "com.kmpc.platform.persistence.database.DatabaseIsolationAutoConfiguration",
        "com.kmpc.platform.persistence.tenant.TenantRoutingAutoConfiguration",
    ],
)
@EnableConfigurationProperties(AccessLogProperties::class, GitHubAppProperties::class)
class AccessLogAutoConfiguration {

    @Bean
    fun accessLogResourceCatalog(): ResourceCatalogPort = AccessLogResourceCatalog()

    @Bean
    @ConditionalOnMissingBean
    fun clientIpResolver(properties: AccessLogProperties): ClientIpResolver =
        ClientIpResolver(properties.trustedProxies)

    @Bean
    @ConditionalOnMissingBean
    fun requestParamSanitizer(properties: AccessLogProperties): RequestParamSanitizer =
        RequestParamSanitizer(
            sensitiveFields = properties.sensitiveFields,
            maxQueryLength = properties.maxQueryLength,
            maxBodyLength = properties.maxBodyLength,
        )

    @Bean
    @ConditionalOnMissingBean(IpRegionLookupPort::class)
    fun ipRegionLookupPort(
        ipResolver: ClientIpResolver,
        resourceLoader: ResourceLoader,
        properties: AccessLogProperties,
    ): IpRegionLookupPort =
        Ip2RegionLookupService.fromResource(ipResolver, resourceLoader, properties.ip2region.xdbPath)

    @Bean
    @ConditionalOnBean(name = ["platformJdbcTemplate"])
    @ConditionalOnMissingBean(JdbcAccessLogRepository::class)
    fun jdbcAccessLogRepository(
        @Qualifier("platformJdbcTemplate") platformJdbcTemplate: JdbcTemplate,
    ): JdbcAccessLogRepository = JdbcAccessLogRepository(platformJdbcTemplate)

    @Bean
    @ConditionalOnBean(name = ["platformJdbcTemplate"])
    @ConditionalOnMissingBean(JdbcAccessLogHourlyStatRepository::class)
    fun jdbcAccessLogHourlyStatRepository(
        @Qualifier("platformJdbcTemplate") platformJdbcTemplate: JdbcTemplate,
    ): JdbcAccessLogHourlyStatRepository = JdbcAccessLogHourlyStatRepository(platformJdbcTemplate)

    @Bean
    @ConditionalOnBean(name = ["platformJdbcTemplate"])
    @ConditionalOnMissingBean(JdbcAccessLogIssueRepository::class)
    fun jdbcAccessLogIssueRepository(
        @Qualifier("platformJdbcTemplate") platformJdbcTemplate: JdbcTemplate,
    ): JdbcAccessLogIssueRepository = JdbcAccessLogIssueRepository(platformJdbcTemplate)

    @Bean
    @ConditionalOnMissingBean(GitHubIssueClientPort::class)
    fun gitHubAppIssueClient(
        properties: GitHubAppProperties,
        resourceLoader: ResourceLoader,
    ): GitHubIssueClientPort = GitHubAppIssueClient(properties, resourceLoader)

    @Bean
    @ConditionalOnBean(AccessLogQueryPort::class, AccessLogIssueRepositoryPort::class)
    @ConditionalOnMissingBean
    fun accessLogIssueService(
        queryPort: AccessLogQueryPort,
        issueRepository: AccessLogIssueRepositoryPort,
        githubClient: GitHubIssueClientPort,
        properties: GitHubAppProperties,
    ): AccessLogIssueService = AccessLogIssueService(
        accessLogQueryPort = queryPort,
        issueRepository = issueRepository,
        githubClient = githubClient,
        enabled = properties.enabled,
        allowedRepos = properties.allowedRepos,
    )

    @Bean
    @ConditionalOnBean(AccessLogQueryPort::class)
    @ConditionalOnMissingBean
    fun accessLogQueryService(
        queryPort: AccessLogQueryPort,
        hourlyStatPort: ObjectProvider<AccessLogHourlyStatPort>,
        properties: AccessLogProperties,
    ): AccessLogQueryService =
        AccessLogQueryService(
            queryPort = queryPort,
            hourlyStatPort = hourlyStatPort.ifAvailable,
            riskThresholds = properties.risk.toThresholds(),
        )

    @Bean
    @ConditionalOnBean(AccessLogHourlyStatPort::class)
    @ConditionalOnProperty(
        prefix = "kmpc.access-log",
        name = ["hourly-aggregation-enabled"],
        havingValue = "true",
        matchIfMissing = true,
    )
    @ConditionalOnMissingBean
    fun accessLogHourlyAggregationJob(
        hourlyStatPort: AccessLogHourlyStatPort,
        properties: AccessLogProperties,
    ): AccessLogHourlyAggregationJob = AccessLogHourlyAggregationJob(
        hourlyStatPort = hourlyStatPort,
        lookbackHours = properties.hourlyAggregationLookbackHours,
    )

    @Bean
    @ConditionalOnBean(AccessLogWriterPort::class)
    @ConditionalOnProperty(prefix = "kmpc.access-log", name = ["enabled"], havingValue = "true", matchIfMissing = true)
    @ConditionalOnMissingBean
    fun asyncAccessLogDispatcher(
        writer: AccessLogWriterPort,
        properties: AccessLogProperties,
    ): AsyncAccessLogDispatcher = AsyncAccessLogDispatcher(
        writer = writer,
        queueCapacity = properties.queueCapacity,
        batchSize = properties.batchSize,
        flushIntervalMs = properties.flushIntervalMs,
    )

    @Bean
    @ConditionalOnBean(AccessLogWriterPort::class)
    @ConditionalOnProperty(prefix = "kmpc.access-log", name = ["retention-enabled"], havingValue = "true", matchIfMissing = true)
    @ConditionalOnMissingBean
    fun accessLogRetentionJob(
        writer: AccessLogWriterPort,
        properties: AccessLogProperties,
    ): AccessLogRetentionJob = AccessLogRetentionJob(
        writer = writer,
        retentionDays = properties.retentionDays,
        batchLimit = properties.retentionBatchLimit,
    )

    @Bean
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnBean(AsyncAccessLogDispatcher::class)
    @ConditionalOnProperty(prefix = "kmpc.access-log", name = ["enabled"], havingValue = "true", matchIfMissing = true)
    fun accessLogFilterRegistration(
        dispatcher: AsyncAccessLogDispatcher,
        ipResolver: ClientIpResolver,
        ipRegionLookup: IpRegionLookupPort,
        paramSanitizer: RequestParamSanitizer,
        properties: AccessLogProperties,
    ): FilterRegistrationBean<AccessLogFilter> {
        val filter = AccessLogFilter(
            dispatcher = dispatcher,
            ipResolver = ipResolver,
            ipRegionLookup = ipRegionLookup,
            paramSanitizer = paramSanitizer,
            bodyCacheLimitBytes = properties.bodyCacheLimitBytes,
            slowThresholdMs = properties.slowThresholdMs,
            excludePaths = properties.excludePaths,
            skipBodyPaths = properties.skipBodyPaths,
        )
        return FilterRegistrationBean(filter).apply {
            order = Ordered.HIGHEST_PRECEDENCE + 10
            addUrlPatterns("/api/*")
        }
    }
}
