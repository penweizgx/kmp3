package com.kmpc.accesslog.domain

import java.time.Instant
import kotlin.math.min
import kotlin.math.round

/** 风险与异常规则标签。 */
enum class RiskTag {
    /** 401 高频登录/鉴权爆破。 */
    AUTH_BRUTE_FORCE,

    /** 404 高频路径扫描。 */
    PATH_SCAN_404,

    /** 403 高频权限拒绝探测。 */
    FORBIDDEN_PROBE,

    /** 跨租户越权探测（requestedTenantId != resolvedTenantId 或未通过租户准入）。 */
    CROSS_TENANT_PROBE,

    /** 高频 QPS 突发刷接口。 */
    HIGH_QPS_BURST,

    /** 滑动窗口延时劣化。 */
    LATENCY_DEGRADATION,
}

/** 规则化风险判定阈值。 */
data class RiskThresholds(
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
    init {
        require(authFailThreshold >= 1) { "authFailThreshold must be >= 1" }
        require(scan404Threshold >= 1) { "scan404Threshold must be >= 1" }
        require(forbiddenThreshold >= 1) { "forbiddenThreshold must be >= 1" }
        require(crossTenantProbeThreshold >= 1) { "crossTenantProbeThreshold must be >= 1" }
        require(highQpsThreshold > 0.0) { "highQpsThreshold must be > 0" }
        require(highQpsMinRequests >= 1) { "highQpsMinRequests must be >= 1" }
        require(latencyWindowMinutes in 1..60) { "latencyWindowMinutes must be in 1..60" }
        require(latencyDegradationSlowRatioThreshold in 0.0..1.0) {
            "latencyDegradationSlowRatioThreshold must be in 0.0..1.0"
        }
        require(latencyDegradationMinRequests >= 1) { "latencyDegradationMinRequests must be >= 1" }
        require(latencyDegradationRatioMultiplier >= 1.0) { "latencyDegradationRatioMultiplier must be >= 1.0" }
        require(latencyDegradationMinP95Ms >= 1) { "latencyDegradationMinP95Ms must be >= 1" }
    }
}

/** IP 维度输入聚合信号。 */
data class RiskIpSignal(
    val clientIp: String,
    val country: String? = null,
    val province: String? = null,
    val city: String? = null,
    val totalRequests: Long,
    val status401Count: Long = 0L,
    val status403Count: Long = 0L,
    val status404Count: Long = 0L,
    val status5xxCount: Long = 0L,
    val crossTenantProbeCount: Long = 0L,
    val distinctRequestedTenants: Long = 0L,
    val distinctAccounts: Long = 0L,
)

/** 账号维度输入聚合信号。 */
data class RiskAccountSignal(
    val accountId: Long,
    val totalRequests: Long,
    val status401Count: Long = 0L,
    val status403Count: Long = 0L,
    val distinctIps: Long = 0L,
)

/** 滑动窗口延时采样桶。 */
data class LatencyWindowBucket(
    val windowStart: Instant,
    val windowEnd: Instant,
    val totalRequests: Long,
    val slowCount: Long,
    val durationsMs: List<Int>,
)

/** IP 风险判定结果。 */
data class RiskIpFinding(
    val clientIp: String,
    val country: String?,
    val province: String?,
    val city: String?,
    val totalRequests: Long,
    val qps: Double,
    val status401Count: Long,
    val status403Count: Long,
    val status404Count: Long,
    val status5xxCount: Long,
    val crossTenantProbeCount: Long,
    val distinctRequestedTenants: Long,
    val distinctAccounts: Long,
    val riskTags: List<RiskTag>,
    val riskScore: Int,
)

/** 账号风险判定结果。 */
data class RiskAccountFinding(
    val accountId: Long,
    val totalRequests: Long,
    val status401Count: Long,
    val status403Count: Long,
    val distinctIps: Long,
    val riskTags: List<RiskTag>,
    val riskScore: Int,
)

/** 单个滑动窗口的延时诊断结果。 */
data class LatencyDegradationWindow(
    val windowStart: Instant,
    val windowEnd: Instant,
    val totalRequests: Long,
    val slowCount: Long,
    val slowRatio: Double,
    val avgDurationMs: Int,
    val p95DurationMs: Int,
    val p99DurationMs: Int,
    val baselineP95Ms: Int,
    val degraded: Boolean,
    /** 机器可读原因码（如 SLOW_RATIO_EXCEEDED / P95_SPIKE / SLOW_RATIO_AND_P95_SPIKE）。 */
    val reason: String?,
)

/** 滑动窗口大面积延时劣化诊断报告。 */
data class LatencyDegradationReport(
    val baselineAvgMs: Int,
    val baselineP95Ms: Int,
    val baselineP99Ms: Int,
    val windowMinutes: Int,
    val degradedWindowCount: Int,
    val degraded: Boolean,
    val windows: List<LatencyDegradationWindow>,
)

