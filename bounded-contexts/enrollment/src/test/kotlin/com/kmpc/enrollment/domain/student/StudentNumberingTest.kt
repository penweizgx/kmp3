package com.kmpc.enrollment.domain.student

import com.kmpc.platform.domain.InvariantViolationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 学生编号（12 位 = 租户 id(7) + 学生序号(5)）的拼装与反解。
 *
 * 它是**越权检查的底座**（`isStudentIdOf` 决定"这个 id 属不属于当前租户"），
 * 因此边界必须逐条钉住：越界在这里 `requireInvariant` 响亮失败，
 * 比"拼出一个形状合法但归属错的 id"要好得多。
 */
class StudentNumberingTest {

    private val tenantId = 9_000_801L

    @Test
    fun `学生 id 是租户号拼五位序号 共十二位`() {
        val studentId = StudentNumbering.studentId(tenantId, 1)

        assertEquals(900_080_100_001L, studentId)
        assertEquals(12, studentId.toString().length)
        assertEquals(tenantId, StudentNumbering.tenantIdOf(studentId))
        assertEquals(1, StudentNumbering.studentSequenceOf(studentId))
    }

    @Test
    fun `序号满五位时仍然可反解`() {
        val last = StudentNumbering.studentId(tenantId, StudentNumbering.MAX_SEQUENCE)

        assertEquals(StudentNumbering.MAX_SEQUENCE, StudentNumbering.studentSequenceOf(last))
        assertEquals(tenantId, StudentNumbering.tenantIdOf(last))
    }

    @Test
    fun `形状检查覆盖上下界`() {
        assertTrue(StudentNumbering.isStudentId(StudentNumbering.MIN_ID))
        assertTrue(StudentNumbering.isStudentId(StudentNumbering.MAX_ID))
        assertFalse(StudentNumbering.isStudentId(StudentNumbering.MIN_ID - 1))
        assertFalse(StudentNumbering.isStudentId(StudentNumbering.MAX_ID + 1))
        assertFalse(StudentNumbering.isStudentId(0L))
    }

    @Test
    fun `归属判断按反解出的租户号比较`() {
        val studentId = StudentNumbering.studentId(tenantId, 7)

        assertTrue(StudentNumbering.isStudentIdOf(tenantId, studentId))
        assertFalse(StudentNumbering.isStudentIdOf(tenantId + 1, studentId))
        // 形状非法的一律不是任何租户的学生（不要让 0/负数走到反解里）
        assertFalse(StudentNumbering.isStudentIdOf(tenantId, 12L))
    }

    @Test
    fun `越界的租户号与序号在拼装时就失败`() {
        assertFailsWith<InvariantViolationException> {
            StudentNumbering.studentId(StudentNumbering.MIN_TENANT_ID - 1, 1)
        }
        assertFailsWith<InvariantViolationException> {
            StudentNumbering.studentId(StudentNumbering.MAX_TENANT_ID + 1, 1)
        }
        assertFailsWith<InvariantViolationException> { StudentNumbering.studentId(tenantId, 0) }
        assertFailsWith<InvariantViolationException> {
            StudentNumbering.studentId(tenantId, StudentNumbering.MAX_SEQUENCE + 1)
        }
    }

    @Test
    fun `反解非法 id 时响亮失败`() {
        assertFailsWith<InvariantViolationException> { StudentNumbering.tenantIdOf(12L) }
        assertFailsWith<InvariantViolationException> { StudentNumbering.studentSequenceOf(0L) }
    }
}
