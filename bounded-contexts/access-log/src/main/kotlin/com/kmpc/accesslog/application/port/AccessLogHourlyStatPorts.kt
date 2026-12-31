package com.kmpc.accesslog.application.port

import com.kmpc.accesslog.domain.AccessLogRiskEvaluation
import com.kmpc.accesslog.domain.AccessScope
import com.kmpc.accesslog.domain.LatencyWindowBucket
import com.kmpc.accesslog.domain.RiskAccountSignal
import com.kmpc.accesslog.domain.RiskIpSignal
import java.time.Instant

/** 小时级预聚合记录。 */
data class AccessLogHourlyStatRecord(
    val bucketHour: Instant,
    val accessScope: AccessScope,
    val tenantKey: Long,
    val campusKey: Long,
    val routePattern: String,
    val ipCountry: String,
    val ipProvince: String,
    val resolvedTenantId: Long?,
    val campusId: Long?,
    val totalRequests: Long,
    val error4xxCount: Long,
    val error5xxCount: Long,
    val slowCount: Long,
    val totalDurationMs: Long,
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
)

/** 小时级预聚合查询条件。 */
data class HourlyStatQueryCriteria(
    val startTime: Instant? = null,
    val endTime: Instant? = null,
    val tenantId: Long? = null,
    val campusId: Long? = null,
    val routePattern: String? = null,
    val accessScopes: Set<AccessScope>? = null,
    val limit: Int = 500,
)

/** 按小时合并后的时序点（分位数取组内 P95/P99 最大值作为保守上界）。 */
data class HourlyStatSeriesPoint(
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
)

/** 小时级预聚合查询结果。 */
data class HourlyStatQueryResult(
    val items: List<AccessLogHourlyStatRecord>,
    val series: List<HourlyStatSeriesPoint>,
    val totalRequests: Long,
    val error4xxCount: Long,
    val error5xxCount: Long,
    val slowCount: Long,
    val avgDurationMs: Int,
    val p95DurationMs: Int,
    val p99DurationMs: Int,
    val maxDurationMs: Int,
)

/** 平台风险分析汇总结果。 */
data class AccessLogRiskAnalysisResult(
    val startTime: Instant,
    val endTime: Instant,
    val windowMinutes: Int,
    val evaluation: AccessLogRiskEvaluation,
)

/** 访问日志二期小时预聚合与风险采样端口。 */
interface AccessLogHourlyStatPort {
    /** 对指定 UTC 小时窗口执行幂等预聚合 upsert，返回受影响分组数。 */
    fun aggregateHour(hourStart: Instant): Int

    /** 查询小时级预聚合明细与时序摘要。 */
    fun query(criteria: HourlyStatQueryCriteria): HourlyStatQueryResult

    /** 读取时间窗口内的 IP 风险采样信号。 */
    fun loadRiskIpSignals(startTime: Instant, endTime: Instant, limit: Int): List<RiskIpSignal>

    /** 读取时间窗口内的账号风险采样信号。 */
    fun loadRiskAccountSignals(startTime: Instant, endTime: Instant, limit: Int): List<RiskAccountSignal>

    /** 读取时间窗口内按固定分钟分桶的延时采样数据。 */
    fun loadLatencyWindowBuckets(startTime: Instant, endTime: Instant, windowMinutes: Int): List<LatencyWindowBucket>
}
