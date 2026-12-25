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
 * `Employee` 聚合的不变量单测（纯 Kotlin，不启动 Spring）。
 *
 * 覆盖的都是**离线可判定**的规则：id 形状、档案格式、部门必须挂在所属单位下、
 * 注销是终止态、任教段的开放段唯一性、删除窗口。
 * "这个单位/部门是否真的存在"（问 org-structure）与"这个班级存在吗、是否已结班"
 * （问 org-structure 的班级端口）属于应用层，在这里测不了也不该在这里测
 * ——那条边界正是 `EmployeeCommandHandler` 存在的理由。
 */
class EmployeeTest {

    private val tenantId = 9000701L
    private val unitId = 900070100001L
    private val otherUnitId = 900070100002L
    private val now = Instant.parse("2026-09-01T00:00:00Z")
    private val today = LocalDate.of(2026, 9, 1)

    private fun profile(
        name: String = "张三",
        phone: String = "13999990001",
        gender: Gender? = Gender.MALE,
        idCardNo: String? = null,
        address: String? = null,
        onboardedAt: Instant = now,
    ): EmployeeProfile = EmployeeProfile(
        name = name,
        phone = phone,
        gender = gender,
        idCardNo = idCardNo,
        address = address,
        onboardedAt = onboardedAt,
    )

    private fun onboard(
        sequence: Int = 1,
        name: String = "张三",
        phone: String = "13999990001",
        unit: Long = unitId,
        departments: Set<Long> = emptySet(),
        roles: Set<String> = emptySet(),
    ): Employee = Employee.onboard(
        employeeId = EmployeeNumbering.employeeId(tenantId, sequence),
        tenantId = tenantId,
        profile = profile(name = name, phone = phone),
        unitId = unit,
        departmentIds = departments,
        roleCodes = roles,
    )

    @Test
    fun `建档产生 E1 事件并带上全部初始挂载与档案`() {
        val departmentId = TestNodeIds.subNodeId(unitId, 1)
        val employee = onboard(departments = setOf(departmentId), roles = setOf("teacher"))

        val events = employee.pullPendingEvents()
        assertEquals(1, events.size, "建档只产生一个事件")
        val event = events.single()
        assertTrue(event is EmployeeOnboardedEvt)
        assertEquals(employee.id.toString(), event.aggregateId)
        assertEquals(tenantId, event.tenantId)
        assertEquals(setOf(departmentId), event.departmentIds)
        assertEquals(setOf("teacher"), event.roleCodes)
        assertEquals("张三", event.name)
        assertEquals("13999990001", event.phone)
        assertEquals(Gender.MALE, event.gender)
    }

    @Test
    fun `员工 id 必须是本租户的 12 位编号`() {
        // 别的租户的员工 id：跨租户写入的前置防线
        assertFailsWith<InvariantViolationException> {
            Employee.onboard(
                employeeId = 900070200001L,
                tenantId = tenantId,
                profile = profile(),
                unitId = unitId,
            )
        }
        // 形状不对（11 位）
        assertFailsWith<InvariantViolationException> {
            Employee.onboard(
                employeeId = 90007010001L,
                tenantId = tenantId,
                profile = profile(),
                unitId = unitId,
            )
        }
    }

    @Test
    fun `姓名去空白后不得为空，且不得超长`() {
        assertFailsWith<InvariantViolationException> { onboard(name = "   ") }
        assertFailsWith<InvariantViolationException> { onboard(name = "名".repeat(51)) }
        assertEquals("张三", onboard(name = "  张三  ").name, "两侧空白应被去掉")
    }

    @Test
    fun `手机号必填且必须是 11 位大陆号码`() {
        assertFailsWith<InvariantViolationException> { onboard(phone = "") }
        assertFailsWith<InvariantViolationException> { onboard(phone = "1399999000") }
        assertFailsWith<InvariantViolationException> { onboard(phone = "23999990001") }
        // 归一化（去空格/连字符）由协议层做，领域收到的是已归一化的值
        assertEquals("13999990001", onboard(phone = "13999990001").phone)
    }

