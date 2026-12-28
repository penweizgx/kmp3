package com.kmpc.accesslog.infrastructure.autoconfigure

import com.kmpc.accesslog.domain.ClientIpResolver
import com.kmpc.accesslog.domain.RequestParamSanitizer
import com.kmpc.accesslog.infrastructure.web.AccessLogFilter
import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties(prefix = "kmpc.access-log")
data class AccessLogProperties(
    val enabled: Boolean = true,
    val retentionEnabled: Boolean = true,
    val retentionDays: Int = 30,
    val retentionBatchLimit: Int = 5_000,
    val slowThresholdMs: Int = 1_000,
    val maxQueryLength: Int = 1_024,
    val maxBodyLength: Int = 2_000,
    val bodyCacheLimitBytes: Int = 4_096,
    val queueCapacity: Int = 10_000,
    val batchSize: Int = 200,
    val flushIntervalMs: Long = 1_000L,
    val trustedProxies: List<String> = ClientIpResolver.DEFAULT_TRUSTED_PROXIES,
    val excludePaths: List<String> = AccessLogFilter.DEFAULT_EXCLUDE_PATHS,
    val skipBodyPaths: List<String> = emptyList(),
    val sensitiveFields: List<String> = RequestParamSanitizer.DEFAULT_SENSITIVE_FIELDS,
    val ip2region: Ip2RegionProperties = Ip2RegionProperties(),
) {
    data class Ip2RegionProperties(
        val xdbPath: String = "classpath:ip2region/ip2region.xdb",
    )
}
