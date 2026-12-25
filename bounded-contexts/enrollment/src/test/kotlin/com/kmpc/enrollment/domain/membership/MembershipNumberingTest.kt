package com.kmpc.enrollment.domain.membership

import com.kmpc.platform.domain.InvariantViolationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 归属编号（12 位 = 租户 id(7) + 归属序号(5)）的拼装与反解。
 *
 * 与学生编号**同形状但不同计数器**：`enrollment:student:<tenantId>` 与
 * `enrollment:membership:<tenantId>` 两个 `p_seq_counter` 行各自发放（见
 * `MySqlMembershipNumberSequence` 的 KDoc）。因此本类只钉形状与边界，
 * "两支计数器互不影响"由真库用例覆盖。
 */
class MembershipNumberingTest {

    private val tenantId = 9_000_801L

    @Test
    fun `归属 id 是租户号拼五位序号 共十二位`() {
        val membershipId = MembershipNumbering.membershipId(tenantId, 1)

        assertEquals(900_080_100_001L, membershipId)
        assertEquals(12, membershipId.toString().length)
        assertEquals(tenantId, MembershipNumbering.tenantIdOf(membershipId))
        assertEquals(1, MembershipNumbering.membershipSequenceOf(membershipId))
    }

    @Test
    fun `序号满五位时仍然可反解`() {
        val last = MembershipNumbering.membershipId(tenantId, MembershipNumbering.MAX_SEQUENCE)

        assertEquals(MembershipNumbering.MAX_SEQUENCE, MembershipNumbering.membershipSequenceOf(last))
        assertEquals(tenantId, MembershipNumbering.tenantIdOf(last))
    }

    @Test
    fun `形状检查覆盖上下界`() {
        assertTrue(MembershipNumbering.isMembershipId(MembershipNumbering.MIN_ID))
        assertTrue(MembershipNumbering.isMembershipId(MembershipNumbering.MAX_ID))
        assertFalse(MembershipNumbering.isMembershipId(MembershipNumbering.MIN_ID - 1))
        assertFalse(MembershipNumbering.isMembershipId(MembershipNumbering.MAX_ID + 1))
        assertFalse(MembershipNumbering.isMembershipId(0L))
    }

    @Test
    fun `归属判断按反解出的租户号比较`() {
        val membershipId = MembershipNumbering.membershipId(tenantId, 7)

        assertTrue(MembershipNumbering.isMembershipIdOf(tenantId, membershipId))
        assertFalse(MembershipNumbering.isMembershipIdOf(tenantId + 1, membershipId))
        // 形状非法的一律不是任何租户的归属（不要让 0/负数走到反解里）
        assertFalse(MembershipNumbering.isMembershipIdOf(tenantId, 12L))
    }

    @Test
    fun `越界的租户号与序号在拼装时就失败`() {
        assertFailsWith<InvariantViolationException> {
            MembershipNumbering.membershipId(MembershipNumbering.MIN_TENANT_ID - 1, 1)
        }
        assertFailsWith<InvariantViolationException> {
            MembershipNumbering.membershipId(MembershipNumbering.MAX_TENANT_ID + 1, 1)
        }
        assertFailsWith<InvariantViolationException> { MembershipNumbering.membershipId(tenantId, 0) }
        assertFailsWith<InvariantViolationException> {
            MembershipNumbering.membershipId(tenantId, MembershipNumbering.MAX_SEQUENCE + 1)
        }
    }

    @Test
    fun `反解非法 id 时响亮失败`() {
        assertFailsWith<InvariantViolationException> { MembershipNumbering.tenantIdOf(12L) }
        assertFailsWith<InvariantViolationException> { MembershipNumbering.membershipSequenceOf(0L) }
    }
}
