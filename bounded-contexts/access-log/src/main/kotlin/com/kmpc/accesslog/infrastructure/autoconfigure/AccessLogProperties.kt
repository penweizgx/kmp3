package com.kmpc.accesslog.infrastructure.autoconfigure

import com.kmpc.accesslog.domain.ClientIpResolver
import com.kmpc.accesslog.domain.RequestParamSanitizer
import com.kmpc.accesslog.domain.RiskThresholds
import com.kmpc.accesslog.infrastructure.web.AccessLogFilter
import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties(prefix = "kmpc.access-log")
data class AccessLogProperties(
    val enabled: Boolean = true,
    val retentionEnabled: Boolean = true,
    val retentionDays: Int = 30,
    val retentionBatchLimit: Int = 5_000,
    val hourlyAggregationEnabled: Boolean = true,
    val hourlyAggregationCron: String = "0 5 * * * *",
    val hourlyAggregationLookbackHours: Int = 2,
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
    val risk: RiskProperties = RiskProperties(),
) {
    data class Ip2RegionProperties(
        val xdbPath: String = "classpath:ip2region/ip2region.xdb",
    )

    data class RiskProperties(
        val authFailThreshold: Long = 10L,
        val scan404Threshold: Long = 20L,
        val forbiddenThreshold: Long = 5L,
        val crossTenantProbeThreshold: Long = 1L,
        val highQpsThreshold: Double = 5.0,
        val highQpsMinRequests: Long = 100L,
        val latencyWindowMinutes: Int = 5,
        val latencyDegradationSlowRatioThreshold: Double = 0.20,
        val latencyDegradationMinRequests: Long = 20L,
        val latencyDegradationRatioMultiplier: Double = 2.0,
        val latencyDegradationMinP95Ms: Int = 500,
    ) {
        fun toThresholds(): RiskThresholds = RiskThresholds(
            authFailThreshold = authFailThreshold,
            scan404Threshold = scan404Threshold,
            forbiddenThreshold = forbiddenThreshold,
            crossTenantProbeThreshold = crossTenantProbeThreshold,
            highQpsThreshold = highQpsThreshold,
            highQpsMinRequests = highQpsMinRequests,
            latencyWindowMinutes = latencyWindowMinutes,
            latencyDegradationSlowRatioThreshold = latencyDegradationSlowRatioThreshold,
            latencyDegradationMinRequests = latencyDegradationMinRequests,
            latencyDegradationRatioMultiplier = latencyDegradationRatioMultiplier,
            latencyDegradationMinP95Ms = latencyDegradationMinP95Ms,
        )
    }
}
