package com.kmpc.attendance.application.query

import com.kmpc.attendance.support.AttendanceAccessFixture
import com.kmpc.contracts.port.AttendanceTeaching
import com.kmpc.contracts.port.AttendanceTransfer
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.vo.ClazzStatus
import java.time.YearMonth
import kotlin.test.*

class AttendanceAccessGuardTest {
    private val fixture = AttendanceAccessFixture()
    private val month = YearMonth.of(2026, 11)

    @Test
    fun `当前任教资格排除未来并保留生效前的本班真实历史`() {
        assertEquals(listOf(403L), fixture.guard.accessScope(fixture.principal, fixture.campus).clazzes.map { it.clazzId })
        fixture.guard.requireStudentDay(fixture.principal, fixture.campus, fixture.student, 403, month.atDay(20), fixture.action)
        fixture.teachingRows = listOf(AttendanceTeaching(403, fixture.today.plusDays(1)))
        assertDenied { fixture.guard.accessScope(fixture.principal, fixture.campus) }
    }

    @Test
    fun `动作与范围都必须有且旧日维护码不自动获得范围`() {
        fixture.permissions = setOf(fixture.action, AttendancePermissions.SCOPE_READ)
        assertDenied { fixture.guard.accessScope(fixture.principal, fixture.campus) }
        fixture.permissions = setOf(AttendancePermissions.CLAZZ_MAINTAIN)
        assertDenied { fixture.guard.accessScope(fixture.principal, fixture.campus) }
    }

    @Test
    fun `当前员工单位校区租户必须分别匹配`() {
        assertDenied { fixture.guard.accessScope(fixture.principal.copy(tenantId = 9000902), fixture.campus) }
        fixture.employee = fixture.employee!!.copy(unitId = 999)
        assertDenied { fixture.guard.accessScope(fixture.principal, fixture.campus) }
        fixture.employee = null
        assertDenied { fixture.guard.accessScope(fixture.principal, fixture.campus) }
    }

    @Test
    fun `平台全量码不能代替当前员工角色权限而真实授予可通过`() {
        val platform = fixture.principal.copy(platformAdmin = true, authorities = fixture.permissions + AttendancePermissions.CAMPUS_MANAGE)
        fixture.permissions = emptySet()
        assertDenied { fixture.guard.accessScope(platform, fixture.campus) }
        fixture.permissions = setOf(AttendancePermissions.SCOPE_READ, AttendancePermissions.CLAZZ_MAINTAIN)
        assertEquals(AttendanceAccessScopeType.CLAZZ, fixture.guard.accessScope(platform, fixture.campus).scope)
    }

    @Test
    fun `校区资格优先且保留历史已结班及零班级`() {
        fixture.permissions += AttendancePermissions.CAMPUS_MANAGE
        fixture.allClasses = fixture.allClasses.map { it.copy(status = ClazzStatus.CLOSED) }
        val scope = fixture.guard.accessScope(fixture.principal, fixture.campus)
        assertEquals(AttendanceAccessScopeType.CAMPUS, scope.scope)
        assertTrue(scope.clazzes.all { it.closed })
        fixture.allClasses = emptyList()
        assertEquals(emptyList(), fixture.guard.accessScope(fixture.principal, fixture.campus).clazzes)
    }

    @Test
    fun `仍有当前任教的已结班历史不会被隐式删掉`() {
        fixture.allClasses = fixture.allClasses.map { it.copy(status = ClazzStatus.CLOSED) }
        assertEquals(listOf(403L), fixture.guard.accessScope(fixture.principal, fixture.campus).clazzes.map { it.clazzId })
    }

    @Test
    fun `当前目标主班老师沿真实同月多跳链访问该生原班日期`() {
        assertEquals(listOf(501L, 502L, 503L), allowed().map { it.membershipId })
        fixture.guard.requireStudentDay(fixture.principal, fixture.campus, fixture.student, 401, month.atDay(5), fixture.action)
        assertDenied { fixture.guard.requireStudentDay(fixture.principal, fixture.campus, 999, 401, month.atDay(5), fixture.action) }
        assertDenied { fixture.guard.requireClass(fixture.principal, fixture.campus, 401, fixture.action) }
    }

    @Test
    fun `源班老师只见本班历史且学生转出后不继续扩其他班日期`() {
        fixture.teachingRows = listOf(AttendanceTeaching(402, fixture.today.minusDays(1)))
        assertEquals(listOf(502L), allowed().map { it.membershipId })
        assertDenied { fixture.guard.requireStudentDay(fixture.principal, fixture.campus, fixture.student, 401, month.atDay(5), fixture.action) }
    }

    @Test
    fun `旧数据无可信来源不从相邻日期造链`() {
        fixture.links = emptyList()
        assertEquals(listOf(503L), allowed().map { it.membershipId })
    }

    @Test
    fun `月首转班可止于上月来源且后续同月多跳不扩上月`() {
        val a = fixture.member(501, 401, 1, 9).copy(
            membershipFrom = month.minusMonths(1).atDay(1), membershipTo = month.atDay(1).minusDays(1),
        )
        fixture.memberships = listOf(a, fixture.member(502, 402, 1, 19), fixture.member(503, 403, 20, null))
        fixture.links = listOf(
            AttendanceTransfer(fixture.student, fixture.campus, 501, 502, 401, 402, month.atDay(1)), fixture.links.last(),
        )
        assertEquals(listOf(502L, 503L), allowed().map { it.membershipId })
        fixture.teachingRows = listOf(AttendanceTeaching(402, fixture.today.minusDays(1)))
        fixture.memberships = listOf(a, fixture.member(502, 402, 1, null))
        assertEquals(listOf(502L), allowed().map { it.membershipId })
    }

    @Test
    fun `错误或循环转班来源明确失败而不是扩展授权`() {
        fixture.links = listOf(fixture.links.last().copy(fromMembershipId = 999))
        assertFailsWith<IllegalStateException> { allowed() }
        fixture.links = listOf(AttendanceTransfer(fixture.student, fixture.campus, 503, 503, 403, 403, month.atDay(20)))
        assertFailsWith<IllegalStateException> { allowed() }
    }

    @Test
    fun `撤任撤权后旧主体也不能继续读取且上游失败不伪装空权限`() {
        val old = fixture.principal
        fixture.teachingRows = emptyList()
        assertDenied { fixture.guard.accessScope(old, fixture.campus) }
        fixture.permissions = setOf(AttendancePermissions.SCOPE_READ, AttendancePermissions.CAMPUS_MANAGE)
        val admin = fixture.principal
        fixture.failure = IllegalStateException("上游失败")
        assertFailsWith<IllegalStateException> { fixture.guard.accessScope(admin, fixture.campus) }
    }

    private fun allowed() = fixture.guard.authorizedMemberships(fixture.principal, fixture.campus, fixture.student, month, fixture.action)
    private fun assertDenied(block: () -> Unit) { assertEquals(403, assertFailsWith<BizException>(block = block).errorCode.code) }
}
