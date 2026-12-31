package com.kmpc.accesslog.api

import com.kmpc.accesslog.application.port.AccessLogHourlyStatRecord
import com.kmpc.accesslog.application.port.AccessLogPageResult
import com.kmpc.accesslog.application.port.AccessLogRiskAnalysisResult
import com.kmpc.accesslog.application.port.HourlyStatQueryResult
import com.kmpc.accesslog.application.port.HourlyStatSeriesPoint
import com.kmpc.accesslog.domain.AccessLogEntry
import com.kmpc.accesslog.domain.LatencyDegradationReport
import com.kmpc.accesslog.domain.RiskAccountFinding
import com.kmpc.accesslog.domain.RiskIpFinding
import java.time.Instant

data class AccessLogItemDto(
    val id: String?,
    val requestId: String,
    val occurredAt: Instant,
    val clientIp: String,
    val country: String?,
    val province: String?,
    val city: String?,
    val isp: String?,
    val accessScope: String,
    val accountId: String?,
    val employeeId: String?,
    val employeeName: String?,
    val platformAdmin: Boolean,
    val requestedTenantId: String?,
    val resolvedTenantId: String?,
    val campusId: String?,
    val httpMethod: String,
    val host: String?,
    val requestUri: String,
    val routePattern: String?,
    val queryParams: String?,
    val requestBody: String?,
    val requestBytes: Long,
    val userAgent: String?,
    val clientType: String,
    val referer: String?,
    val httpStatus: Int,
    val errorCode: String?,
    val exceptionClass: String?,
    val exceptionMessage: String?,
    val exceptionStack: String?,
    val durationMs: Int,
    val responseBytes: Long,
    val isSlow: Boolean,
) {
    companion object {
        fun from(entry: AccessLogEntry): AccessLogItemDto = AccessLogItemDto(
            id = entry.id?.toString(),
            requestId = entry.requestId,
            occurredAt = entry.occurredAt,
            clientIp = entry.clientIp,
            country = entry.region.country,
            province = entry.region.province,
            city = entry.region.city,
            isp = entry.region.isp,
            accessScope = entry.accessScope.name,
            accountId = entry.accountId?.toString(),
            employeeId = entry.employeeId?.toString(),
            employeeName = entry.employeeName,
            platformAdmin = entry.platformAdmin,
            requestedTenantId = entry.requestedTenantId,
            resolvedTenantId = entry.resolvedTenantId?.toString(),
            campusId = entry.campusId?.toString(),
            httpMethod = entry.httpMethod,
            host = entry.host,
            requestUri = entry.requestUri,
            routePattern = entry.routePattern,
            queryParams = entry.queryParams,
            requestBody = entry.requestBody,
            requestBytes = entry.requestBytes,
            userAgent = entry.userAgent,
            clientType = entry.clientType.name,
            referer = entry.referer,
            httpStatus = entry.httpStatus,
            errorCode = entry.errorCode,
            exceptionClass = entry.exceptionClass,
            exceptionMessage = entry.exceptionMessage,
            exceptionStack = entry.exceptionStack,
            durationMs = entry.durationMs,
            responseBytes = entry.responseBytes,
            isSlow = entry.isSlow,
        )
    }
}

data class AccessLogPageDto(
    val items: List<AccessLogItemDto>,
    val total: Long,
    val page: Int,
    val size: Int,
) {
    companion object {
        fun from(result: AccessLogPageResult): AccessLogPageDto = AccessLogPageDto(
            items = result.items.map(AccessLogItemDto::from),
            total = result.total,
            page = result.page,
            size = result.size,
        )
    }
}

// ── 二期小时级预聚合 DTO ──────────────────────────────────────────────────────

data class PlatformHourlyStatItemDto(
    val bucketHour: Instant,
    val accessScope: String,
    val resolvedTenantId: String?,
    val campusId: String?,
    val routePattern: String,
    val country: String?,
    val province: String?,
    val totalRequests: Long,
    val error4xxCount: Long,
    val error5xxCount: Long,
    val slowCount: Long,
    val avgDurationMs: Int,
    val p95DurationMs: Int,
    val p99DurationMs: Int,
    val maxDurationMs: Int,
    val uniqueIpCount: Int,
    val uniqueAccountCount: Int,
    val riskAuthFailCount: Long,
    val riskScan404Count: Long,
    val riskForbiddenCount: Long,
    val updatedAt: Instant,
) {
    companion object {
        fun from(record: AccessLogHourlyStatRecord): PlatformHourlyStatItemDto = PlatformHourlyStatItemDto(
            bucketHour = record.bucketHour,
            accessScope = record.accessScope.name,
            resolvedTenantId = record.resolvedTenantId?.toString(),
            campusId = record.campusId?.toString(),
            routePattern = record.routePattern,
            country = record.ipCountry.ifEmpty { null },
            province = record.ipProvince.ifEmpty { null },
            totalRequests = record.totalRequests,
            error4xxCount = record.error4xxCount,
            error5xxCount = record.error5xxCount,
            slowCount = record.slowCount,
            avgDurationMs = record.avgDurationMs,
            p95DurationMs = record.p95DurationMs,
            p99DurationMs = record.p99DurationMs,
            maxDurationMs = record.maxDurationMs,
            uniqueIpCount = record.uniqueIpCount,
            uniqueAccountCount = record.uniqueAccountCount,
            riskAuthFailCount = record.riskAuthFailCount,
            riskScan404Count = record.riskScan404Count,
            riskForbiddenCount = record.riskForbiddenCount,
            updatedAt = record.updatedAt,
        )
    }
}

