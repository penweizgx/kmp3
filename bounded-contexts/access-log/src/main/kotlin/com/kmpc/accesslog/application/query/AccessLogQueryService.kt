package com.kmpc.accesslog.application.query

import com.kmpc.accesslog.application.port.AccessLogHourlyStatPort
import com.kmpc.accesslog.application.port.AccessLogOverview
import com.kmpc.accesslog.application.port.AccessLogPageResult
import com.kmpc.accesslog.application.port.AccessLogQueryCriteria
import com.kmpc.accesslog.application.port.AccessLogQueryPort
import com.kmpc.accesslog.application.port.AccessLogRiskAnalysisResult
import com.kmpc.accesslog.application.port.ApiMetricItem
import com.kmpc.accesslog.application.port.ApiMetricSortBy
import com.kmpc.accesslog.application.port.HourlyStatQueryCriteria
import com.kmpc.accesslog.application.port.HourlyStatQueryResult
import com.kmpc.accesslog.application.port.SecurityAlertsSummary
import com.kmpc.accesslog.domain.AccessLogEntry
import com.kmpc.accesslog.domain.AccessLogPermissions
import com.kmpc.accesslog.domain.AccessLogRiskEvaluator
import com.kmpc.accesslog.domain.AccessScope
import com.kmpc.accesslog.domain.RiskThresholds
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** 租户/平台通用的原始筛选请求参数。 */
data class AccessLogSearchRequest(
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
    val accessScope: AccessScope? = null,
    val isSlow: Boolean? = null,
    val onlySuspicious: Boolean = false,
    val page: Int = 1,
    val size: Int = 20,
)

/**
 * 访问日志分级查询与统计应用服务。
 *
 * 强制执行四层数据可见性（运营平台 / 租户总部 / 校区 / 个人），所有数据范围裁剪均在服务端完成。
 */
