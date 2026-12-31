package com.kmpc.accesslog.api

import com.kmpc.accesslog.application.port.AccessLogOverview
import com.kmpc.accesslog.application.query.AccessLogQueryService
import com.kmpc.accesslog.application.query.AccessLogSearchRequest
import com.kmpc.accesslog.domain.AccessLogPermissions
import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.contracts.security.CampusContext
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

/**
 * 租户内部访问日志端点（带 `X-Tenant-Id`，校区场景带 `X-Campus-Id`）。
 *
 * 后端依据 `access-log:scope:tenant` / `access-log:scope:campus` 自动裁决总部/校区/个人可见范围。
 */
@RestController
@RequestMapping("/api/access-logs")
class TenantAccessLogController(
    private val queryService: AccessLogQueryService,
) {
    @GetMapping
    @PreAuthorize("hasAuthority('${AccessLogPermissions.TENANT_RECORD_READ}')")
    fun search(
        @RequestParam(required = false) startTime: Instant?,
        @RequestParam(required = false) endTime: Instant?,
        @RequestParam(required = false) campusId: Long?,
        @RequestParam(required = false) accountId: Long?,
        @RequestParam(required = false) clientIp: String?,
        @RequestParam(required = false) province: String?,
        @RequestParam(required = false) city: String?,
        @RequestParam(required = false) routePattern: String?,
        @RequestParam(required = false) httpStatus: Int?,
        @RequestParam(required = false) errorCode: String?,
        @RequestParam(required = false) isSlow: Boolean?,
        @RequestParam(defaultValue = "1") page: Int,
        @RequestParam(defaultValue = "20") size: Int,
    ): ApiResponse<AccessLogPageDto> =
        ApiResponse.ok(
            AccessLogPageDto.from(
                queryService.searchForTenant(
                    principal = currentPrincipal(),
                    currentCampusId = CampusContext.currentId(),
                    request = AccessLogSearchRequest(
                        startTime = startTime,
                        endTime = endTime,
                        campusId = campusId,
                        accountId = accountId,
                        clientIp = clientIp,
                        province = province,
                        city = city,
                        routePattern = routePattern,
                        httpStatus = httpStatus,
                        errorCode = errorCode,
                        isSlow = isSlow,
                        page = page,
                        size = size,
                    ),
                ),
            ),
        )

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('${AccessLogPermissions.TENANT_RECORD_READ}')")
    fun detail(@PathVariable id: Long): ApiResponse<AccessLogItemDto> =
        ApiResponse.ok(
            AccessLogItemDto.from(
                queryService.getDetailForTenant(
                    principal = currentPrincipal(),
                    currentCampusId = CampusContext.currentId(),
                    id = id,
                ),
            ),
        )

    @GetMapping("/overview")
    @PreAuthorize("hasAuthority('${AccessLogPermissions.TENANT_RECORD_READ}')")
    fun overview(
        @RequestParam(required = false) startTime: Instant?,
        @RequestParam(required = false) endTime: Instant?,
        @RequestParam(required = false) campusId: Long?,
    ): ApiResponse<AccessLogOverview> =
        ApiResponse.ok(
            queryService.overviewForTenant(
                principal = currentPrincipal(),
                currentCampusId = CampusContext.currentId(),
                startTime = startTime,
                endTime = endTime,
                campusIdFilter = campusId,
            ),
        )

    @GetMapping("/hourly-stats")
    @PreAuthorize("hasAuthority('${AccessLogPermissions.TENANT_RECORD_READ}')")
    fun hourlyStats(
        @RequestParam(required = false) startTime: Instant?,
        @RequestParam(required = false) endTime: Instant?,
        @RequestParam(required = false) campusId: Long?,
        @RequestParam(required = false) routePattern: String?,
        @RequestParam(defaultValue = "500") limit: Int,
    ): ApiResponse<TenantHourlyStatsDto> =
        ApiResponse.ok(
            TenantHourlyStatsDto.from(
                queryService.hourlyStatsForTenant(
                    principal = currentPrincipal(),
                    currentCampusId = CampusContext.currentId(),
                    startTime = startTime,
                    endTime = endTime,
                    campusIdFilter = campusId,
                    routePattern = routePattern,
                    limit = limit,
                ),
            ),
        )

    private fun currentPrincipal(): AccountPrincipal =
        SecurityContextHolder.getContext().authentication?.principal as? AccountPrincipal
            ?: throw BizException(ErrorCode.UNAUTHENTICATED)
}
