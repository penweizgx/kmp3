package com.kmpc.accesslog.infrastructure

import com.kmpc.accesslog.application.port.HourlyStatQueryCriteria
import com.kmpc.accesslog.domain.AccessLogEntry
import com.kmpc.accesslog.domain.AccessScope
import com.kmpc.accesslog.domain.ClientType
import com.kmpc.accesslog.domain.IpRegion
import com.kmpc.accesslog.infrastructure.persistence.JdbcAccessLogHourlyStatRepository
import com.kmpc.accesslog.infrastructure.persistence.JdbcAccessLogRepository
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Properties
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 真实 MySQL 集成测试：验证小时级预聚合表幂等 upsert、精确 P95/P99、空维度归一化与 ACC-DEC-03/04 隔离。
 */
class AccessLogHourlyStatJdbcIT {

    private lateinit var jdbc: JdbcTemplate
    private lateinit var logRepository: JdbcAccessLogRepository
    private lateinit var hourlyRepository: JdbcAccessLogHourlyStatRepository
    private val runPrefix = "it-hourly-${UUID.randomUUID().toString().take(8)}-"

    // 使用独立的远期整点窗口，避免与其他测试数据冲突
    private val bucketHour = Instant.parse("2035-01-15T08:00:00Z")

    @BeforeEach
    fun setUp() {
        val props = Properties().apply {
            ClassPathResource("kmp3-test-datasource.properties").inputStream.use { load(it) }
        }
        val url = resolvePlaceholder(props.getProperty("spring.datasource.url"), "DB_URL")
        val username = resolvePlaceholder(props.getProperty("spring.datasource.username"), "DB_USERNAME")
        val password = resolvePlaceholder(props.getProperty("spring.datasource.password"), "DB_PASSWORD")

        val ds = DriverManagerDataSource(url, username, password).apply {
            setDriverClassName("com.mysql.cj.jdbc.Driver")
        }
        ResourceDatabasePopulator(ClassPathResource("kmp3-context-schema/access-log-schema.sql")).execute(ds)
        jdbc = JdbcTemplate(ds)
        logRepository = JdbcAccessLogRepository(jdbc)
        hourlyRepository = JdbcAccessLogHourlyStatRepository(
            jdbc = jdbc,
            clock = Clock.fixed(bucketHour.plusSeconds(3700), ZoneOffset.UTC),
        )
        cleanWindow()
    }

    @AfterEach
    fun tearDown() {
        cleanWindow()
    }

    private fun cleanWindow() {
        jdbc.update("DELETE FROM p_access_log WHERE request_id LIKE ?", "$runPrefix%")
        jdbc.update("DELETE FROM p_access_log_hourly_stat WHERE bucket_hour = ?", "2035-01-15 08:00:00")
    }

