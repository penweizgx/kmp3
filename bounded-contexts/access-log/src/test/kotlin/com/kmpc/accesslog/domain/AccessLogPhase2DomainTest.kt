package com.kmpc.accesslog.domain

import com.kmpc.accesslog.application.port.AccessLogHourlyStatPort
import com.kmpc.accesslog.application.port.AccessLogOverview
import com.kmpc.accesslog.application.port.AccessLogPageResult
import com.kmpc.accesslog.application.port.AccessLogQueryCriteria
import com.kmpc.accesslog.application.port.AccessLogQueryPort
import com.kmpc.accesslog.application.port.ApiMetricItem
import com.kmpc.accesslog.application.port.ApiMetricSortBy
import com.kmpc.accesslog.application.port.HourlyStatQueryCriteria
import com.kmpc.accesslog.application.port.HourlyStatQueryResult
import com.kmpc.accesslog.application.port.SecurityAlertsSummary
import com.kmpc.accesslog.application.query.AccessLogQueryService
import com.kmpc.accesslog.infrastructure.async.AccessLogHourlyAggregationJob
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccessLogPhase2DomainTest {

    @Test
    fun `PercentileCalculator uses exact nearest-rank percentiles and handles edge cases`() {
        assertEquals(0, PercentileCalculator.p95(emptyList()))
        assertEquals(0, PercentileCalculator.p99(emptyList()))
        assertEquals(LatencyPercentiles.EMPTY, PercentileCalculator.summarize(emptyList()))

        assertEquals(42, PercentileCalculator.p95(listOf(42)))
        assertEquals(42, PercentileCalculator.p99(listOf(42)))

        val samples = (100 downTo 1).toList()
        val summary = PercentileCalculator.summarize(samples)
        assertEquals(51, summary.avgMs)
        assertEquals(95, summary.p95Ms)
        assertEquals(99, summary.p99Ms)
        assertEquals(100, summary.maxMs)
        assertEquals(5050L, summary.totalMs)
        assertEquals(1, PercentileCalculator.percentile(samples, 0.0))
        assertEquals(100, PercentileCalculator.percentile(samples, 100.0))
    }

    @Test
    fun `AccessLogRiskEvaluator classifies brute force, 404 scan, cross-tenant probe, high QPS, and latency degradation`() {
        assertTrue(AccessLogRiskEvaluator.isCrossTenantProbe("200", 100L))
        assertTrue(AccessLogRiskEvaluator.isCrossTenantProbe("bad-tenant", null))
        assertFalse(AccessLogRiskEvaluator.isCrossTenantProbe("100", 100L))
        assertFalse(AccessLogRiskEvaluator.isCrossTenantProbe("  ", 100L))
        assertFalse(AccessLogRiskEvaluator.isCrossTenantProbe(null, null))

        val thresholds = RiskThresholds(
            authFailThreshold = 10,
            scan404Threshold = 20,
            forbiddenThreshold = 5,
            crossTenantProbeThreshold = 1,
            highQpsThreshold = 5.0,
            highQpsMinRequests = 100,
            latencyWindowMinutes = 5,
            latencyDegradationSlowRatioThreshold = 0.25,
            latencyDegradationMinRequests = 10,
            latencyDegradationRatioMultiplier = 2.0,
            latencyDegradationMinP95Ms = 500,
        )

        val ipSignals = listOf(
            RiskIpSignal(clientIp = "1.1.1.1", totalRequests = 15, status401Count = 12),
            RiskIpSignal(clientIp = "2.2.2.2", totalRequests = 30, status404Count = 25),
            RiskIpSignal(clientIp = "3.3.3.3", totalRequests = 8, status403Count = 6, crossTenantProbeCount = 2),
            RiskIpSignal(clientIp = "4.4.4.4", totalRequests = 600, status401Count = 0),
            RiskIpSignal(clientIp = "5.5.5.5", totalRequests = 5, status401Count = 1),
        )
        val accountSignals = listOf(
            RiskAccountSignal(accountId = 9001L, totalRequests = 20, status401Count = 15, distinctIps = 3),
            RiskAccountSignal(accountId = 9002L, totalRequests = 10, status401Count = 2, distinctIps = 1),
        )

        val t0 = Instant.parse("2026-12-30T10:00:00Z")
        val latencyBuckets = listOf(
            LatencyWindowBucket(t0, t0.plusSeconds(300), 10, 0, List(10) { 40 }),
            LatencyWindowBucket(t0.plusSeconds(300), t0.plusSeconds(600), 10, 0, List(10) { 50 }),
            LatencyWindowBucket(t0.plusSeconds(600), t0.plusSeconds(900), 10, 0, List(10) { 45 }),
            LatencyWindowBucket(t0.plusSeconds(900), t0.plusSeconds(1200), 10, 4, List(6) { 50 } + List(4) { 1200 }),
        )

        val eval = AccessLogRiskEvaluator.evaluate(
            ipSignals = ipSignals,
            accountSignals = accountSignals,
            latencyBuckets = latencyBuckets,
            windowDurationSeconds = 60L,
            windowMinutes = 5,
            thresholds = thresholds,
            limit = 10,
        )

        assertEquals(listOf("1.1.1.1"), eval.bruteForceIps.map { it.clientIp })
        assertEquals(listOf(9001L), eval.bruteForceAccounts.map { it.accountId })
        assertEquals(listOf("2.2.2.2"), eval.pathScanIps.map { it.clientIp })
        assertEquals(listOf("3.3.3.3"), eval.crossTenantProbeIps.map { it.clientIp })
        assertTrue(RiskTag.FORBIDDEN_PROBE in eval.crossTenantProbeIps.single().riskTags)
        assertTrue(RiskTag.CROSS_TENANT_PROBE in eval.crossTenantProbeIps.single().riskTags)
        assertEquals(listOf("4.4.4.4"), eval.highQpsIps.map { it.clientIp })
        assertEquals(10.0, eval.highQpsIps.single().qps)
        assertTrue(eval.topRiskIps.none { it.clientIp == "5.5.5.5" })

        assertTrue(eval.latencyDegradation.degraded)
        assertEquals(1, eval.latencyDegradation.degradedWindowCount)
        assertEquals("SLOW_RATIO_EXCEEDED", eval.latencyDegradation.windows.last().reason)
    }

    @Test
    fun `AccessLogHourlyAggregationJob runs lookback windows and tolerates single-window failures`() {
        val now = Instant.parse("2026-12-30T14:05:30Z")
        val calls = mutableListOf<Instant>()
        val stubPort = object : AccessLogHourlyStatPort {
            override fun aggregateHour(hourStart: Instant): Int {
                calls += hourStart
                if (hourStart == Instant.parse("2026-12-30T13:00:00Z")) {
                    throw RuntimeException("simulated transient failure")
                }
                return 3
            }

            override fun query(criteria: HourlyStatQueryCriteria) = emptyResult()
            override fun loadRiskIpSignals(startTime: Instant, endTime: Instant, limit: Int) = emptyList<RiskIpSignal>()
            override fun loadRiskAccountSignals(startTime: Instant, endTime: Instant, limit: Int) = emptyList<RiskAccountSignal>()
            override fun loadLatencyWindowBuckets(startTime: Instant, endTime: Instant, windowMinutes: Int) = emptyList<LatencyWindowBucket>()
        }

        val job = AccessLogHourlyAggregationJob(
            hourlyStatPort = stubPort,
            lookbackHours = 2,
            clock = Clock.fixed(now, ZoneOffset.UTC),
        )
        val total = job.runScheduled()
        assertEquals(6, total)
        assertEquals(
            listOf(
                Instant.parse("2026-12-30T12:00:00Z"),
                Instant.parse("2026-12-30T13:00:00Z"),
                Instant.parse("2026-12-30T14:00:00Z"),
            ),
            calls,
        )
    }

    @Test
    fun `AccessLogQueryService enforces tenant and campus scope on hourly stats and validates time ranges`() {
        var captured: HourlyStatQueryCriteria? = null
        val stubHourly = object : AccessLogHourlyStatPort {
            override fun aggregateHour(hourStart: Instant): Int = 0
            override fun query(criteria: HourlyStatQueryCriteria): HourlyStatQueryResult {
                captured = criteria
                return emptyResult()
            }

            override fun loadRiskIpSignals(startTime: Instant, endTime: Instant, limit: Int) = emptyList<RiskIpSignal>()
            override fun loadRiskAccountSignals(startTime: Instant, endTime: Instant, limit: Int) = emptyList<RiskAccountSignal>()
            override fun loadLatencyWindowBuckets(startTime: Instant, endTime: Instant, windowMinutes: Int) = emptyList<LatencyWindowBucket>()
        }
        val stubQuery = object : AccessLogQueryPort {
            override fun search(criteria: AccessLogQueryCriteria) = AccessLogPageResult(emptyList(), 0, 1, 20)
            override fun findById(id: Long) = null
            override fun overview(criteria: AccessLogQueryCriteria) =
                AccessLogOverview(0, 0, 0, 0, 0, 0, 0, 0, 0, emptyList(), emptyList(), emptyList())
            override fun apiMetrics(criteria: AccessLogQueryCriteria, sortBy: ApiMetricSortBy, limit: Int) = emptyList<ApiMetricItem>()
            override fun securityAlerts(startTime: Instant?, endTime: Instant?, limit: Int) =
                SecurityAlertsSummary(0, 0, 0, 0, 0, 0, emptyList())
        }

        val service = AccessLogQueryService(stubQuery, stubHourly)
        val hqPrincipal = AccountPrincipal(
            accountId = 10L,
            tenantId = 1001L,
            employeeId = 10L,
            employeeName = "HQ",
            authorities = setOf(AccessLogPermissions.TENANT_RECORD_READ, AccessLogPermissions.SCOPE_TENANT),
            tokenId = "t1",
            platformAdmin = false,
        )
        service.hourlyStatsForTenant(hqPrincipal, null, null, null, null, "/api/students")
        assertEquals(1001L, captured?.tenantId)
        assertEquals(setOf(AccessScope.TENANT, AccessScope.CAMPUS), captured?.accessScopes)

        val campusPrincipal = hqPrincipal.copy(
            authorities = setOf(AccessLogPermissions.TENANT_RECORD_READ, AccessLogPermissions.SCOPE_CAMPUS),
        )
        service.hourlyStatsForTenant(campusPrincipal, 20L, null, null, null, null)
        assertEquals(20L, captured?.campusId)
        assertEquals(setOf(AccessScope.CAMPUS), captured?.accessScopes)

        assertEquals(
            ErrorCode.ACCESS_DENIED,
            assertFailsWith<BizException> {
                service.hourlyStatsForTenant(campusPrincipal, 20L, null, null, 30L, null)
            }.errorCode,
        )

        val selfPrincipal = hqPrincipal.copy(authorities = setOf(AccessLogPermissions.TENANT_RECORD_READ))
        assertEquals(
            ErrorCode.ACCESS_DENIED,
            assertFailsWith<BizException> {
                service.hourlyStatsForTenant(selfPrincipal, null, null, null, null, null)
            }.errorCode,
        )

        val t = Instant.parse("2026-12-30T10:00:00Z")
        assertEquals(
            ErrorCode.PARAM_INVALID,
            assertFailsWith<BizException> {
                service.riskAnalysisForPlatform(startTime = t, endTime = t, windowMinutes = 5, limit = 10)
            }.errorCode,
        )
    }

    private fun emptyResult() = HourlyStatQueryResult(
        items = emptyList(),
        series = emptyList(),
        totalRequests = 0L,
        error4xxCount = 0L,
        error5xxCount = 0L,
        slowCount = 0L,
        avgDurationMs = 0,
        p95DurationMs = 0,
        p99DurationMs = 0,
        maxDurationMs = 0,
    )
}
