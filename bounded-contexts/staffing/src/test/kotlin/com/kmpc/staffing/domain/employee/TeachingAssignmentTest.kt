package com.kmpc.staffing.domain.employee

import com.kmpc.contracts.vo.TeachingType
import com.kmpc.platform.domain.InvariantViolationException
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 任教段的不变量单测（需求 3：起止日期、可多班、跨校区）。
 *
 * 覆盖三件在 v2 里**不可能**表达的事（那时只有无类型、无时间段的 `clazzIds`）：
 * 1. 同一 `(班级, 类型)` 至多一条**开放段**；
 * 2. 解除是**截断**（保留历史），当日建立当日解除才物理移除；
 * 3. 派生角色只来自**开放段**（带完班不再持有班主任权限）。
 */
class TeachingAssignmentTest {

    private val tenantId = 9000701L
    private val unitId = 900070100001L
    private val otherUnitId = 900070100002L
    private val now = Instant.parse("2026-09-01T00:00:00Z")
    private val today = LocalDate.of(2026, 9, 1)

    private fun employee(): Employee = Employee.onboard(
        employeeId = EmployeeNumbering.employeeId(tenantId, 1),
        tenantId = tenantId,
        profile = EmployeeProfile(name = "张三", phone = "13999990001", onboardedAt = now),
        unitId = unitId,
    ).also { it.pullPendingEvents() }

    @Test
    fun `同一班级同类型至多一条开放段`() {
        val clazzId = TestNodeIds.subNodeId(unitId, 2)
        val employee = employee()
        employee.assignTeaching(clazzId, TeachingType.HEAD_TEACHER, today, changedAt = now)

        val exception = assertFailsWith<InvariantViolationException> {
            employee.assignTeaching(clazzId, TeachingType.HEAD_TEACHER, today, changedAt = now)
        }
        assertTrue(exception.message!!.contains("已有未结束的同类任教段"), exception.message!!)

        // 不同类型可以并存（一个人可以在同一个班既当班主任又当任课老师——业务允许）
        employee.assignTeaching(clazzId, TeachingType.TEACHER, today, changedAt = now)
        assertEquals(2, employee.teachings.size)
    }

    @Test
    fun `可以在多个班级同时任教`() {
        val employee = employee()
        val clazzA = TestNodeIds.subNodeId(unitId, 2)
        val clazzB = TestNodeIds.subNodeId(unitId, 3)
        employee.assignTeaching(clazzA, TeachingType.HEAD_TEACHER, today, changedAt = now)
        employee.assignTeaching(clazzB, TeachingType.TEACHER, today, changedAt = now)

        assertEquals(2, employee.teachings.size)
        assertEquals(setOf(clazzA, clazzB), employee.teachings.map { it.clazzId }.toSet())
    }

    @Test
    fun `跨校区任教合法（v3 放开的约束）`() {
        val foreignClazz = TestNodeIds.subNodeId(otherUnitId, 2)
        val employee = employee()

        // v2 会在这里抛"班级必须挂在员工所属单位下"；v3 明确允许
        employee.assignTeaching(foreignClazz, TeachingType.LIFE_TEACHER, today, changedAt = now)
        assertEquals(1, employee.teachings.size)
        assertEquals(foreignClazz, employee.teachings.single().clazzId)
    }

    @Test
    fun `解除任教是截断而不是删除`() {
        val clazzId = TestNodeIds.subNodeId(unitId, 2)
        val employee = employee()
        employee.assignTeaching(clazzId, TeachingType.HEAD_TEACHER, today, changedAt = now)
        employee.pullPendingEvents()

        val released = employee.releaseTeaching(
            clazzId = clazzId,
            type = TeachingType.HEAD_TEACHER,
            releasedEndDate = LocalDate.of(2026, 9, 30),
            physicallyRemoved = false,
            changedAt = now,
        )

        assertTrue(released)
        val assignment = employee.teachings.single()
        assertFalse(assignment.isOpen, "解除后不再是开放段")
        assertEquals(LocalDate.of(2026, 9, 30), assignment.endDate, "历史段保留（答得出'带到什么时候'）")
        val event = employee.pullPendingEvents().single()
        assertTrue(event is TeachingReleasedEvt)
        assertFalse(event.physicallyRemoved)
    }

