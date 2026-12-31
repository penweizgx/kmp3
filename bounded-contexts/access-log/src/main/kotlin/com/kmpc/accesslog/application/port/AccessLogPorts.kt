package com.kmpc.accesslog.application.port

import com.kmpc.accesslog.domain.AccessLogEntry
import com.kmpc.accesslog.domain.AccessScope
import com.kmpc.accesslog.domain.IpRegion
import java.time.Instant

/** 访问日志批量写入与留存清理端口。 */
interface AccessLogWriterPort {
    fun insertBatch(entries: List<AccessLogEntry>)
    fun deleteBefore(cutoff: Instant, batchLimit: Int): Int
}

/** IP 地理区域解析端口（ip2region）。 */
fun interface IpRegionLookupPort {
    fun lookup(ip: String): IpRegion
}

/** 内部规范化查询条件（由应用服务在完成权限裁决后构造）。 */
data class AccessLogQueryCriteria(
    val startTime: Instant? = null,
    val endTime: Instant? = null,
    val tenantId: Long? = null,
    val campusId: Long? = null,
    val accountId: Long? = null,
    val clientIp: String? = null,
    val province: String? = null,
    val city: String? = null,
    val routePattern: String? = null,
    val httpStatus: Int? = null,
    val errorCode: String? = null,
    val accessScopes: Set<AccessScope>? = null,
    val isSlow: Boolean? = null,
    val onlySuspicious: Boolean = false,
    val excludePlatformAdmin: Boolean = false,
    val page: Int = 1,
    val size: Int = 20,
)

data class AccessLogPageResult(
    val items: List<AccessLogEntry>,
    val total: Long,
    val page: Int,
    val size: Int,
)

data class RegionCountItem(
    val province: String,
    val city: String?,
    val count: Long,
)

data class ClientTypeCountItem(
    val clientType: String,
    val count: Long,
)

data class HourlyTrendItem(
    val hourBucket: String,
    val totalRequests: Long,
    val errorRequests: Long,
    val slowRequests: Long,
    val avgDurationMs: Long,
)

data class AccessLogOverview(
    val totalRequests: Long,
    val uniqueIps: Long,
    val uniqueAccounts: Long,
    val activeTenants: Long,
    val error4xxCount: Long,
    val error5xxCount: Long,
    val slowCount: Long,
    val avgDurationMs: Long,
    val maxDurationMs: Int,
    val topRegions: List<RegionCountItem>,
    val clientTypes: List<ClientTypeCountItem>,
    val hourlyTrend: List<HourlyTrendItem>,
)

enum class ApiMetricSortBy {
    COUNT,
    AVG_DURATION,
    SLOW_COUNT,
    ERROR_RATE,
}

data class ApiMetricItem(
    val httpMethod: String,
    val routePattern: String,
    val totalRequests: Long,
    val error4xxCount: Long,
    val error5xxCount: Long,
    val slowCount: Long,
    val avgDurationMs: Long,
    val maxDurationMs: Int,
    val avgResponseBytes: Long,
)

data class SuspiciousIpItem(
    val clientIp: String,
    val country: String?,
    val province: String?,
    val city: String?,
    val totalRequests: Long,
    val status401Count: Long,
    val status403Count: Long,
    val status404Count: Long,
    val status5xxCount: Long,
    val distinctRequestedTenants: Long,
)

data class SecurityAlertsSummary(
    val totalSuspiciousRequests: Long,
    val status401Count: Long,
    val status403Count: Long,
    val status404Count: Long,
    val crossTenantProbeCount: Long,
    val overseasRequestCount: Long,
    val topSuspiciousIps: List<SuspiciousIpItem>,
)

/** 访问日志只读查询与聚合端口。 */
interface AccessLogQueryPort {
    fun search(criteria: AccessLogQueryCriteria): AccessLogPageResult
    fun findById(id: Long): AccessLogEntry?
    fun findByRequestId(requestId: String): AccessLogEntry? = null
    fun overview(criteria: AccessLogQueryCriteria): AccessLogOverview
    fun apiMetrics(criteria: AccessLogQueryCriteria, sortBy: ApiMetricSortBy, limit: Int): List<ApiMetricItem>
    fun securityAlerts(startTime: Instant?, endTime: Instant?, limit: Int): SecurityAlertsSummary
}
