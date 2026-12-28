package com.kmpc.accesslog.infrastructure

import com.kmpc.accesslog.application.port.AccessLogQueryCriteria
import com.kmpc.accesslog.application.port.ApiMetricSortBy
import com.kmpc.accesslog.application.port.IpRegionLookupPort
import com.kmpc.accesslog.domain.AccessLogEntry
import com.kmpc.accesslog.domain.AccessScope
import com.kmpc.accesslog.domain.ClientIpResolver
import com.kmpc.accesslog.domain.ClientType
import com.kmpc.accesslog.domain.IpRegion
import com.kmpc.accesslog.domain.RequestParamSanitizer
import com.kmpc.accesslog.infrastructure.async.AccessLogRetentionJob
import com.kmpc.accesslog.infrastructure.async.AsyncAccessLogDispatcher
import com.kmpc.accesslog.infrastructure.persistence.JdbcAccessLogRepository
import com.kmpc.accesslog.infrastructure.web.AccessLogFilter
import com.kmpc.contracts.security.AccessLogAttributes
import jakarta.servlet.FilterChain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.web.servlet.HandlerMapping
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Properties
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 真实 MySQL 集成测试：验证 Filter 采集、异步批量落库、平台库多维查询/聚合以及 TTL 清理。
 */
class AccessLogFilterAndJdbcIT {