    @Test
    fun `当日建立当日解除走物理移除`() {
        val clazzId = TestNodeIds.subNodeId(unitId, 2)
        val employee = employee()
        employee.assignTeaching(clazzId, TeachingType.TEACHER, today, changedAt = now)
        employee.pullPendingEvents()

        employee.releaseTeaching(
            clazzId = clazzId,
            type = TeachingType.TEACHER,
            releasedEndDate = today,
            physicallyRemoved = true,
            changedAt = now,
        )

        assertTrue(employee.teachings.isEmpty(), "当日建当日撤留一段 from==end 的记录没有信息量")
        val event = employee.pullPendingEvents().single()
        assertTrue(event is TeachingReleasedEvt)
        assertTrue(event.physicallyRemoved)
        assertEquals(null, event.releasedEndDate)
    }

    @Test
    fun `解除不存在的开放段返回 false（不抛异常）`() {
        val employee = employee()
        assertFalse(
            employee.releaseTeaching(
                clazzId = TestNodeIds.subNodeId(unitId, 2),
                type = TeachingType.TEACHER,
                releasedEndDate = today,
                physicallyRemoved = false,
                changedAt = now,
            ),
        )
    }

    @Test
    fun `解除后可以重新分配，形成多段历史`() {
        val clazzId = TestNodeIds.subNodeId(unitId, 2)
        val employee = employee()
        employee.assignTeaching(clazzId, TeachingType.HEAD_TEACHER, today, changedAt = now)
        employee.releaseTeaching(clazzId, TeachingType.HEAD_TEACHER, LocalDate.of(2026, 9, 30), false, now)
        employee.assignTeaching(clazzId, TeachingType.HEAD_TEACHER, LocalDate.of(2026, 11, 1), now)

        assertEquals(2, employee.teachings.size, "同一对（员工,班级,类型）可以有多段历史")
        assertEquals(1, employee.teachings.count { it.isOpen })
    }

    @Test
    fun `派生角色只来自开放段`() {
        val employee = employee()
        val clazzA = TestNodeIds.subNodeId(unitId, 2)
        val clazzB = TestNodeIds.subNodeId(unitId, 3)
        employee.assignTeaching(clazzA, TeachingType.HEAD_TEACHER, today, changedAt = now)
        employee.assignTeaching(clazzB, TeachingType.LIFE_TEACHER, today, changedAt = now)
        assertEquals(setOf("teacher-head", "teacher-life"), employee.derivedRoleCodes())

        // 解除 A：班主任角色随即消失（"带完班不再持有班主任权限"）
        employee.releaseTeaching(clazzA, TeachingType.HEAD_TEACHER, today, true, now)
        assertEquals(setOf("teacher-life"), employee.derivedRoleCodes())
    }

    @Test
    fun `有效角色 = 显式授予 并 任教派生`() {
        val employee = Employee.onboard(
            employeeId = EmployeeNumbering.employeeId(tenantId, 2),
            tenantId = tenantId,
            profile = EmployeeProfile(name = "李四", phone = "13999990002", onboardedAt = now),
            unitId = unitId,
            roleCodes = setOf("tenant-admin"),
        )
        employee.assignTeaching(TestNodeIds.subNodeId(unitId, 2), TeachingType.TEACHER, today, changedAt = now)

        assertEquals(setOf("tenant-admin", "teacher"), employee.effectiveRoleCodes())
        // 显式集合本身不含派生角色（派生是读时计算，不落库）
        assertEquals(setOf("tenant-admin"), employee.roleCodes)
    }

    @Test
    fun `任教段起始日期晚于结束日期被拒`() {
        assertFailsWith<InvariantViolationException> {
            TeachingAssignment(
                clazzId = 1L,
                type = TeachingType.TEACHER,
                fromDate = LocalDate.of(2026, 9, 10),
                endDate = LocalDate.of(2026, 9, 1),
            )
        }
    }

    @Test
    fun `班级结班截断该班全部开放段，且幂等`() {
        val clazzId = TestNodeIds.subNodeId(unitId, 2)
        val employee = employee()
        employee.assignTeaching(clazzId, TeachingType.HEAD_TEACHER, today, changedAt = now)
        employee.assignTeaching(clazzId, TeachingType.TEACHER, today, changedAt = now)
        employee.pullPendingEvents()

        val closedDate = LocalDate.of(2026, 9, 30)
        assertEquals(2, employee.truncateTeachingsOnClazzClosed(clazzId, closedDate, now))
        assertTrue(employee.teachings.none { it.isOpen })
        assertEquals(2, employee.pullPendingEvents().size)

        // 幂等：再截断一次无事发生
        assertEquals(0, employee.truncateTeachingsOnClazzClosed(clazzId, closedDate, now))
        assertTrue(employee.pullPendingEvents().isEmpty())
    }
}