    @Test
    fun `重复聚合同一小时窗口保持幂等并正确计算精确 P95 与 P99`() {
        val entries = mutableListOf<AccessLogEntry>()
        // 20 条同一租户/校区/路由/地域请求，耗时 100..2000ms，其中 11 条为慢请求
        for (i in 1..20) {
            entries += AccessLogEntry(
                requestId = "${runPrefix}ok-$i",
                occurredAt = bucketHour.plusSeconds(i.toLong() * 10),
                clientIp = if (i % 2 == 0) "114.114.114.1" else "114.114.114.2",
                region = IpRegion("中国", "浙江省", "杭州市", "电信"),
                accessScope = AccessScope.CAMPUS,
                accountId = 5000L + (i % 3),
                resolvedTenantId = 9001001L,
                requestedTenantId = "9001001",
                campusId = 2001L,
                httpMethod = "GET",
                requestUri = "/api/it-students",
                routePattern = "/api/it-students",
                clientType = ClientType.WEB,
                httpStatus = if (i == 20) 500 else 200,
                durationMs = i * 100,
                isSlow = i * 100 >= 1000,
            )
        }
        // 平台管理员在租户内的请求 -> 预聚合时强制归入 PLATFORM
        entries += AccessLogEntry(
            requestId = "${runPrefix}padmin",
            occurredAt = bucketHour.plusSeconds(300),
            clientIp = "10.0.0.2",
            region = IpRegion.INTERNAL,
            accessScope = AccessScope.CAMPUS,
            accountId = 1L,
            platformAdmin = true,
            resolvedTenantId = 9001001L,
            requestedTenantId = "9001001",
            campusId = 2001L,
            httpMethod = "GET",
            requestUri = "/api/it-students",
            routePattern = "/api/it-students",
            httpStatus = 200,
            durationMs = 20,
        )
        // 匿名跨租户探测（tenant/campus/route/region 为空，测试非空归一化键幂等性）
        entries += AccessLogEntry(
            requestId = "${runPrefix}probe-1",
            occurredAt = bucketHour.plusSeconds(400),
            clientIp = "203.0.113.88",
            region = IpRegion.UNKNOWN,
            accessScope = AccessScope.ANONYMOUS,
            resolvedTenantId = null,
            requestedTenantId = "9009999",
            campusId = null,
            httpMethod = "GET",
            requestUri = "/api/secret",
            routePattern = null,
            httpStatus = 403,
            durationMs = 15,
        )
        entries += AccessLogEntry(
            requestId = "${runPrefix}probe-2",
            occurredAt = bucketHour.plusSeconds(410),
            clientIp = "203.0.113.88",
            region = IpRegion.UNKNOWN,
            accessScope = AccessScope.ANONYMOUS,
            resolvedTenantId = null,
            requestedTenantId = "9009999",
            campusId = null,
            httpMethod = "GET",
            requestUri = "/api/secret",
            routePattern = null,
            httpStatus = 401,
            durationMs = 12,
        )

        logRepository.insertBatch(entries)

        val firstRun = hourlyRepository.aggregateHour(bucketHour)
        val secondRun = hourlyRepository.aggregateHour(bucketHour)
        assertEquals(3, firstRun)
        assertEquals(3, secondRun)

        val rowCount = jdbc.queryForObject(
            "SELECT COUNT(*) FROM p_access_log_hourly_stat WHERE bucket_hour = ?",
            Long::class.java,
            "2035-01-15 08:00:00",
        )
        assertEquals(3L, rowCount)

        // 租户视角仅能看到 CAMPUS（20 条），不包含 platform_admin 与 ANONYMOUS 探测
        val tenantResult = hourlyRepository.query(
            HourlyStatQueryCriteria(
                startTime = bucketHour,
                endTime = bucketHour.plusSeconds(3599),
                tenantId = 9001001L,
                campusId = 2001L,
                accessScopes = setOf(AccessScope.CAMPUS),
            ),
        )
        assertEquals(20L, tenantResult.totalRequests)
        assertEquals(1L, tenantResult.error5xxCount)
        assertEquals(11L, tenantResult.slowCount)
        assertEquals(1900, tenantResult.p95DurationMs)
        assertEquals(2000, tenantResult.p99DurationMs)
        assertEquals(2000, tenantResult.maxDurationMs)
        val campusItem = tenantResult.items.single()
        assertEquals(2, campusItem.uniqueIpCount)
        assertEquals(3, campusItem.uniqueAccountCount)

        // 平台视角可见全部 3 组共 23 条（含匿名空维度归一化行与 platform_admin）
        val platformResult = hourlyRepository.query(
            HourlyStatQueryCriteria(
                startTime = bucketHour,
                endTime = bucketHour.plusSeconds(3599),
            ),
        )
        assertEquals(23L, platformResult.totalRequests)
        val anonItem = platformResult.items.single { it.accessScope == AccessScope.ANONYMOUS }
        assertEquals(0L, anonItem.tenantKey)
        assertEquals(0L, anonItem.campusKey)
        assertEquals("", anonItem.ipCountry)
        assertEquals("", anonItem.ipProvince)
        assertEquals(1L, anonItem.riskAuthFailCount)
        assertEquals(2L, anonItem.riskForbiddenCount)

        // 风险采样查询可准确识别跨租户探测 IP
        val ipSignals = hourlyRepository.loadRiskIpSignals(
            startTime = bucketHour,
            endTime = bucketHour.plusSeconds(3599),
            limit = 20,
        )
        val probeSignal = ipSignals.single { it.clientIp == "203.0.113.88" }
        assertEquals(2L, probeSignal.crossTenantProbeCount)
        assertEquals(1L, probeSignal.status401Count)
        assertEquals(1L, probeSignal.status403Count)

        // 延时分桶查询覆盖本窗口样本
        val buckets = hourlyRepository.loadLatencyWindowBuckets(
            startTime = bucketHour,
            endTime = bucketHour.plusSeconds(3599),
            windowMinutes = 15,
        )
        assertTrue(buckets.isNotEmpty())
        assertEquals(23L, buckets.sumOf { it.totalRequests })
    }

    private fun resolvePlaceholder(raw: String, envKey: String): String {
        val pattern = Regex("""\$\{$envKey:([^}]+)}""")
        return pattern.replace(raw) { match ->
            System.getenv(envKey)?.takeIf { it.isNotBlank() } ?: match.groupValues[1]
        }
    }
}
