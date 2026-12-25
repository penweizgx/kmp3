package com.kmpc.staffing.domain.employee

import com.kmpc.platform.domain.InvariantViolationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `EmployeeNumbering` 的单测：**钉住编号口径**。
 *
 * 这些常量是**刻意的复述**（staffing 不复用 org 的编号工具，理由见该类的 KDoc）。
 * 复述的风险是"两处漂移"，因此每条口径都有一条测试：口径若变（例如租户编号改 8 位），
 * 这里会立刻报红，而不是等到库里出现长度不对的员工 id。
 */
class EmployeeNumberingTest {

    @Test
    fun `员工 id 是租户 id 加 5 位序号`() {
        assertEquals(100000100001L, EmployeeNumbering.employeeId(1000001L, 1))
        assertEquals(100000100042L, EmployeeNumbering.employeeId(1000001L, 42))
        assertEquals(900070199999L, EmployeeNumbering.employeeId(9000701L, 99_999))
    }

    /**
     * 位数口径（2026-09-20 起 id 是 `bigint`，因此断言从"字符串长度常量"改成**等价的数值性质**）：
     * 租户编号的上下界都是 7 位十进制 ⇒ 区间内任何租户编号都是 7 位；
     * 序号段是 5 位；两者拼出的 id 是 12 位。三条性质合起来就是原来的 `ID_LENGTH = 12`。
     */
    @Test
    fun `id 长度固定 12 位`() {
        assertEquals(7, EmployeeNumbering.MIN_TENANT_ID.toString().length, "租户编号是 7 位（与 platform-tenant 口径一致）")
        assertEquals(7, EmployeeNumbering.MAX_TENANT_ID.toString().length, "租户编号的上界也必须是 7 位")
        assertEquals(5, EmployeeNumbering.SEQUENCE_LENGTH)
        assertEquals(100_000L, EmployeeNumbering.SEQUENCE_BASE, "5 位序号段 ⇒ 基数 100000")
        assertEquals(12, EmployeeNumbering.employeeId(EmployeeNumbering.MIN_TENANT_ID, 1).toString().length)
        assertEquals(
            12,
            EmployeeNumbering.employeeId(EmployeeNumbering.MAX_TENANT_ID, EmployeeNumbering.MAX_SEQUENCE)
                .toString().length,
        )
    }

    @Test
    fun `租户 id 必须是 7 位数字编号`() {
        // 6 位（低于编号起点）
        assertFailsWith<InvariantViolationException> { EmployeeNumbering.employeeId(100001L, 1) }
        // 8 位（超出编号上界）
        assertFailsWith<InvariantViolationException> { EmployeeNumbering.employeeId(10000012L, 1) }
        // 非编号值：旧口径下的 `"tenantA"`（"不是数字"这件事现在由类型系统排除，这里钉住"不是编号"）
        assertFailsWith<InvariantViolationException> { EmployeeNumbering.employeeId(0L, 1) }
    }

    @Test
    fun `序号必须在 1 到 99999 之间`() {
        assertFailsWith<InvariantViolationException> { EmployeeNumbering.employeeId(1000001L, 0) }
        assertFailsWith<InvariantViolationException> { EmployeeNumbering.employeeId(1000001L, 100_000) }
    }

    @Test
    fun `识别与解析`() {
        assertTrue(EmployeeNumbering.isEmployeeId(100000100001L))
        assertFalse(EmployeeNumbering.isEmployeeId(10000010001L), "11 位不是员工 id")
        assertFalse(EmployeeNumbering.isEmployeeId(1000001000012L), "13 位不是员工 id")
        assertTrue(EmployeeNumbering.isEmployeeIdOf(1000001L, 100000100001L))
        assertFalse(EmployeeNumbering.isEmployeeIdOf(1000002L, 100000100001L), "别的租户的员工不算本租户的")

        assertEquals(42, EmployeeNumbering.employeeSequenceOf(100000100042L))
        assertFailsWith<InvariantViolationException> { EmployeeNumbering.employeeSequenceOf(1000001L) }

        // 反解归属：员工 id ⇒ 租户 id（跨租户越权检查靠它，不查库）
        assertEquals(1000001L, EmployeeNumbering.tenantIdOf(100000100042L))
        assertFailsWith<InvariantViolationException> { EmployeeNumbering.tenantIdOf(1000001L) }
    }