    private lateinit var jdbc: JdbcTemplate
    private lateinit var repository: JdbcAccessLogRepository
    private val runPrefix = "it-access-log-${UUID.randomUUID().toString().take(8)}-"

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
        repository = JdbcAccessLogRepository(jdbc)
    }

    @AfterEach
    fun tearDown() {
        jdbc.update("DELETE FROM p_access_log WHERE request_id LIKE ?", "$runPrefix%")
    }

    @Test
    fun `Filter 拦截真实请求完成 IP 解析、参数脱敏截断并异步落库`() {
        val fixedNow = Instant.parse("2026-12-28T10:00:00Z")
        val dispatcher = AsyncAccessLogDispatcher(
            writer = repository,
            queueCapacity = 100,
            batchSize = 10,
            flushIntervalMs = 200,
            startWorker = false,
        )
        val regionStub = IpRegionLookupPort { ip ->
            if (ip == "114.114.114.114") IpRegion("中国", "江苏省", "南京市", "电信") else IpRegion.UNKNOWN
        }
        val filter = AccessLogFilter(
            dispatcher = dispatcher,
            ipResolver = ClientIpResolver(),
            ipRegionLookup = regionStub,
            paramSanitizer = RequestParamSanitizer(maxQueryLength = 128, maxBodyLength = 128),
            bodyCacheLimitBytes = 256,
            slowThresholdMs = 1000,
            clock = Clock.fixed(fixedNow, ZoneOffset.UTC),
        )

        val requestId = "${runPrefix}filter-1"
        val req = MockHttpServletRequest("POST", "/api/auth/login").apply {
            queryString = "scene=web&token=secretQueryToken"
            contentType = "application/json;charset=UTF-8"
            setContent("""{"phone":"13800001111","password":"MySuperPassword123"}""".toByteArray(StandardCharsets.UTF_8))
            addHeader("X-Request-Id", requestId)
            addHeader("X-Forwarded-For", "9.9.9.9, 114.114.114.114, 172.18.0.2")
            addHeader("X-Tenant-Id", "9000901")
            addHeader("User-Agent", "Mozilla/5.0 Chrome/131.0.0.0")
            remoteAddr = "172.18.0.3"
        }
        val resp = MockHttpServletResponse()

        val chain = FilterChain { servletRequest, servletResponse ->
            // 模拟下游读取请求体、设置路由与身份属性、写出响应
            servletRequest.inputStream.readBytes()
            servletRequest.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/auth/login")
            servletRequest.setAttribute(AccessLogAttributes.ACCOUNT_ID, 88801L)
            servletRequest.setAttribute(AccessLogAttributes.RESOLVED_TENANT_ID, 9000901L)
            servletRequest.setAttribute(AccessLogAttributes.CAMPUS_ID, 90010L)
            servletRequest.setAttribute(AccessLogAttributes.EMPLOYEE_ID, 77701L)
            servletRequest.setAttribute(AccessLogAttributes.EMPLOYEE_NAME, "张老师")
            servletResponse.writer.write("""{"code":0,"data":null,"msg":"ok"}""")
            servletResponse.writer.flush()
        }

        filter.doFilter(req, resp, chain)
        dispatcher.flushNow()

        assertEquals(requestId, resp.getHeader(AccessLogFilter.REQUEST_ID_HEADER))

        val page = repository.search(
            AccessLogQueryCriteria(
                tenantId = 9000901L,
                campusId = 90010L,
                clientIp = "114.114.114.114",
            ),
        )
        assertEquals(1L, page.total)
        val saved = page.items.single()
        assertEquals(requestId, saved.requestId)
        assertEquals("江苏省", saved.region.province)
        assertEquals("南京市", saved.region.city)
        assertEquals("电信", saved.region.isp)
        assertEquals(AccessScope.CAMPUS, saved.accessScope)
        assertEquals(ClientType.WEB, saved.clientType)
        assertEquals("scene=web&token=***", saved.queryParams)
        assertNotNull(saved.requestBody)
        assertFalse(saved.requestBody.contains("MySuperPassword123"))
        assertTrue(saved.requestBody.contains("\"password\":\"***\""))
        assertTrue(saved.responseBytes > 0)
    }

    @Test
    fun `聚合统计、安全告警与 TTL 分批清理均在真实 MySQL 上正确执行`() {
        val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val oldTime = now.minus(45, ChronoUnit.DAYS)

        val entries = listOf(
            // 正常校区慢请求
            AccessLogEntry(
                requestId = "${runPrefix}s1",
                occurredAt = now.minusSeconds(60),
                clientIp = "114.114.114.114",
                region = IpRegion("中国", "浙江省", "杭州市", "电信"),
                accessScope = AccessScope.CAMPUS,
                accountId = 1001L,
                resolvedTenantId = 9000902L,
                requestedTenantId = "9000902",
                campusId = 101L,
                httpMethod = "GET",
                requestUri = "/api/students",
                routePattern = "/api/students",
                clientType = ClientType.WEB,
                httpStatus = 200,
                durationMs = 1800,
                responseBytes = 4096,
                isSlow = true,
            ),
            // 跨租户 403 探测（海外 IP）
            AccessLogEntry(
                requestId = "${runPrefix}s2",
                occurredAt = now.minusSeconds(30),
                clientIp = "198.51.100.77",
                region = IpRegion("美国", "加利福尼亚", "洛杉矶", "AWS"),
                accessScope = AccessScope.ANONYMOUS,
                accountId = 2002L,
                resolvedTenantId = null,
                requestedTenantId = "9000999",
                httpMethod = "GET",
                requestUri = "/api/students",
                routePattern = "/api/students",
                clientType = ClientType.BOT,
                httpStatus = 403,
                errorCode = "10005",
                durationMs = 25,
                isSlow = false,
            ),
            // 45 天前的过期日志（用于测试 TTL 清理）
            AccessLogEntry(
                requestId = "${runPrefix}expired",
                occurredAt = oldTime,
                clientIp = "114.114.114.115",
                region = IpRegion("中国", "北京市", "北京市", "联通"),
                accessScope = AccessScope.TENANT,
                accountId = 1001L,
                resolvedTenantId = 9000902L,
                httpMethod = "GET",
                requestUri = "/api/old",
                routePattern = "/api/old",
                httpStatus = 200,
                durationMs = 15,
            ),
        )
        repository.insertBatch(entries)

        val overview = repository.overview(
            AccessLogQueryCriteria(startTime = now.minusSeconds(120), endTime = now.plusSeconds(10), tenantId = 9000902L),
        )
        assertEquals(1L, overview.totalRequests)
        assertEquals(1L, overview.slowCount)
        assertEquals(1800L, overview.avgDurationMs)

        val metrics = repository.apiMetrics(
            criteria = AccessLogQueryCriteria(startTime = now.minusSeconds(120), endTime = now.plusSeconds(10), tenantId = 9000902L),
            sortBy = ApiMetricSortBy.AVG_DURATION,
            limit = 10,
        )
        assertEquals(1, metrics.size)
        assertEquals("/api/students", metrics.first().routePattern)
        assertEquals(1L, metrics.first().slowCount)

        val alerts = repository.securityAlerts(
            startTime = now.minusSeconds(120),
            endTime = now.plusSeconds(10),
            limit = 10,
        )
        assertTrue(alerts.status403Count >= 1)
        assertTrue(alerts.crossTenantProbeCount >= 1)
        assertTrue(alerts.overseasRequestCount >= 1)
        assertTrue(alerts.topSuspiciousIps.any { it.clientIp == "198.51.100.77" })

        val retentionJob = AccessLogRetentionJob(
            writer = repository,
            retentionDays = 30,
            batchLimit = 100,
            clock = Clock.fixed(now, ZoneOffset.UTC),
        )
        val deleted = retentionJob.purgeExpired()
        assertTrue(deleted >= 1)

        val remainingExpired = jdbc.queryForObject(
            "SELECT COUNT(*) FROM p_access_log WHERE request_id = ?",
            Long::class.java,
            "${runPrefix}expired",
        )
        assertEquals(0L, remainingExpired)
    }

    private fun resolvePlaceholder(raw: String, envKey: String): String {
        val pattern = Regex("""\$\{$envKey:([^}]+)}""")
        return pattern.replace(raw) { match ->
            System.getenv(envKey)?.takeIf { it.isNotBlank() } ?: match.groupValues[1]
        }
    }
}