/** 完整风险分析评估结果。 */
data class AccessLogRiskEvaluation(
    val bruteForceIps: List<RiskIpFinding>,
    val bruteForceAccounts: List<RiskAccountFinding>,
    val pathScanIps: List<RiskIpFinding>,
    val crossTenantProbeIps: List<RiskIpFinding>,
    val highQpsIps: List<RiskIpFinding>,
    val topRiskIps: List<RiskIpFinding>,
    val latencyDegradation: LatencyDegradationReport,
)

/**
 * 访问日志确定性规则化风险与攻击评估器（纯领域逻辑，无框架依赖）。
 */
object AccessLogRiskEvaluator {

    /**
     * 判定单条请求是否为跨租户越权探测：
     * 请求头携带了非空 `X-Tenant-Id`，但未解析出真实租户或两者不一致。
     */
    fun isCrossTenantProbe(requestedTenantId: String?, resolvedTenantId: Long?): Boolean {
        val normalized = requestedTenantId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return resolvedTenantId == null || normalized != resolvedTenantId.toString()
    }

    fun evaluateIp(
        signal: RiskIpSignal,
        windowDurationSeconds: Long,
        thresholds: RiskThresholds = RiskThresholds(),
    ): RiskIpFinding {
        val safeSeconds = windowDurationSeconds.coerceAtLeast(1L)
        val rawQps = signal.totalRequests.toDouble() / safeSeconds.toDouble()
        val roundedQps = round(rawQps * 100.0) / 100.0

        val tags = mutableListOf<RiskTag>()
        var score = 0

        if (signal.status401Count >= thresholds.authFailThreshold) {
            tags += RiskTag.AUTH_BRUTE_FORCE
            score += 35 + min(signal.status401Count, 40L).toInt()
        }
        if (signal.status404Count >= thresholds.scan404Threshold) {
            tags += RiskTag.PATH_SCAN_404
            score += 25 + min(signal.status404Count / 2L, 35L).toInt()
        }
        if (signal.status403Count >= thresholds.forbiddenThreshold) {
            tags += RiskTag.FORBIDDEN_PROBE
            score += 20 + min(signal.status403Count * 2L, 30L).toInt()
        }
        if (signal.crossTenantProbeCount >= thresholds.crossTenantProbeThreshold) {
            tags += RiskTag.CROSS_TENANT_PROBE
            score += 50 + min(signal.crossTenantProbeCount * 5L, 50L).toInt()
        }
        if (signal.totalRequests >= thresholds.highQpsMinRequests && rawQps >= thresholds.highQpsThreshold) {
            tags += RiskTag.HIGH_QPS_BURST
            score += 30 + min((rawQps * 2.0).toInt(), 40)
        }

        return RiskIpFinding(
            clientIp = signal.clientIp,
            country = signal.country,
            province = signal.province,
            city = signal.city,
            totalRequests = signal.totalRequests,
            qps = roundedQps,
            status401Count = signal.status401Count,
            status403Count = signal.status403Count,
            status404Count = signal.status404Count,
            status5xxCount = signal.status5xxCount,
            crossTenantProbeCount = signal.crossTenantProbeCount,
            distinctRequestedTenants = signal.distinctRequestedTenants,
            distinctAccounts = signal.distinctAccounts,
            riskTags = tags,
            riskScore = score,
        )
    }

    fun evaluateAccount(
        signal: RiskAccountSignal,
        thresholds: RiskThresholds = RiskThresholds(),
    ): RiskAccountFinding {
        val tags = mutableListOf<RiskTag>()
        var score = 0
        if (signal.status401Count >= thresholds.authFailThreshold) {
            tags += RiskTag.AUTH_BRUTE_FORCE
            score += 35 + min(signal.status401Count, 40L).toInt()
        }
        if (signal.status403Count >= thresholds.forbiddenThreshold) {
            tags += RiskTag.FORBIDDEN_PROBE
            score += 20 + min(signal.status403Count * 2L, 30L).toInt()
        }
        return RiskAccountFinding(
            accountId = signal.accountId,
            totalRequests = signal.totalRequests,
            status401Count = signal.status401Count,
            status403Count = signal.status403Count,
            distinctIps = signal.distinctIps,
            riskTags = tags,
            riskScore = score,
        )
    }

