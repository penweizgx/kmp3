package com.kmpc.staffing.domain.employee

import com.kmpc.contracts.vo.TeachingType
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class EmployeeCollectionIsolationTest {
    private val tenantId = 9000701L
    private val unitId = 900070100001L
    private val departmentId = TestNodeIds.subNodeId(unitId, 1)
    private val now = Instant.parse("2026-09-01T00:00:00Z")
    private val profile = EmployeeProfile(name = "张三", phone = "13999990001", onboardedAt = now)

    @Test
    fun `建档输入集合后续修改不影响聚合及建档事件`() {
        val departments = mutableSetOf(departmentId)
        val roles = mutableSetOf("operator")
        val employee = onboard(departments, roles)
        val event = employee.pullPendingEvents().single() as EmployeeOnboardedEvt

        departments.clear()
        roles.add("manager")

        assertEquals(setOf(departmentId), employee.departmentIds)
        assertEquals(setOf("operator"), employee.roleCodes)
        assertEquals(setOf(departmentId), event.departmentIds)
        assertEquals(setOf("operator"), event.roleCodes)
        assertTrue(employee.pendingEvents.isEmpty())
        assertFailsWith<UnsupportedOperationException> {
            (event.departmentIds as MutableSet<Long>).clear()
        }
        assertFailsWith<UnsupportedOperationException> {
            (event.roleCodes as MutableSet<String>).clear()
        }
    }

    @Test
    fun `恢复聚合时复制部门角色和任教集合`() {
        val departments = mutableSetOf(departmentId)
        val roles = mutableSetOf("operator")
        val teaching = TeachingAssignment(
            clazzId = TestNodeIds.subNodeId(unitId, 2),
            type = TeachingType.TEACHER,
            fromDate = LocalDate.of(2026, 9, 1),
        )
        val teachings = mutableListOf(teaching)
        val employee = Employee.rehydrate(
            employeeId = EmployeeNumbering.employeeId(tenantId, 1),
            tenantId = tenantId,
            profile = profile,
            unitId = unitId,
            departmentIds = departments,
            teachings = teachings,
            roleCodes = roles,
            status = EmployeeStatus.ACTIVE,
            resignedAt = null,
            recordedAt = now,
            version = 1,
        )

        departments.clear()
        roles.clear()
        teachings.clear()

        assertEquals(setOf(departmentId), employee.departmentIds)
        assertEquals(setOf("operator"), employee.roleCodes)
        assertEquals(listOf(teaching), employee.teachings)
        assertTrue(employee.pendingEvents.isEmpty())
        assertCollectionsUnmodifiable(employee)
    }

    @Test
    fun `调整部门保存独立快照且后续调岗不改写既有事件`() {
        val employee = onboard()
        employee.pullPendingEvents()
        val departments = mutableSetOf(departmentId)

        employee.assignDepartments(departments, now)
        val event = employee.pullPendingEvents().single() as EmployeeOrgAssignedEvt
        departments.clear()

        assertEquals(setOf(departmentId), employee.departmentIds)
        employee.transferTo(900070100002L, now)
        assertEquals(setOf(departmentId), event.departmentIds)
        assertFailsWith<UnsupportedOperationException> {
            (event.departmentIds as MutableSet<Long>).clear()
        }
        val transfer = employee.pullPendingEvents().single() as EmployeeOrgAssignedEvt
        assertEquals(setOf(departmentId), transfer.droppedDepartmentIds)
        assertFailsWith<UnsupportedOperationException> {
            (transfer.droppedDepartmentIds as MutableSet<Long>).clear()
        }
    }

    @Test
    fun `业务方法更新后的集合不可从外部修改且角色事件保持原快照`() {
        val employee = onboard(departments = setOf(departmentId))
        employee.pullPendingEvents()
        employee.grantRoles(setOf("operator"), now)
        val event = employee.pullPendingEvents().single() as EmployeeRolesChangedEvt

        employee.grantRoles(setOf("manager"), now)
        employee.assignTeaching(
            clazzId = TestNodeIds.subNodeId(unitId, 2),
            type = TeachingType.TEACHER,
            fromDate = LocalDate.of(2026, 9, 1),
            changedAt = now,
        )

        assertEquals(setOf("operator"), event.roleCodes)
        assertCollectionsUnmodifiable(employee)
        assertFailsWith<UnsupportedOperationException> {
            (event.roleCodes as MutableSet<String>).clear()
        }
    }

    private fun onboard(
        departments: Set<Long> = emptySet(),
        roles: Set<String> = emptySet(),
    ): Employee = Employee.onboard(
        employeeId = EmployeeNumbering.employeeId(tenantId, 1),
        tenantId = tenantId,
        profile = profile,
        unitId = unitId,
        departmentIds = departments,
        roleCodes = roles,
    )

    private fun assertCollectionsUnmodifiable(employee: Employee) {
        assertFailsWith<UnsupportedOperationException> {
            (employee.departmentIds as MutableSet<Long>).clear()
        }
        assertFailsWith<UnsupportedOperationException> {
            (employee.roleCodes as MutableSet<String>).clear()
        }
        assertFailsWith<UnsupportedOperationException> {
            (employee.teachings as MutableList<TeachingAssignment>).clear()
        }
    }
}
