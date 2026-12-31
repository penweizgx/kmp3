package com.kmpc.accesslog.application

import com.kmpc.accesslog.application.port.AccessLogOverview
import com.kmpc.accesslog.application.port.AccessLogPageResult
import com.kmpc.accesslog.application.port.AccessLogQueryCriteria
import com.kmpc.accesslog.application.port.AccessLogQueryPort
import com.kmpc.accesslog.application.port.ApiMetricItem
import com.kmpc.accesslog.application.port.ApiMetricSortBy
import com.kmpc.accesslog.application.port.SecurityAlertsSummary
import com.kmpc.accesslog.application.query.AccessLogQueryService
import com.kmpc.accesslog.application.query.AccessLogSearchRequest
import com.kmpc.accesslog.domain.AccessLogEntry
import com.kmpc.accesslog.domain.AccessLogPermissions
import com.kmpc.accesslog.domain.AccessScope
import com.kmpc.accesslog.domain.IpRegion
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class AccessLogQueryServiceTest {

    private val campus10Entry = sampleEntry(
        id = 1L,
        tenantId = 1001L,
        campusId = 10L,
        accountId = 501L,
        scope = AccessScope.CAMPUS,
        platformAdmin = false,
    )
    private val campus20Entry = sampleEntry(
        id = 2L,
        tenantId = 1001L,
        campusId = 20L,
        accountId = 502L,
        scope = AccessScope.CAMPUS,
        platformAdmin = false,
    )
    private val hqEntry = sampleEntry(
        id = 3L,
        tenantId = 1001L,
        campusId = null,
        accountId = 500L,
        scope = AccessScope.TENANT,
        platformAdmin = false,
    )
    private val platformAdminInTenantEntry = sampleEntry(
        id = 4L,
        tenantId = 1001L,
        campusId = 10L,
        accountId = 1L,
        scope = AccessScope.CAMPUS,
        platformAdmin = true,
    )

    private val stubPort = StubAccessLogQueryPort(
        entries = listOf(campus10Entry, campus20Entry, hqEntry, platformAdminInTenantEntry),
    )
    private val service = AccessLogQueryService(stubPort)

    @Test
    fun `运营平台可查看全量明细含异常类名与原始租户头`() {
        val detail = service.getDetailForPlatform(4L)
        assertEquals("java.lang.IllegalStateException", detail.exceptionClass)
        assertEquals("1001", detail.requestedTenantId)
        assertEquals("""{"name":"test"}""", detail.requestBody)
    }

    @Test
    fun `租户总部可查看本租户全部校区且隐藏内部技术字段但保留脱敏参数`() {
        val hqPrincipal = principal(
            accountId = 500L,
            tenantId = 1001L,
            authorities = setOf(AccessLogPermissions.TENANT_RECORD_READ, AccessLogPermissions.SCOPE_TENANT),
        )

        val page = service.searchForTenant(hqPrincipal, currentCampusId = null, AccessLogSearchRequest())
        assertEquals(1001L, stubPort.lastCriteria?.tenantId)
        assertEquals(true, stubPort.lastCriteria?.excludePlatformAdmin)
        assertEquals(setOf(AccessScope.TENANT, AccessScope.CAMPUS), stubPort.lastCriteria?.accessScopes)
        assertNull(page.items.first().exceptionClass)
        assertNull(page.items.first().requestedTenantId)
        assertNotNull(page.items.first().requestBody)

        // 总部不可查看平台管理员在本租户的操作记录
        val ex = assertFailsWith<BizException> { service.getDetailForTenant(hqPrincipal, null, 4L) }
        assertEquals(ErrorCode.ACCESS_DENIED, ex.errorCode)
    }

    @Test
    fun `校区角色最多看本校区，跨校区查询或查看总部日志均返回 403`() {
        val campusPrincipal = principal(
            accountId = 501L,
            tenantId = 1001L,
            authorities = setOf(AccessLogPermissions.TENANT_RECORD_READ, AccessLogPermissions.SCOPE_CAMPUS),
        )

        // 缺少校区上下文直接 403
        assertEquals(
            ErrorCode.ACCESS_DENIED,
            assertFailsWith<BizException> {
                service.searchForTenant(campusPrincipal, currentCampusId = null, AccessLogSearchRequest())
            }.errorCode,
        )

        // 正常查本校区
        service.searchForTenant(campusPrincipal, currentCampusId = 10L, AccessLogSearchRequest())
        assertEquals(10L, stubPort.lastCriteria?.campusId)
        assertEquals(setOf(AccessScope.CAMPUS), stubPort.lastCriteria?.accessScopes)

        // 尝试篡改筛选条件查 20 校区 → 403
        assertEquals(
            ErrorCode.ACCESS_DENIED,
            assertFailsWith<BizException> {
                service.searchForTenant(campusPrincipal, currentCampusId = 10L, AccessLogSearchRequest(campusId = 20L))
            }.errorCode,
        )

        // 查本校区详情允许；查他校或总部详情 → 403
        assertEquals(1L, service.getDetailForTenant(campusPrincipal, 10L, 1L).id)
        assertEquals(
            ErrorCode.ACCESS_DENIED,
            assertFailsWith<BizException> { service.getDetailForTenant(campusPrincipal, 10L, 2L) }.errorCode,
        )
        assertEquals(
            ErrorCode.ACCESS_DENIED,
            assertFailsWith<BizException> { service.getDetailForTenant(campusPrincipal, 10L, 3L) }.errorCode,
        )
    }

    @Test
    fun `仅持有入口权的普通角色只能查本人日志且不可查统计概览`() {
        val selfPrincipal = principal(
            accountId = 501L,
            tenantId = 1001L,
            authorities = setOf(AccessLogPermissions.TENANT_RECORD_READ),
        )

        service.searchForTenant(selfPrincipal, currentCampusId = null, AccessLogSearchRequest())
        assertEquals(501L, stubPort.lastCriteria?.accountId)

        assertEquals(
            ErrorCode.ACCESS_DENIED,
            assertFailsWith<BizException> {
                service.searchForTenant(selfPrincipal, null, AccessLogSearchRequest(accountId = 502L))
            }.errorCode,
        )
        assertEquals(
            ErrorCode.ACCESS_DENIED,
            assertFailsWith<BizException> {
                service.overviewForTenant(selfPrincipal, null, null, null, null)
            }.errorCode,
        )
    }

    private fun principal(accountId: Long, tenantId: Long, authorities: Set<String>) = AccountPrincipal(
        accountId = accountId,
        tenantId = tenantId,
        employeeId = accountId,
        employeeName = "测试员工",
        authorities = authorities,
        tokenId = "tok-1",
        platformAdmin = false,
    )

    private fun sampleEntry(
        id: Long,
        tenantId: Long,
        campusId: Long?,
        accountId: Long,
        scope: AccessScope,
        platformAdmin: Boolean,
    ) = AccessLogEntry(
        id = id,
        requestId = "req-$id",
        occurredAt = Instant.now(),
        clientIp = "114.114.114.114",
        region = IpRegion("中国", "江苏省", "南京市", "电信"),
        accessScope = scope,
        accountId = accountId,
        resolvedTenantId = tenantId,
        requestedTenantId = tenantId.toString(),
        campusId = campusId,
        platformAdmin = platformAdmin,
        httpMethod = "POST",
        requestUri = "/api/students",
        routePattern = "/api/students",
        queryParams = "page=1",
        requestBody = """{"name":"test"}""",
        httpStatus = 200,
        exceptionClass = "java.lang.IllegalStateException",
        durationMs = 42,
    )

    private class StubAccessLogQueryPort(
        private val entries: List<AccessLogEntry>,
    ) : AccessLogQueryPort {
        var lastCriteria: AccessLogQueryCriteria? = null

        override fun search(criteria: AccessLogQueryCriteria): AccessLogPageResult {
            lastCriteria = criteria
            return AccessLogPageResult(items = entries, total = entries.size.toLong(), page = criteria.page, size = criteria.size)
        }

        override fun findById(id: Long): AccessLogEntry? = entries.firstOrNull { it.id == id }
        override fun findByRequestId(requestId: String): AccessLogEntry? = entries.firstOrNull { it.requestId == requestId }

        override fun overview(criteria: AccessLogQueryCriteria): AccessLogOverview {
            lastCriteria = criteria
            return AccessLogOverview(0, 0, 0, 0, 0, 0, 0, 0, 0, emptyList(), emptyList(), emptyList())
        }

        override fun apiMetrics(criteria: AccessLogQueryCriteria, sortBy: ApiMetricSortBy, limit: Int): List<ApiMetricItem> =
            emptyList()

        override fun securityAlerts(startTime: Instant?, endTime: Instant?, limit: Int): SecurityAlertsSummary =
            SecurityAlertsSummary(0, 0, 0, 0, 0, 0, emptyList())
    }
}
