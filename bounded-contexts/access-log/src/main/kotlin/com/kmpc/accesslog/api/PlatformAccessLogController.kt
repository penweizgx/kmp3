package com.kmpc.accesslog.api

import com.kmpc.accesslog.application.port.AccessLogOverview
import com.kmpc.accesslog.application.port.ApiMetricItem
import com.kmpc.accesslog.application.port.ApiMetricSortBy
import com.kmpc.accesslog.application.port.SecurityAlertsSummary
import com.kmpc.accesslog.application.query.AccessLogQueryService
import com.kmpc.accesslog.application.query.AccessLogSearchRequest
import com.kmpc.accesslog.domain.AccessLogPermissions
import com.kmpc.accesslog.domain.AccessScope
import com.kmpc.contracts.response.ApiResponse
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

/**
 * 运营平台访问日志与流量分析端点（平台级，不带 `X-Tenant-Id`）。
 */
@RestController
@RequestMapping("/api/platform/access-logs")
class PlatformAccessLogController(
    private val queryService: AccessLogQueryService,
) {
    @GetMapping
    @PreAuthorize("hasAuthority('${AccessLogPermissions.PLATFORM_READ}')")
    fun search(
        @RequestParam(required = false) startTime: Instant?,
        @RequestParam(required = false) endTime: Instant?,
        @RequestParam(required = false) tenantId: Long?,
        @RequestParam(required = false) campusId: Long?,
        @RequestParam(required = false) accountId: Long?,
        @RequestParam(required = false) clientIp: String?,
        @RequestParam(required = false) province: String?,
        @RequestParam(required = false) city: String?,
        @RequestParam(required = false) routePattern: String?,
        @RequestParam(required = false) httpStatus: Int?,
        @RequestParam(required = false) errorCode: String?,
        @RequestParam(required = false) accessScope: AccessScope?,
        @RequestParam(required = false) isSlow: Boolean?,
        @RequestParam(defaultValue = "false") onlySuspicious: Boolean,
        @RequestParam(defaultValue = "1") page: Int,
        @RequestParam(defaultValue = "20") size: Int,
    ): ApiResponse<AccessLogPageDto> =
        ApiResponse.ok(
            AccessLogPageDto.from(
                queryService.searchForPlatform(
                    AccessLogSearchRequest(
                        startTime = startTime,
                        endTime = endTime,
                        tenantId = tenantId,
                        campusId = campusId,
                        accountId = accountId,
                        clientIp = clientIp,
                        province = province,
                        city = city,
                        routePattern = routePattern,
                        httpStatus = httpStatus,
                        errorCode = errorCode,
                        accessScope = accessScope,
                        isSlow = isSlow,
                        onlySuspicious = onlySuspicious,
                        page = page,
                        size = size,
                    ),
                ),
            ),
        )

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('${AccessLogPermissions.PLATFORM_READ}')")
    fun detail(@PathVariable id: Long): ApiResponse<AccessLogItemDto> =
        ApiResponse.ok(AccessLogItemDto.from(queryService.getDetailForPlatform(id)))

    @GetMapping("/overview")
    @PreAuthorize("hasAuthority('${AccessLogPermissions.PLATFORM_READ}')")
    fun overview(
        @RequestParam(required = false) startTime: Instant?,
        @RequestParam(required = false) endTime: Instant?,
        @RequestParam(required = false) tenantId: Long?,
    ): ApiResponse<AccessLogOverview> =
        ApiResponse.ok(queryService.overviewForPlatform(startTime, endTime, tenantId))

    @GetMapping("/api-metrics")
    @PreAuthorize("hasAuthority('${AccessLogPermissions.PLATFORM_READ}')")
    fun apiMetrics(
        @RequestParam(required = false) startTime: Instant?,
        @RequestParam(required = false) endTime: Instant?,
        @RequestParam(required = false) tenantId: Long?,
        @RequestParam(defaultValue = "COUNT") sortBy: ApiMetricSortBy,
        @RequestParam(defaultValue = "20") limit: Int,
    ): ApiResponse<List<ApiMetricItem>> =
        ApiResponse.ok(queryService.apiMetricsForPlatform(startTime, endTime, tenantId, sortBy, limit))

    @GetMapping("/security-alerts")
    @PreAuthorize("hasAuthority('${AccessLogPermissions.PLATFORM_READ}')")
    fun securityAlerts(
        @RequestParam(required = false) startTime: Instant?,
        @RequestParam(required = false) endTime: Instant?,
        @RequestParam(defaultValue = "20") limit: Int,
    ): ApiResponse<SecurityAlertsSummary> =
        ApiResponse.ok(queryService.securityAlertsForPlatform(startTime, endTime, limit))

    @GetMapping("/hourly-stats")
    @PreAuthorize("hasAuthority('${AccessLogPermissions.PLATFORM_READ}')")
    fun hourlyStats(
        @RequestParam(required = false) startTime: Instant?,
        @RequestParam(required = false) endTime: Instant?,
        @RequestParam(required = false) tenantId: Long?,
        @RequestParam(required = false) campusId: Long?,
        @RequestParam(required = false) routePattern: String?,
        @RequestParam(defaultValue = "500") limit: Int,
    ): ApiResponse<PlatformHourlyStatsDto> =
        ApiResponse.ok(
            PlatformHourlyStatsDto.from(
                queryService.hourlyStatsForPlatform(
                    startTime = startTime,
                    endTime = endTime,
                    tenantId = tenantId,
                    campusId = campusId,
                    routePattern = routePattern,
                    limit = limit,
                ),
            ),
        )

    @GetMapping("/risk-analysis")
    @PreAuthorize("hasAuthority('${AccessLogPermissions.PLATFORM_READ}')")
    fun riskAnalysis(
        @RequestParam(required = false) startTime: Instant?,
        @RequestParam(required = false) endTime: Instant?,
        @RequestParam(required = false) windowMinutes: Int?,
        @RequestParam(defaultValue = "20") limit: Int,
    ): ApiResponse<AccessLogRiskAnalysisDto> =
        ApiResponse.ok(
            AccessLogRiskAnalysisDto.from(
                queryService.riskAnalysisForPlatform(
                    startTime = startTime,
                    endTime = endTime,
                    windowMinutes = windowMinutes,
                    limit = limit,
                ),
            ),
        )
}