    @Test
    fun `单位 id 必须是本租户的 12 位单位编号`() {
        // 别的租户的单位 id
        assertFailsWith<InvariantViolationException> { onboard(unit = 900070200001L) }
        // 形状不对：把「部门 id」（17 位下级 id）当单位 id 用——下级不是单位
        assertFailsWith<InvariantViolationException> { onboard(unit = TestNodeIds.subNodeId(unitId, 1)) }
    }

    @Test
    fun `下属部门必须挂在员工所属单位下`() {
        val foreignDepartment = TestNodeIds.subNodeId(otherUnitId, 1)
        val exception = assertFailsWith<InvariantViolationException> {
            onboard(departments = setOf(foreignDepartment))
        }
        assertTrue(exception.message!!.contains("必须挂在员工所属单位"), exception.message!!)
    }

    @Test
    fun `改档：同值不产生事件，有变化时产生 E2 且负载是档案全集`() {
        val employee = onboard(name = "张三")
        employee.pullPendingEvents()

        val changed = employee.modifyProfile(
            profile(name = "李四", phone = "13999990001"),
            changedAt = now.plusSeconds(60),
        )
        assertTrue(changed)
        val event = employee.pullPendingEvents().single()
        assertTrue(event is EmployeeProfileChangedEvt)
        assertEquals("李四", employee.name)
        assertEquals("李四", event.name)
        assertEquals("13999990001", event.phone)

        // 同值改档不静默成功（返回 false 且不发事件）：那是调用方错误或并发重放
        assertFalse(employee.modifyProfile(profile(name = "李四"), changedAt = now))
        assertTrue(employee.pullPendingEvents().isEmpty())
    }

    @Test
    fun `调岗清空原单位下的部门挂载，但保留任教段`() {
        val departmentId = TestNodeIds.subNodeId(unitId, 1)
        val employee = onboard(departments = setOf(departmentId))
        val clazzId = TestNodeIds.subNodeId(unitId, 2)
        employee.assignTeaching(clazzId, TeachingType.HEAD_TEACHER, today, changedAt = now)
        employee.pullPendingEvents()

        employee.transferTo(otherUnitId, changedAt = now.plusSeconds(60))

        val event = employee.pullPendingEvents().single()
        assertTrue(event is EmployeeOrgAssignedEvt)
        assertEquals(otherUnitId, employee.unitId)
        assertTrue(employee.departmentIds.isEmpty())
        assertEquals(setOf(departmentId), event.droppedDepartmentIds, "被丢弃的挂载必须出现在事件里（不能无声丢失）")
        // v3：班级任教不再是"挂载"，调岗不该把老师的课带没了
        assertEquals(1, employee.teachings.size, "调岗不得清空任教段")
        assertEquals(setOf(clazzId), employee.teachings.map { it.clazzId }.toSet())

        // 调到同一个单位没有意义
        assertFailsWith<InvariantViolationException> { employee.transferTo(otherUnitId, changedAt = now) }
    }

    @Test
    fun `部门挂载整体替换：无变化时报错，有变化时产生 E3`() {
        val departmentId = TestNodeIds.subNodeId(unitId, 1)
        val employee = onboard(departments = setOf(departmentId))
        employee.pullPendingEvents()

        assertFailsWith<InvariantViolationException> {
            employee.assignDepartments(setOf(departmentId), changedAt = now)
        }

        val another = TestNodeIds.subNodeId(unitId, 2)
        employee.assignDepartments(setOf(another), changedAt = now.plusSeconds(30))
        val event = employee.pullPendingEvents().single()
        assertTrue(event is EmployeeOrgAssignedEvt)
        assertEquals(setOf(another), employee.departmentIds)
    }