data class PlatformHourlyStatSeriesPointDto(
    val bucketHour: Instant,
    val totalRequests: Long,
    val error4xxCount: Long,
    val error5xxCount: Long,
    val slowCount: Long,
    val avgDurationMs: Int,
    val p95DurationMs: Int,
    val p99DurationMs: Int,
    val maxDurationMs: Int,
    val uniqueIpCount: Int,
    val uniqueAccountCount: Int,
    val riskAuthFailCount: Long,
    val riskScan404Count: Long,
    val riskForbiddenCount: Long,
) {
    companion object {
        fun from(point: HourlyStatSeriesPoint): PlatformHourlyStatSeriesPointDto = PlatformHourlyStatSeriesPointDto(
            bucketHour = point.bucketHour,
            totalRequests = point.totalRequests,
            error4xxCount = point.error4xxCount,
            error5xxCount = point.error5xxCount,
            slowCount = point.slowCount,
            avgDurationMs = point.avgDurationMs,
            p95DurationMs = point.p95DurationMs,
            p99DurationMs = point.p99DurationMs,
            maxDurationMs = point.maxDurationMs,
            uniqueIpCount = point.uniqueIpCount,
            uniqueAccountCount = point.uniqueAccountCount,
            riskAuthFailCount = point.riskAuthFailCount,
            riskScan404Count = point.riskScan404Count,
            riskForbiddenCount = point.riskForbiddenCount,
        )
    }
}

data class PlatformHourlyStatsDto(
    val totalRequests: Long,
    val error4xxCount: Long,
    val error5xxCount: Long,
    val slowCount: Long,
    val avgDurationMs: Int,
    val p95DurationMs: Int,
    val p99DurationMs: Int,
    val maxDurationMs: Int,
    val series: List<PlatformHourlyStatSeriesPointDto>,
    val items: List<PlatformHourlyStatItemDto>,
) {
    companion object {
        fun from(result: HourlyStatQueryResult): PlatformHourlyStatsDto = PlatformHourlyStatsDto(
            totalRequests = result.totalRequests,
            error4xxCount = result.error4xxCount,
            error5xxCount = result.error5xxCount,
            slowCount = result.slowCount,
            avgDurationMs = result.avgDurationMs,
            p95DurationMs = result.p95DurationMs,
            p99DurationMs = result.p99DurationMs,
            maxDurationMs = result.maxDurationMs,
            series = result.series.map(PlatformHourlyStatSeriesPointDto::from),
            items = result.items.map(PlatformHourlyStatItemDto::from),
        )
    }
}

/** 租户视图小时级预聚合明细（隐藏平台侧风险探测计数字段，遵守 ACC-DEC-04）。 */
data class TenantHourlyStatItemDto(
    val bucketHour: Instant,
    val accessScope: String,
    val campusId: String?,
    val routePattern: String,
    val country: String?,
    val province: String?,
    val totalRequests: Long,
    val error4xxCount: Long,
    val error5xxCount: Long,
    val slowCount: Long,
    val avgDurationMs: Int,
    val p95DurationMs: Int,
    val p99DurationMs: Int,
    val maxDurationMs: Int,
    val uniqueIpCount: Int,
    val uniqueAccountCount: Int,
    val updatedAt: Instant,
) {
    companion object {
        fun from(record: AccessLogHourlyStatRecord): TenantHourlyStatItemDto = TenantHourlyStatItemDto(
            bucketHour = record.bucketHour,
            accessScope = record.accessScope.name,
            campusId = record.campusId?.toString(),
            routePattern = record.routePattern,
            country = record.ipCountry.ifEmpty { null },
            province = record.ipProvince.ifEmpty { null },
            totalRequests = record.totalRequests,
            error4xxCount = record.error4xxCount,
            error5xxCount = record.error5xxCount,
            slowCount = record.slowCount,
            avgDurationMs = record.avgDurationMs,
            p95DurationMs = record.p95DurationMs,
            p99DurationMs = record.p99DurationMs,
            maxDurationMs = record.maxDurationMs,
            uniqueIpCount = record.uniqueIpCount,
            uniqueAccountCount = record.uniqueAccountCount,
            updatedAt = record.updatedAt,
        )
    }
}