class AccessLogQueryService(
    private val queryPort: AccessLogQueryPort,
    private val hourlyStatPort: AccessLogHourlyStatPort? = null,
    private val riskThresholds: RiskThresholds = RiskThresholds(),
    private val clock: Clock = Clock.systemUTC(),
) {
    // ── 运营平台视角（全量） ─────────────────────────────────────────────────

    fun searchForPlatform(request: AccessLogSearchRequest): AccessLogPageResult =
        queryPort.search(toPlatformCriteria(request))

    fun getDetailForPlatform(id: Long): AccessLogEntry =
        queryPort.findById(id) ?: throw BizException(ErrorCode.PARAM_INVALID, "访问日志不存在")

    fun overviewForPlatform(startTime: Instant?, endTime: Instant?, tenantId: Long?): AccessLogOverview =
        queryPort.overview(
            AccessLogQueryCriteria(
                startTime = startTime,
                endTime = endTime,
                tenantId = tenantId,
            ),
        )

    fun apiMetricsForPlatform(
        startTime: Instant?,
        endTime: Instant?,
        tenantId: Long?,
        sortBy: ApiMetricSortBy,
        limit: Int,
    ): List<ApiMetricItem> =
        queryPort.apiMetrics(
            criteria = AccessLogQueryCriteria(
                startTime = startTime,
                endTime = endTime,
                tenantId = tenantId,
            ),
            sortBy = sortBy,
            limit = limit.coerceIn(1, 100),
        )

    fun securityAlertsForPlatform(startTime: Instant?, endTime: Instant?, limit: Int): SecurityAlertsSummary =
        queryPort.securityAlerts(startTime, endTime, limit.coerceIn(1, 100))

    fun hourlyStatsForPlatform(
        startTime: Instant?,
        endTime: Instant?,
        tenantId: Long?,
        campusId: Long?,
        routePattern: String?,
        limit: Int = 500,
    ): HourlyStatQueryResult {
        validateTimeRange(startTime, endTime, allowEqual = true)
        return requireHourlyStatPort().query(
            HourlyStatQueryCriteria(
                startTime = startTime,
                endTime = endTime,
                tenantId = tenantId,
                campusId = campusId,
                routePattern = routePattern?.trim()?.takeIf { it.isNotEmpty() },
                accessScopes = null,
                limit = limit.coerceIn(1, 2_000),
            ),
        )
    }

    fun riskAnalysisForPlatform(
        startTime: Instant?,
        endTime: Instant?,
        windowMinutes: Int? = null,
        limit: Int = 20,
    ): AccessLogRiskAnalysisResult {
        val effectiveEnd = endTime ?: clock.instant()
        val effectiveStart = startTime ?: effectiveEnd.minus(Duration.ofHours(24))
        validateTimeRange(effectiveStart, effectiveEnd, allowEqual = false)

        val effectiveLimit = limit.coerceIn(1, 100)
        val effectiveWindowMinutes = (windowMinutes ?: riskThresholds.latencyWindowMinutes).coerceIn(1, 60)
        val candidateLimit = maxOf(effectiveLimit * 5, 200)
        val port = requireHourlyStatPort()

        val ipSignals = port.loadRiskIpSignals(effectiveStart, effectiveEnd, candidateLimit)
        val accountSignals = port.loadRiskAccountSignals(effectiveStart, effectiveEnd, candidateLimit)
        val latencyBuckets = port.loadLatencyWindowBuckets(effectiveStart, effectiveEnd, effectiveWindowMinutes)
        val durationSeconds = Duration.between(effectiveStart, effectiveEnd).seconds.coerceAtLeast(1L)

        val evaluation = AccessLogRiskEvaluator.evaluate(
            ipSignals = ipSignals,
            accountSignals = accountSignals,
            latencyBuckets = latencyBuckets,
            windowDurationSeconds = durationSeconds,
            windowMinutes = effectiveWindowMinutes,
            thresholds = riskThresholds,
            limit = effectiveLimit,
        )
        return AccessLogRiskAnalysisResult(
            startTime = effectiveStart,
            endTime = effectiveEnd,
            windowMinutes = effectiveWindowMinutes,
            evaluation = evaluation,
        )
    }

    // ── 租户视角（总部 / 校区 / 个人） ──────────────────────────────────────

    fun searchForTenant(
        principal: AccountPrincipal,
        currentCampusId: Long?,
        request: AccessLogSearchRequest,
    ): AccessLogPageResult {
        val criteria = buildTenantCriteria(principal, currentCampusId, request)
        val result = queryPort.search(criteria)
        return result.copy(items = result.items.map(::maskInternalFieldsForTenant))
    }

    fun getDetailForTenant(
        principal: AccountPrincipal,
        currentCampusId: Long?,
        id: Long,
    ): AccessLogEntry {
        val entry = queryPort.findById(id) ?: throw BizException(ErrorCode.ACCESS_DENIED)
        val scope = resolveTenantViewScope(principal, currentCampusId)
        val tenantId = principal.tenantId ?: throw BizException(ErrorCode.TENANT_CONTEXT_MISSING)

        if (entry.resolvedTenantId != tenantId || entry.platformAdmin) {
            throw BizException(ErrorCode.ACCESS_DENIED)
        }
        when (scope) {
            is TenantViewScope.TenantAll -> {
                if (entry.accessScope !in TENANT_VISIBLE_SCOPES) throw BizException(ErrorCode.ACCESS_DENIED)
            }

            is TenantViewScope.CampusOnly -> {
                if (entry.accessScope != AccessScope.CAMPUS || entry.campusId != scope.campusId) {
                    throw BizException(ErrorCode.ACCESS_DENIED)
                }
            }

            is TenantViewScope.SelfOnly -> {
                if (entry.accessScope !in TENANT_VISIBLE_SCOPES || entry.accountId != principal.accountId) {
                    throw BizException(ErrorCode.ACCESS_DENIED)
                }
            }
        }
        return maskInternalFieldsForTenant(entry)
    }

    fun overviewForTenant(
        principal: AccountPrincipal,
        currentCampusId: Long?,
        startTime: Instant?,
        endTime: Instant?,
        campusIdFilter: Long?,
    ): AccessLogOverview {
        val scope = resolveTenantViewScope(principal, currentCampusId)
        if (scope is TenantViewScope.SelfOnly) {
            throw BizException(ErrorCode.ACCESS_DENIED, "仅总部或校区管理员可查看访问统计概览")
        }
        val criteria = buildTenantCriteria(
            principal = principal,
            currentCampusId = currentCampusId,
            request = AccessLogSearchRequest(
                startTime = startTime,
                endTime = endTime,
                campusId = campusIdFilter,
            ),
        )
        return queryPort.overview(criteria)
    }

    /**
     * 租户/校区小时级预聚合统计（严格遵守 ACC-DEC-03 与 ACC-DEC-04）：
     * 仅返回当前租户/校区下 `TENANT` / `CAMPUS` 范围记录，排除平台管理员、匿名与跨租户越权探测。
     */
    fun hourlyStatsForTenant(
        principal: AccountPrincipal,
        currentCampusId: Long?,
        startTime: Instant?,
        endTime: Instant?,
        campusIdFilter: Long?,
        routePattern: String?,
        limit: Int = 500,
    ): HourlyStatQueryResult {
        validateTimeRange(startTime, endTime, allowEqual = true)
        val tenantId = principal.tenantId ?: throw BizException(ErrorCode.TENANT_CONTEXT_MISSING)
        val scope = resolveTenantViewScope(principal, currentCampusId)

        val effectiveCampusId: Long?
        val effectiveScopes: Set<AccessScope>
        when (scope) {
            is TenantViewScope.TenantAll -> {
                effectiveCampusId = campusIdFilter
                effectiveScopes = if (campusIdFilter != null) {
                    setOf(AccessScope.CAMPUS)
                } else {
                    TENANT_VISIBLE_SCOPES
                }
            }

            is TenantViewScope.CampusOnly -> {
                if (campusIdFilter != null && campusIdFilter != scope.campusId) {
                    throw BizException(ErrorCode.ACCESS_DENIED)
                }
                effectiveCampusId = scope.campusId
                effectiveScopes = setOf(AccessScope.CAMPUS)
            }

            is TenantViewScope.SelfOnly -> {
                throw BizException(ErrorCode.ACCESS_DENIED)
            }
        }

        return requireHourlyStatPort().query(
            HourlyStatQueryCriteria(
                startTime = startTime,
                endTime = endTime,
                tenantId = tenantId,
                campusId = effectiveCampusId,
                routePattern = routePattern?.trim()?.takeIf { it.isNotEmpty() },
                accessScopes = effectiveScopes,
                limit = limit.coerceIn(1, 2_000),
            ),
        )
    }

    private fun requireHourlyStatPort(): AccessLogHourlyStatPort =
        hourlyStatPort ?: throw IllegalStateException("AccessLogHourlyStatPort is not configured")

    private fun validateTimeRange(startTime: Instant?, endTime: Instant?, allowEqual: Boolean) {
        if (startTime != null && endTime != null) {
            val invalid = if (allowEqual) startTime.isAfter(endTime) else !endTime.isAfter(startTime)
            if (invalid) throw BizException(ErrorCode.PARAM_INVALID)
        }
    }

    private fun buildTenantCriteria(
        principal: AccountPrincipal,
        currentCampusId: Long?,
        request: AccessLogSearchRequest,
    ): AccessLogQueryCriteria {
        val tenantId = principal.tenantId ?: throw BizException(ErrorCode.TENANT_CONTEXT_MISSING)
        val scope = resolveTenantViewScope(principal, currentCampusId)

        val effectiveCampusId: Long?
        val effectiveAccountId: Long?
        val effectiveScopes: Set<AccessScope>

        when (scope) {
            is TenantViewScope.TenantAll -> {
                effectiveCampusId = request.campusId
                effectiveAccountId = request.accountId
                effectiveScopes = if (request.campusId != null) {
                    setOf(AccessScope.CAMPUS)
                } else {
                    TENANT_VISIBLE_SCOPES
                }
            }

            is TenantViewScope.CampusOnly -> {
                if (request.campusId != null && request.campusId != scope.campusId) {
                    throw BizException(ErrorCode.ACCESS_DENIED, "无权查询其他校区的访问日志")
                }
                effectiveCampusId = scope.campusId
                effectiveAccountId = request.accountId
                effectiveScopes = setOf(AccessScope.CAMPUS)
            }

            is TenantViewScope.SelfOnly -> {
                if (request.accountId != null && request.accountId != principal.accountId) {
                    throw BizException(ErrorCode.ACCESS_DENIED, "仅允许查询本人的访问日志")
                }
                effectiveCampusId = request.campusId
                effectiveAccountId = principal.accountId
                effectiveScopes = TENANT_VISIBLE_SCOPES
            }
        }

        return AccessLogQueryCriteria(
            startTime = request.startTime,
            endTime = request.endTime,
            tenantId = tenantId,
            campusId = effectiveCampusId,
            accountId = effectiveAccountId,
            clientIp = request.clientIp?.trim()?.takeIf { it.isNotEmpty() },
            province = request.province?.trim()?.takeIf { it.isNotEmpty() },
            city = request.city?.trim()?.takeIf { it.isNotEmpty() },
            routePattern = request.routePattern?.trim()?.takeIf { it.isNotEmpty() },
            httpStatus = request.httpStatus,
            errorCode = request.errorCode?.trim()?.takeIf { it.isNotEmpty() },
            accessScopes = effectiveScopes,
            isSlow = request.isSlow,
            onlySuspicious = false,
            excludePlatformAdmin = true,
            page = request.page.coerceAtLeast(1),
            size = request.size.coerceIn(1, 200),
        )
    }

    private fun toPlatformCriteria(request: AccessLogSearchRequest): AccessLogQueryCriteria =
        AccessLogQueryCriteria(
            startTime = request.startTime,
            endTime = request.endTime,
            tenantId = request.tenantId,
            campusId = request.campusId,
            accountId = request.accountId,
            clientIp = request.clientIp?.trim()?.takeIf { it.isNotEmpty() },
            province = request.province?.trim()?.takeIf { it.isNotEmpty() },
            city = request.city?.trim()?.takeIf { it.isNotEmpty() },
            routePattern = request.routePattern?.trim()?.takeIf { it.isNotEmpty() },
            httpStatus = request.httpStatus,
            errorCode = request.errorCode?.trim()?.takeIf { it.isNotEmpty() },
            accessScopes = request.accessScope?.let { setOf(it) },
            isSlow = request.isSlow,
            onlySuspicious = request.onlySuspicious,
            excludePlatformAdmin = false,
            page = request.page.coerceAtLeast(1),
            size = request.size.coerceIn(1, 200),
        )

    private fun resolveTenantViewScope(principal: AccountPrincipal, currentCampusId: Long?): TenantViewScope {
        val authorities = principal.authorities
        if (AccessLogPermissions.SCOPE_TENANT in authorities) {
            return TenantViewScope.TenantAll
        }
        if (AccessLogPermissions.SCOPE_CAMPUS in authorities) {
            val campusId = currentCampusId
                ?: throw BizException(ErrorCode.ACCESS_DENIED, "校区访问日志查询必须携带有效的 X-Campus-Id")
            return TenantViewScope.CampusOnly(campusId)
        }
        return TenantViewScope.SelfOnly
    }

    /** 租户视图保留脱敏截断后的请求参数，仅隐藏内部异常类名/堆栈与原始租户头探测字段。 */
    private fun maskInternalFieldsForTenant(entry: AccessLogEntry): AccessLogEntry =
        entry.copy(
            exceptionClass = null,
            exceptionMessage = null,
            exceptionStack = null,
            requestedTenantId = null,
        )

    private sealed interface TenantViewScope {
        data object TenantAll : TenantViewScope
        data class CampusOnly(val campusId: Long) : TenantViewScope
        data object SelfOnly : TenantViewScope
    }

    private companion object {
        val TENANT_VISIBLE_SCOPES: Set<AccessScope> = setOf(AccessScope.TENANT, AccessScope.CAMPUS)
    }
}
