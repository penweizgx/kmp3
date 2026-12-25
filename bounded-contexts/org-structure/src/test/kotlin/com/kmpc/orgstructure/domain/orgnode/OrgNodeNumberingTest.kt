package com.kmpc.orgstructure.domain.orgnode

import com.kmpc.platform.domain.InvariantViolationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 组织编号规则的单测（纯函数）。
 *
 * 这些断言是"编号规则"这件事的**唯一事实来源**：租户 7 位、单位序号 5 位、
 * 下级序号 5 位、总部固定 `00001`、校区从 `00002` 起、下级 id 前缀等于父单位 id。
 * 规则改动时先改这里，再让编译错误把受影响的调用点指出来。
 *
 * ## 2026-09-20：id 从定长字符串改成 `bigint`
 *
 * 原来这里断言的是**字符串形状**（`headquartersId(...).length == 12`、
 * `subUnitId(...).length == 17`）。id 变 `Long` 之后"位数"不再是可断言的性质，
 * 于是这些断言改成断言**等价的新性质**：形状判定（[OrgNodeNumbering.isUnitId] /
 * [OrgNodeNumbering.isSubUnitId]）与**反解**（[OrgNodeNumbering.unitIdOf] /
 * [OrgNodeNumbering.tenantIdOf] / [OrgNodeNumbering.unitSequenceOf]）。
 * 数值仍然是"租户号 + 5 位序号"的十进制拼接，因此"一眼看出归属"这条性质没变。
 */
class OrgNodeNumberingTest {

    private val tenantId = 1000001L

    @Test
    fun `总部 id 是租户 id 加 00001`() {
        assertEquals(100000100001L, OrgNodeNumbering.headquartersId(tenantId))
        // 等价于原来的"12 位"：它是**单位 id 形状**（唯一能当父节点的形状），且能反解回本租户
        assertTrue(
            OrgNodeNumbering.isUnitId(OrgNodeNumbering.headquartersId(tenantId)),
            "总部 id 必须是单位 id 形状（原来断言的是「12 位」）",
        )
        assertEquals(tenantId, OrgNodeNumbering.tenantIdOf(OrgNodeNumbering.headquartersId(tenantId)))
        assertEquals(1, OrgNodeNumbering.unitSequenceOf(OrgNodeNumbering.headquartersId(tenantId)))
    }

    @Test
    fun `单位 id 是租户 id 加 5 位序号`() {
        assertEquals(100000100002L, OrgNodeNumbering.unitId(tenantId, 2))
        assertEquals(100000100042L, OrgNodeNumbering.unitId(tenantId, 42))
        assertEquals(100000199999L, OrgNodeNumbering.unitId(tenantId, 99_999))
        assertEquals(42, OrgNodeNumbering.unitSequenceOf(100000100042L))
    }

    @Test
    fun `下级 id 是单位 id 加 5 位序号`() {
        val campus = OrgNodeNumbering.unitId(tenantId, 2)
        val department = OrgNodeNumbering.subUnitId(campus, 1)

        assertEquals(10000010000200001L, department)
        // 等价于原来的"17 位"：它是**下级 id 形状**，且能反解回它的上级单位
        assertTrue(
            OrgNodeNumbering.isSubUnitId(department),
            "部门/班级 id 必须是下级 id 形状（原来断言的是「17 位」）",
        )
        assertEquals(campus, OrgNodeNumbering.unitIdOf(department), "下级 id 必须能反解出所属单位")
    }

    @Test
    fun `不同单位下的同序号得到不同 id`() {
        val campusA = OrgNodeNumbering.unitId(tenantId, 2)
        val campusB = OrgNodeNumbering.unitId(tenantId, 3)

        assertTrue(OrgNodeNumbering.subUnitId(campusA, 1) != OrgNodeNumbering.subUnitId(campusB, 1))
    }

    @Test
    fun `形状判定`() {
        assertTrue(OrgNodeNumbering.isUnitId(100000100002L))
        assertTrue(OrgNodeNumbering.isSubUnitId(10000010000200001L))
        assertFalse(OrgNodeNumbering.isUnitId(10000010000200001L), "17 位不是单位 id")
        assertFalse(OrgNodeNumbering.isSubUnitId(100000100002L), "12 位不是下级 id")
        assertFalse(OrgNodeNumbering.isUnitId(10000010000L), "11 位不是单位 id")
        // 原断言是「非数字（"10000010000a"）不是单位 id」：id 变 `bigint` 之后
        // "非数字"由**类型系统**在编译期排除，运行时不再有这条判定；
        // 等价的性质改成"形状区间之外的值一律不算单位 id"，这里用负数代表区间之外。
        assertFalse(OrgNodeNumbering.isUnitId(-100000100002L), "形状区间之外的值不是单位 id")
    }

    @Test
    fun `单位归属判定按租户前缀`() {
        assertTrue(OrgNodeNumbering.isUnitIdOf(tenantId, 100000100002L))
        assertFalse(OrgNodeNumbering.isUnitIdOf(tenantId, 100000200002L), "别家租户的单位不算本租户的")
    }

    @Test
    fun `非法入参必须拒绝`() {
        // 租户 id 不在 7 位编号区间（1000001~9999999）
        assertFailsWith<InvariantViolationException> { OrgNodeNumbering.unitId(100_001L, 2) }
        assertFailsWith<InvariantViolationException> { OrgNodeNumbering.unitId(10000011L, 2) }
        // 原断言是「"100000a" 不是合法租户 id」：非数字已由类型系统排除，
        // 等价的性质改成"0 不是合法租户编号"（编号从 1000001 起，0 落在区间之外）。
        assertFailsWith<InvariantViolationException> { OrgNodeNumbering.unitId(0L, 2) }

        // 序号越界（1~99999）
        assertFailsWith<InvariantViolationException> { OrgNodeNumbering.unitId(tenantId, 0) }
        assertFailsWith<InvariantViolationException> { OrgNodeNumbering.unitId(tenantId, 100_000) }

        // 下级 id 的父必须是单位 id（不是租户 id、也不是下级 id）
        assertFailsWith<InvariantViolationException> { OrgNodeNumbering.subUnitId(1000001L, 1) }
        assertFailsWith<InvariantViolationException> { OrgNodeNumbering.subUnitId(10000010000200001L, 1) }
        assertFailsWith<InvariantViolationException> { OrgNodeNumbering.subUnitId(100000100002L, 0) }
    }

    @Test
    fun `解序号时对非法输入快速失败`() {
        assertFailsWith<InvariantViolationException> { OrgNodeNumbering.unitSequenceOf(10000010000200001L) }
        // 原断言是 `unitSequenceOf("abc")`：非数字已由类型系统排除，改成"形状区间之外的数值"
        assertFailsWith<InvariantViolationException> { OrgNodeNumbering.unitSequenceOf(123L) }
    }

    @Test
    fun `校区序号不从总部占用的 1 开始`() {
        assertEquals(1, OrgNodeNumbering.HEADQUARTERS_UNIT_SEQUENCE)
        assertEquals(2, OrgNodeNumbering.FIRST_CAMPUS_UNIT_SEQUENCE)
    }
}
