package com.kmpc.enrollment.domain.membership

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [MembershipEffectiveness] 的口径钉住。
 *
 * 这里断言的是**契约级**事实（闭区间两端都含、`endTermId` 为空 ⇒ 不自动结束、
 * 不返回哨兵日期），不是实现细节：名册（53）与将来的人数/历史（54）都引用同一口径，
 * 任何一条改动都应当让本测试先红。
 */
class MembershipEffectivenessTest {

    private val from = LocalDate.of(2026, 9, 1)
    private val to = LocalDate.of(2026, 12, 31)
    private val clazzTo = LocalDate.of(2027, 2, 5)

    // ── effectiveEndDate ───────────────────────────────────────────────────

    @Test
    fun `有效结束日 两者都为空时保持为空 不用哨兵填充`() {
        assertNull(MembershipEffectiveness.effectiveEndDate(validTo = null, clazzEffectiveTo = null))
    }

    @Test
    fun `有效结束日 只有关系结束日时取关系结束日`() {
        assertEquals(to, MembershipEffectiveness.effectiveEndDate(validTo = to, clazzEffectiveTo = null))
    }

    @Test
    fun `有效结束日 只有班级生效结束日时取班级结束日 这是到期收口的候选日`() {
        assertEquals(clazzTo, MembershipEffectiveness.effectiveEndDate(validTo = null, clazzEffectiveTo = clazzTo))
    }

    @Test
    fun `有效结束日 两者都有时取较早的那个`() {
        assertEquals(to, MembershipEffectiveness.effectiveEndDate(validTo = to, clazzEffectiveTo = clazzTo))
        val earlierClazz = LocalDate.of(2026, 10, 31)
        assertEquals(
            earlierClazz,
            MembershipEffectiveness.effectiveEndDate(validTo = to, clazzEffectiveTo = earlierClazz),
        )
    }

    // ── isActive：闭区间两端都含 ──────────────────────────────────────────

    @Test
    fun `在读判定 生效日当天算在读 前一天不算`() {
        assertTrue(isActive(from, to, clazzTo, from))
        assertFalse(isActive(from, to, clazzTo, from.minusDays(1)))
    }

    @Test
    fun `在读判定 结束日当天算在读 后一天不算`() {
        // 关系结束日 = 2026-10-31、班级更晚 ⇒ 取 min = 2026-10-31
        val end = LocalDate.of(2026, 10, 31)
        assertTrue(isActive(from, end, clazzTo, end))
        assertFalse(isActive(from, end, clazzTo, end.plusDays(1)))
    }

    @Test
    fun `在读判定 班级生效结束日当天算在读 后一天不算`() {
        // 关系还开着（validTo == null）⇒ 上界完全由班级结束日决定
        assertTrue(isActive(from, null, clazzTo, clazzTo))
        assertFalse(isActive(from, null, clazzTo, clazzTo.plusDays(1)))
    }

    @Test
    fun `在读判定 两端都无上界时任何未来的日子都算在读 班级未定结束学期就不判死`() {
        val far = LocalDate.of(2030, 1, 1)
        assertTrue(isActive(from, null, null, far))
    }

    @Test
    fun `在读判定 班级已到期但关系仍未闭合时在该时点算 ENDED 行仍会出现在名册里`() {
        val afterEnd = clazzTo.plusDays(1)
        assertEquals(
            MembershipEffectiveStatus.ENDED,
            MembershipEffectiveness.effectiveStatus(from, null, clazzTo, afterEnd),
        )
        // 同一行在班级到期日之前是 ACTIVE
        assertEquals(
            MembershipEffectiveStatus.ACTIVE,
            MembershipEffectiveness.effectiveStatus(from, null, clazzTo, clazzTo),
        )
    }

    @Test
    fun `在读判定 未生效的关系在生效日前算 ENDED`() {
        assertEquals(
            MembershipEffectiveStatus.ENDED,
            MembershipEffectiveness.effectiveStatus(from, null, null, from.minusDays(1)),
        )
    }

    @Test
    fun `在读判定 关系被移出后不再受班级结束日影响 取较早者`() {
        val removed = LocalDate.of(2026, 10, 15)
        assertTrue(isActive(from, removed, clazzTo, removed))
        assertFalse(isActive(from, removed, clazzTo, removed.plusDays(1)))
    }

    private fun isActive(validFrom: LocalDate, validTo: LocalDate?, clazzTo: LocalDate?, asOfDate: LocalDate): Boolean =
        MembershipEffectiveness.isActive(
            validFrom = validFrom,
            validTo = validTo,
            clazzEffectiveTo = clazzTo,
            asOfDate = asOfDate,
        )
}