    @Test
    fun `授撤角色幂等：重复授予不产生事件`() {
        val employee = onboard()
        employee.pullPendingEvents()

        employee.grantRoles(setOf("teacher"), changedAt = now)
        assertEquals(1, employee.pullPendingEvents().size)
        assertEquals(setOf("teacher"), employee.roleCodes)

        // 幂等：再授一次已持有的角色是正常重试（前端重复提交/发件箱重放），不报错也不产生事件
        employee.grantRoles(setOf("teacher"), changedAt = now)
        assertTrue(employee.pullPendingEvents().isEmpty(), "重复授予不该产生事件")

        employee.revokeRoles(setOf("teacher"), changedAt = now)
        assertEquals(1, employee.pullPendingEvents().size)
        assertTrue(employee.roleCodes.isEmpty(), "撤销到空集是允许的（能登录进来但什么也做不了）")
    }

    @Test
    fun `注销是终止态：不可重复注销，且注销后不得改档调岗授权任教`() {
        val employee = onboard()
        employee.pullPendingEvents()

        employee.resign("个人原因", resignedAt = now.plusSeconds(3600))
        val event = employee.pullPendingEvents().single()
        assertTrue(event is EmployeeResignedEvt)
        assertTrue(employee.resigned)
        assertEquals(EmployeeStatus.RESIGNED, employee.status)

        assertFailsWith<InvariantViolationException> { employee.resign(null, resignedAt = now.plusSeconds(7200)) }
        assertFailsWith<InvariantViolationException> { employee.modifyProfile(profile(name = "李四"), changedAt = now) }
        assertFailsWith<InvariantViolationException> { employee.transferTo(otherUnitId, changedAt = now) }
        assertFailsWith<InvariantViolationException> { employee.grantRoles(setOf("teacher"), changedAt = now) }
        assertFailsWith<InvariantViolationException> {
            employee.assignDepartments(setOf(TestNodeIds.subNodeId(unitId, 2)), changedAt = now)
        }
        assertFailsWith<InvariantViolationException> {
            employee.assignTeaching(TestNodeIds.subNodeId(unitId, 2), TeachingType.TEACHER, today, changedAt = now)
        }
    }

    @Test
    fun `注销时间不得早于入职时间`() {
        val employee = onboard()
        assertFailsWith<InvariantViolationException> { employee.resign(null, resignedAt = now.minusSeconds(1)) }
    }

    @Test
    fun `注销会截断全部开放任教段`() {
        val clazzId = TestNodeIds.subNodeId(unitId, 2)
        val employee = onboard()
        employee.assignTeaching(clazzId, TeachingType.HEAD_TEACHER, today, changedAt = now)
        employee.assignTeaching(clazzId, TeachingType.TEACHER, today, changedAt = now)
        employee.pullPendingEvents()

        val resignAt = Instant.parse("2026-09-10T00:00:00Z")
        employee.resign(null, resignedAt = resignAt)

        val events = employee.pullPendingEvents()
        assertEquals(3, events.size, "注销事件 + 两条任教解除事件")
        assertTrue(employee.teachings.none { it.isOpen }, "注销后不得留下开放任教段")
        assertEquals(LocalDate.of(2026, 9, 9), employee.teachings.first().endDate, "截断到注销日前一天")
    }

    @Test
    fun `rehydrate 不做格式校验：历史脏数据也要读得出来`() {
        // "脏"的形态随类型归一而变：id 现在是 bigint，因此用**不在编号区间内**的值
        // （旧口径下是 "legacy-employee" 这类非数字字符串——那种形状已由类型系统排除）
        val employee = Employee.rehydrate(
            employeeId = 1L,
            tenantId = tenantId,
            profile = profile(name = "旧数据"),
            unitId = 2L,
            departmentIds = emptySet(),
            teachings = emptyList(),
            roleCodes = emptySet(),
            status = EmployeeStatus.ACTIVE,
            resignedAt = null,
            recordedAt = now,
            version = 7L,
        )
        assertEquals(7, employee.version)
        assertTrue(employee.pullPendingEvents().isEmpty(), "重建不产生事件")
    }
}