    fun evaluateLatencyDegradation(
        buckets: List<LatencyWindowBucket>,
        windowMinutes: Int,
        thresholds: RiskThresholds = RiskThresholds(),
    ): LatencyDegradationReport {
        val allDurations = buckets.flatMap { it.durationsMs }
        val baseline = PercentileCalculator.summarize(allDurations)

        val windows = buckets
            .sortedBy { it.windowStart }
            .map { bucket ->
                val stats = PercentileCalculator.summarize(bucket.durationsMs)
                val slowRatio = if (bucket.totalRequests > 0) {
                    round((bucket.slowCount.toDouble() / bucket.totalRequests.toDouble()) * 10_000.0) / 10_000.0
                } else {
                    0.0
                }
                val enoughSamples = bucket.totalRequests >= thresholds.latencyDegradationMinRequests
                val slowRatioHit = enoughSamples && slowRatio >= thresholds.latencyDegradationSlowRatioThreshold
                val p95SpikeHit = enoughSamples &&
                    stats.p95Ms >= thresholds.latencyDegradationMinP95Ms &&
                    (baseline.p95Ms == 0 || stats.p95Ms >= baseline.p95Ms * thresholds.latencyDegradationRatioMultiplier)
                val reason = when {
                    slowRatioHit && p95SpikeHit -> "SLOW_RATIO_AND_P95_SPIKE"
                    slowRatioHit -> "SLOW_RATIO_EXCEEDED"
                    p95SpikeHit -> "P95_SPIKE"
                    else -> null
                }
                LatencyDegradationWindow(
                    windowStart = bucket.windowStart,
                    windowEnd = bucket.windowEnd,
                    totalRequests = bucket.totalRequests,
                    slowCount = bucket.slowCount,
                    slowRatio = slowRatio,
                    avgDurationMs = stats.avgMs,
                    p95DurationMs = stats.p95Ms,
                    p99DurationMs = stats.p99Ms,
                    baselineP95Ms = baseline.p95Ms,
                    degraded = reason != null,
                    reason = reason,
                )
            }

        val degradedCount = windows.count { it.degraded }
        return LatencyDegradationReport(
            baselineAvgMs = baseline.avgMs,
            baselineP95Ms = baseline.p95Ms,
            baselineP99Ms = baseline.p99Ms,
            windowMinutes = windowMinutes,
            degradedWindowCount = degradedCount,
            degraded = degradedCount > 0,
            windows = windows,
        )
    }

    fun evaluate(
        ipSignals: List<RiskIpSignal>,
        accountSignals: List<RiskAccountSignal>,
        latencyBuckets: List<LatencyWindowBucket>,
        windowDurationSeconds: Long,
        windowMinutes: Int = 5,
        thresholds: RiskThresholds = RiskThresholds(),
        limit: Int = 20,
    ): AccessLogRiskEvaluation {
        val safeLimit = limit.coerceIn(1, 100)
        val ipFindings = ipSignals
            .map { evaluateIp(it, windowDurationSeconds, thresholds) }
            .filter { it.riskTags.isNotEmpty() }

        val accountFindings = accountSignals
            .map { evaluateAccount(it, thresholds) }
            .filter { it.riskTags.isNotEmpty() }

        val bruteForceIps = ipFindings
            .filter { RiskTag.AUTH_BRUTE_FORCE in it.riskTags }
            .sortedWith(compareByDescending<RiskIpFinding> { it.status401Count }.thenBy { it.clientIp })
            .take(safeLimit)

        val bruteForceAccounts = accountFindings
            .filter { RiskTag.AUTH_BRUTE_FORCE in it.riskTags }
            .sortedWith(compareByDescending<RiskAccountFinding> { it.status401Count }.thenBy { it.accountId })
            .take(safeLimit)

        val pathScanIps = ipFindings
            .filter { RiskTag.PATH_SCAN_404 in it.riskTags }
            .sortedWith(compareByDescending<RiskIpFinding> { it.status404Count }.thenBy { it.clientIp })
            .take(safeLimit)

        val crossTenantProbeIps = ipFindings
            .filter { RiskTag.CROSS_TENANT_PROBE in it.riskTags || RiskTag.FORBIDDEN_PROBE in it.riskTags }
            .sortedWith(
                compareByDescending<RiskIpFinding> { it.crossTenantProbeCount }
                    .thenByDescending { it.status403Count }
                    .thenBy { it.clientIp },
            )
            .take(safeLimit)

        val highQpsIps = ipFindings
            .filter { RiskTag.HIGH_QPS_BURST in it.riskTags }
            .sortedWith(compareByDescending<RiskIpFinding> { it.qps }.thenByDescending { it.totalRequests }.thenBy { it.clientIp })
            .take(safeLimit)

        val topRiskIps = ipFindings
            .sortedWith(compareByDescending<RiskIpFinding> { it.riskScore }.thenByDescending { it.totalRequests }.thenBy { it.clientIp })
            .take(safeLimit)

        val latencyDegradation = evaluateLatencyDegradation(
            buckets = latencyBuckets,
            windowMinutes = windowMinutes,
            thresholds = thresholds,
        )

        return AccessLogRiskEvaluation(
            bruteForceIps = bruteForceIps,
            bruteForceAccounts = bruteForceAccounts,
            pathScanIps = pathScanIps,
            crossTenantProbeIps = crossTenantProbeIps,
            highQpsIps = highQpsIps,
            topRiskIps = topRiskIps,
            latencyDegradation = latencyDegradation,
        )
    }
}