data class TenantHourlyStatSeriesPointDto(
    val bucketHour: Instant,
    val totalRequests: Long,
    val error4xxCount: Long,
    val error5xxCount: Long,
    val slowCount: Long,
    val avgDurationMs: Int,
    val p95DurationMs: Int,
    val p99DurationMs: Int,
    val maxDurationMs: Int,
    val uniqueIpCount: Int,
    val uniqueAccountCount: Int,
) {
    companion object {
        fun from(point: HourlyStatSeriesPoint): TenantHourlyStatSeriesPointDto = TenantHourlyStatSeriesPointDto(
            bucketHour = point.bucketHour,
            totalRequests = point.totalRequests,
            error4xxCount = point.error4xxCount,
            error5xxCount = point.error5xxCount,
            slowCount = point.slowCount,
            avgDurationMs = point.avgDurationMs,
            p95DurationMs = point.p95DurationMs,
            p99DurationMs = point.p99DurationMs,
            maxDurationMs = point.maxDurationMs,
            uniqueIpCount = point.uniqueIpCount,
            uniqueAccountCount = point.uniqueAccountCount,
        )
    }
}

data class TenantHourlyStatsDto(
    val totalRequests: Long,
    val error4xxCount: Long,
    val error5xxCount: Long,
    val slowCount: Long,
    val avgDurationMs: Int,
    val p95DurationMs: Int,
    val p99DurationMs: Int,
    val maxDurationMs: Int,
    val series: List<TenantHourlyStatSeriesPointDto>,
    val items: List<TenantHourlyStatItemDto>,
) {
    companion object {
        fun from(result: HourlyStatQueryResult): TenantHourlyStatsDto = TenantHourlyStatsDto(
            totalRequests = result.totalRequests,
            error4xxCount = result.error4xxCount,
            error5xxCount = result.error5xxCount,
            slowCount = result.slowCount,
            avgDurationMs = result.avgDurationMs,
            p95DurationMs = result.p95DurationMs,
            p99DurationMs = result.p99DurationMs,
            maxDurationMs = result.maxDurationMs,
            series = result.series.map(TenantHourlyStatSeriesPointDto::from),
            items = result.items.map(TenantHourlyStatItemDto::from),
        )
    }
}

// ── 二期风险分析 DTO ──────────────────────────────────────────────────────────

data class RiskAccountFindingDto(
    val accountId: String,
    val totalRequests: Long,
    val status401Count: Long,
    val status403Count: Long,
    val distinctIps: Long,
    val riskTags: List<String>,
    val riskScore: Int,
) {
    companion object {
        fun from(finding: RiskAccountFinding): RiskAccountFindingDto = RiskAccountFindingDto(
            accountId = finding.accountId.toString(),
            totalRequests = finding.totalRequests,
            status401Count = finding.status401Count,
            status403Count = finding.status403Count,
            distinctIps = finding.distinctIps,
            riskTags = finding.riskTags.map { it.name },
            riskScore = finding.riskScore,
        )
    }
}

data class AccessLogRiskAnalysisDto(
    val startTime: Instant,
    val endTime: Instant,
    val windowMinutes: Int,
    val bruteForceIps: List<RiskIpFinding>,
    val bruteForceAccounts: List<RiskAccountFindingDto>,
    val pathScanIps: List<RiskIpFinding>,
    val crossTenantProbeIps: List<RiskIpFinding>,
    val highQpsIps: List<RiskIpFinding>,
    val topRiskIps: List<RiskIpFinding>,
    val latencyDegradation: LatencyDegradationReport,
) {
    companion object {
        fun from(result: AccessLogRiskAnalysisResult): AccessLogRiskAnalysisDto = AccessLogRiskAnalysisDto(
            startTime = result.startTime,
            endTime = result.endTime,
            windowMinutes = result.windowMinutes,
            bruteForceIps = result.evaluation.bruteForceIps,
            bruteForceAccounts = result.evaluation.bruteForceAccounts.map(RiskAccountFindingDto::from),
            pathScanIps = result.evaluation.pathScanIps,
            crossTenantProbeIps = result.evaluation.crossTenantProbeIps,
            highQpsIps = result.evaluation.highQpsIps,
            topRiskIps = result.evaluation.topRiskIps,
            latencyDegradation = result.evaluation.latencyDegradation,
        )
    }
}
