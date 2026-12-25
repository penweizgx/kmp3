package com.kmpc.staffing.domain.link

import com.kmpc.platform.domain.InvariantViolationException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `EmployeeAccountLink` 的单测：注销是终止态、跨租户员工 id 不得关联、时间单调。
 *
 * "同账号同租户只有一条有效关联"这条**聚合看不到别的行**，无法在此测——
 * 它由应用层预检查 + 数据库唯一索引（`p_employee_account_link` 的 `active_flag` 索引）保证，
 * 证据在集成测试里（真库上并发/重复写入）。
 */
class EmployeeAccountLinkTest {

    private val tenantId = 9000701L
    private val employeeId = 900070100001L

    /** 关联 id（生产里由 `IdGenerator` 发放的雪花号；单测取固定值即可）。 */
    private val linkId = 8_000_000_000_001L

    /** 账号 id（`p_account` 主键，平台级；单测只把它当关联的一端）。 */
    private val accountId = 7_000_000_000_001L

    private val linkedAt = Instant.parse("2026-09-01T00:00:00Z")

    private fun link(): EmployeeAccountLink = EmployeeAccountLink.link(
        linkId = linkId,
        tenantId = tenantId,
        accountId = accountId,
        employeeId = employeeId,
        linkedAt = linkedAt,
    )

    @Test
    fun `建立关联产生 E6，状态为生效`() {
        val link = link()
        val event = link.pullPendingEvents().single()
        assertTrue(event is EmployeeAccountLinkedEvt)
        assertEquals(employeeId, event.employeeId)
        assertEquals(accountId, event.accountId)
        assertTrue(link.isActive)
        assertEquals(LinkStatus.ACTIVE, link.status)
    }

    @Test
    fun `员工 id 必须属于该租户`() {
        assertFailsWith<InvariantViolationException> {
            EmployeeAccountLink.link(
                linkId = linkId + 1,
                tenantId = tenantId,
                accountId = accountId,
                employeeId = 900070200001L,
                linkedAt = linkedAt,
            )
        }
    }

    /**
     * 租户与账号不能为空。
     *
     * 口径随类型归一而变：字符串时代"空"是 `""`，现在是 `Long` 里的**非正值**
     * （聚合的守卫就是 `tenantId > 0` / `accountId > 0`），断言的意图不变。
     */
    @Test
    fun `租户与账号不能为空`() {
        assertFailsWith<InvariantViolationException> {
            EmployeeAccountLink.link(linkId, 0L, accountId, employeeId, linkedAt)
        }
        assertFailsWith<InvariantViolationException> {
            EmployeeAccountLink.link(linkId, tenantId, 0L, employeeId, linkedAt)
        }
    }

    @Test
    fun `注销产生 E7 并记录原因与时间`() {
        val link = link()
        link.pullPendingEvents()

        val revokedAt = linkedAt.plusSeconds(600)
        link.revoke("员工离职", revokedAt = revokedAt)

        val event = link.pullPendingEvents().single()
        assertTrue(event is EmployeeAccountLinkRevokedEvt)
        assertEquals("员工离职", event.reason)
        assertFalse(link.isActive)
        assertEquals(LinkStatus.REVOKED, link.status)
        assertEquals(revokedAt, link.revokedAt)
    }

    @Test
    fun `注销是终止态：不可重复注销，也不得早于建立时间`() {
        val link = link()
        assertFailsWith<InvariantViolationException> { link.revoke(null, revokedAt = linkedAt.minusSeconds(1)) }

        link.revoke(null, revokedAt = linkedAt.plusSeconds(1))
        assertFailsWith<InvariantViolationException> { link.revoke(null, revokedAt = linkedAt.plusSeconds(2)) }
    }

    @Test
    fun `rehydrate 保留历史状态且不产生事件`() {
        val revoked = EmployeeAccountLink.rehydrate(
            linkId = linkId,
            tenantId = tenantId,
            accountId = accountId,
            employeeId = employeeId,
            status = LinkStatus.REVOKED,
            linkedAt = linkedAt,
            revokedAt = linkedAt.plusSeconds(10),
            revokedReason = "换账号",
            version = 3L,
        )
        assertFalse(revoked.isActive)
        assertEquals("换账号", revoked.revokedReason)
        assertEquals(3, revoked.version)
        assertTrue(revoked.pullPendingEvents().isEmpty())
    }
}