    /**
     * `employeeSequenceOf` 的**用途边界**之一：把"库里最大的员工 id"转成"已发放到几号"。
     *
     * `JpaEmployeeRepository.maxIssuedEmployeeSequence()` 就靠这条性质（`select max(id) from t_employee`
     * ⇒ 序号），它供序号发放自愈与建档的"只插不改"断言使用。因此这里钉住**往返一致**：
     * 序号再拼回 id 必须得到原值（同一个租户分表内 id 前缀相同 ⇒ `max(id)` 等价于 `max(序号)`）。
     *
     * 边界：形状不合法的值必须抛异常而不是给出一个"看起来能用"的序号——
     * 库被绕过应用写入（例如手工塞一个雪花 id）时要响亮失败，继续发号只会雪上加霜。
     */
    @Test
    fun `从 id 反解出的序号能拼回同一个 id`() {
        for (sequence in listOf(1, 2, 42, EmployeeNumbering.MAX_SEQUENCE)) {
            val id = EmployeeNumbering.employeeId(9000701L, sequence)
            assertEquals(sequence, EmployeeNumbering.employeeSequenceOf(id))
            assertEquals(id, EmployeeNumbering.employeeId(9000701L, EmployeeNumbering.employeeSequenceOf(id)))
        }

        // 非法入参：11 位（少一位）、13 位（多一位）、以及"序号为 0"的形状（id 恰为租户前缀 + 00000）
        assertFailsWith<InvariantViolationException> { EmployeeNumbering.employeeSequenceOf(10000010004L) }
        assertFailsWith<InvariantViolationException> { EmployeeNumbering.employeeSequenceOf(1000001000420L) }
        assertFailsWith<InvariantViolationException> { EmployeeNumbering.employeeSequenceOf(100000100000L) }
    }

    @Test
    fun `下级节点（部门 班级）的形状判定与单位 id 同构`() {
        val campus = EmployeeNumbering.employeeId(9000701L, 2)
        val otherCampus = EmployeeNumbering.employeeId(9000701L, 3)

        assertTrue(EmployeeNumbering.isSubNodeIdOf(campus, TestNodeIds.subNodeId(campus, 1)))
        assertFalse(
            EmployeeNumbering.isSubNodeIdOf(campus, TestNodeIds.subNodeId(otherCampus, 1)),
            "别的单位下的下级不算本单位的下级",
        )
        // 序号段为 00000：不是合法的下级序号（下级序号从 1 起）
        assertFalse(EmployeeNumbering.isSubNodeIdOf(campus, 90007010000200000L))
    }

    /**
     * 下级 id 的**归属反解**：17 位的部门/班级 id 要除**两次**序号基数才是租户 id。
     *
     * 这条口径被 `Employee.validateSubNodes` 的跨租户守卫直接依赖：只除一次得到的是单位 id，
     * 拿它跟租户 id 比会永远不相等（曾因此让"带部门建档"必然失败）。
     */
    @Test
    fun `下级节点 id 反解出租户 id`() {
        val campusA = EmployeeNumbering.employeeId(9000701L, 2)
        val campusB = EmployeeNumbering.employeeId(9000702L, 2)

        assertEquals(9000701L, EmployeeNumbering.subNodeTenantIdOf(TestNodeIds.subNodeId(campusA, 1)))
        assertEquals(9000701L, EmployeeNumbering.subNodeTenantIdOf(TestNodeIds.subNodeId(campusA, 99_999)))
        assertEquals(9000702L, EmployeeNumbering.subNodeTenantIdOf(TestNodeIds.subNodeId(campusB, 1)))
        // 下级 id 不是员工 id：形状守卫会拒绝它，因此反解只能走 subNodeTenantIdOf
        assertFalse(EmployeeNumbering.isEmployeeId(TestNodeIds.subNodeId(campusA, 1)))
        assertFailsWith<InvariantViolationException> {
            EmployeeNumbering.tenantIdOf(TestNodeIds.subNodeId(campusA, 1))
        }
    }
}
