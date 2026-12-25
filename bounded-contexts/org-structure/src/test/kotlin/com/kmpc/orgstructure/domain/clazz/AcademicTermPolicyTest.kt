package com.kmpc.orgstructure.domain.clazz

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 学期侧纯策略测试（本次 V4.4 的核心算法）。
 *
 * 三块策略都被**写侧与读侧共用**，所以这里的断言就是"读侧提示的值 = 写侧落库的值"的保证：
 * - [AcademicTermScopePolicy]：可用集合口径（C10c）与「校区覆盖租户」例外；
 * - [AcademicTermOrdinalPolicy]：序号排定与破平（`README §6.1`）；
 * - [AcademicTermYearSuggestion]：`year` 推定四步（C11）；
 * - [AcademicTermWarningPolicy]：学年一致性软提示（C12，≥ 2 个月）。
 */
class AcademicTermPolicyTest {

    private fun promotion(
        termId: Long,
        year: Int?,
        from: LocalDate,
        to: LocalDate,
        campusId: Long? = null,
        ordinalInYear: Int? = 1,
        name: String = "学期 $termId",
    ) = AcademicTermSummary(
        termId = termId,
        name = name,
        campusId = campusId,
        termType = AcademicTermType.PROMOTION,
        year = year,
        ordinalInYear = ordinalInYear,
        fromDate = from,
        toDate = to,
    )

    private fun free(termId: Long, from: LocalDate, to: LocalDate, campusId: Long? = null) =
        AcademicTermSummary(
            termId = termId,
            name = "集训 $termId",
            campusId = campusId,
            termType = AcademicTermType.FREE,
            year = null,
            ordinalInYear = null,
            fromDate = from,
            toDate = to,
        )

    /** 2026 学年：秋季 2026-09-01 ~ 2027-02-24；2027 学年：秋季 2027-09-01 ~ 2028-02-24。 */
    private val autumn2026 = promotion(1L, 2026, LocalDate.of(2026, 9, 1), LocalDate.of(2027, 2, 24))
    private val autumn2027 = promotion(2L, 2027, LocalDate.of(2027, 9, 1), LocalDate.of(2028, 2, 24))

    // ── C10c 可用集合 ────────────────────────────────────────────────────────

    @Test
    fun `校区级学期看本校区级加租户级`() {
        val tenantTerm = promotion(10L, 2026, LocalDate.of(2026, 9, 1), LocalDate.of(2027, 2, 24))
        val otherCampus = promotion(
            11L,
            2026,
            LocalDate.of(2026, 9, 1),
            LocalDate.of(2027, 2, 24),
            campusId = 9L,
        )
        val ownCampus = promotion(
            12L,
            2027,
            LocalDate.of(2027, 9, 1),
            LocalDate.of(2028, 2, 24),
            campusId = 7L,
        )
        val available = AcademicTermScopePolicy.availableSet(listOf(tenantTerm, otherCampus, ownCampus), 7L)
        assertEquals(listOf(10L, 12L), available.map { it.termId })
    }

    @Test
    fun `租户级学期只看租户级`() {
        val tenantTerm = promotion(10L, 2026, LocalDate.of(2026, 9, 1), LocalDate.of(2027, 2, 24))
        val campusTerm = promotion(
            11L,
            2026,
            LocalDate.of(2026, 9, 1),
            LocalDate.of(2027, 2, 24),
            campusId = 7L,
        )
        assertEquals(
            listOf(10L),
            AcademicTermScopePolicy.availableSet(listOf(tenantTerm, campusTerm), null).map { it.termId },
        )
    }

    // ── 序号排定（§6.1） ────────────────────────────────────────────────────

    @Test
    fun `序号按 fromDate 从 1 起连续排定`() {
        val spring = promotion(3L, 2026, LocalDate.of(2027, 3, 1), LocalDate.of(2027, 7, 15))
        val assigned = AcademicTermOrdinalPolicy.assign(listOf(spring, autumn2026))
        assertEquals(1, assigned[1L])
        assertEquals(2, assigned[3L])
    }

    @Test
    fun `同 fromDate 时按 toDate 再按 termId 破平`() {
        val base = LocalDate.of(2026, 9, 1)
        val short = promotion(30L, 2026, base, LocalDate.of(2027, 1, 31))
        val long = promotion(20L, 2026, base, LocalDate.of(2027, 2, 24))
        val sameAsLong = promotion(10L, 2026, base, LocalDate.of(2027, 2, 24))
        // toDate 短的在前；toDate 相同时 termId 小的在前 ⇒ 定序确定且唯一。
        val assigned = AcademicTermOrdinalPolicy.assign(listOf(sameAsLong, long, short))
        assertEquals(1, assigned[30L])
        assertEquals(2, assigned[10L])
        assertEquals(3, assigned[20L])
    }

    @Test
    fun `中间插入使后续学期整体后移`() {
        val spring = promotion(3L, 2026, LocalDate.of(2027, 3, 1), LocalDate.of(2027, 7, 15))
        val group = listOf(autumn2026, spring)
        assertEquals(1, AcademicTermOrdinalPolicy.ordinalOf(group, 1L))
        val inserted = promotion(4L, 2026, LocalDate.of(2027, 1, 5), LocalDate.of(2027, 1, 20))
        // 插到第 2 位 ⇒ 原 2 变 3（组内始终 1..N，没有"只能追加到末尾"的限制）。
        val reassigned = AcademicTermOrdinalPolicy.assign(group + inserted)
        assertEquals(1, reassigned[1L])
        assertEquals(2, reassigned[4L])
        assertEquals(3, reassigned[3L])
        assertNull(AcademicTermOrdinalPolicy.ordinalOf(group, 999L))
    }

    // ── C11 推定值四步 ──────────────────────────────────────────────────────

    @Test
    fun `推定一步 落在已有学年区间内取该学年`() {
        // 2027-01-20 落在 2026 学年区间 [2026-09-01, 2027-02-24] 内 ⇒ 跨日历年仍是同一学年。
        assertEquals(
            2026,
            AcademicTermYearSuggestion.suggest(LocalDate.of(2027, 1, 20), listOf(autumn2026, autumn2027)),
        )
    }

    @Test
    fun `推定二步 集合里没有任何学年时取日历年`() {
        assertEquals(
            2028,
            AcademicTermYearSuggestion.suggest(LocalDate.of(2028, 3, 1), listOf(free(9L, LocalDate.of(2028, 1, 1), LocalDate.of(2028, 2, 1)))),
        )
    }

    @Test
    fun `推定三步 月份大于等于起始月推为新学年`() {
        // M = 9（2027 学年起始月）⇒ 9 月开班推定为 2028。
        assertEquals(
            2028,
            AcademicTermYearSuggestion.suggest(LocalDate.of(2028, 9, 1), listOf(autumn2026, autumn2027)),
        )
    }

    @Test
    fun `推定四步 月份早于起始月归入本学年后半段`() {
        // 最常见也最危险的一次：录春季学期（2027-03-01），"一律 max+1" 会错推成 2028。
        assertEquals(
            2027,
            AcademicTermYearSuggestion.suggest(LocalDate.of(2027, 3, 1), listOf(autumn2026, autumn2027)),
        )
        assertEquals(
            2026,
            AcademicTermYearSuggestion.suggest(LocalDate.of(2027, 3, 1), listOf(autumn2026)),
        )
    }

    @Test
    fun `推定排除自身 误填的 year 不会自我印证`() {
        // 春季学期被误填成 2027：看"它该怎么填"时必须排除自己，仍推定为 2026。
        val mislabeled = promotion(5L, 2027, LocalDate.of(2027, 3, 1), LocalDate.of(2027, 7, 15))
        assertEquals(
            2026,
            AcademicTermYearSuggestion.suggest(
                fromDate = mislabeled.fromDate,
                availableTerms = listOf(autumn2026, mislabeled),
                excludeTermId = mislabeled.termId,
            ),
        )
        // 不排除自己时会被自身区间"兜住" ⇒ 说明排除是必要的，不是可选优化。
        assertEquals(
            2027,
            AcademicTermYearSuggestion.suggest(
                fromDate = mislabeled.fromDate,
                availableTerms = listOf(autumn2026, mislabeled),
            ),
        )
    }

    @Test
    fun `推定只看升级型 自由型不产生学年`() {
        val freeTerm = free(9L, LocalDate.of(2026, 9, 1), LocalDate.of(2027, 2, 24))
        assertEquals(
            2029,
            AcademicTermYearSuggestion.suggest(LocalDate.of(2029, 9, 1), listOf(freeTerm)),
        )
    }

    // ── C12 学年一致性软提示 ────────────────────────────────────────────────

    @Test
    fun `相邻学年起始月相差不足两个月不提示`() {
        val warnings = AcademicTermWarningPolicy.warnings(listOf(autumn2026, autumn2027))
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun `起始月相差两个月及以上两侧都提示`() {
        // 春季学期被误填成 year = 2027 ⇒ 学年 2027 起始月变 3 月，与两侧（9 月）不一致。
        val mislabeled = promotion(5L, 2027, LocalDate.of(2027, 3, 1), LocalDate.of(2027, 7, 15))
        val warnings = AcademicTermWarningPolicy.warnings(listOf(autumn2026, mislabeled))
        assertEquals(setOf(2026, 2027), warnings.keys)
        assertEquals(9, warnings.getValue(2026).startMonth)
        assertEquals(3, warnings.getValue(2027).startMonth)
        // 相邻关系是"按 year 升序相邻"，文案里给出对方学年与其起始月。
        assertEquals(2027, warnings.getValue(2026).neighborYear)
        assertEquals(3, warnings.getValue(2026).neighborStartMonth)
    }

    @Test
    fun `起始月取该学年最早的升级型学期`() {
        val spring = promotion(6L, 2026, LocalDate.of(2027, 3, 1), LocalDate.of(2027, 7, 15))
        val months = AcademicTermWarningPolicy.yearStartMonths(listOf(autumn2026, spring, autumn2027))
        assertEquals(mapOf(2026 to 9, 2027 to 9), months)
    }

    @Test
    fun `提示文案只在有推定值时带系统推定值`() {
        val mislabeled = promotion(5L, 2027, LocalDate.of(2027, 3, 1), LocalDate.of(2027, 7, 15))
        val warning = AcademicTermWarningPolicy.warnings(listOf(autumn2026, mislabeled)).getValue(2027)
        val text = AcademicTermWarningPolicy.warningText(warning, suggestedYear = 2026)
        assertTrue(text.contains("3 月"))
        assertTrue(text.contains("系统推定为 2026"))
        assertFalse(AcademicTermWarningPolicy.warningText(warning, suggestedYear = null).contains("系统推定"))
    }

    @Test
    fun `软提示不拒绝也不改数据 只由读侧判定`() {
        // 提示是启发式：同样的数据里没有任何一处被改写（策略是纯函数，输入集合本身不变）。
        val mislabeled = promotion(5L, 2027, LocalDate.of(2027, 3, 1), LocalDate.of(2027, 7, 15))
        val input = listOf(autumn2026, mislabeled)
        AcademicTermWarningPolicy.warnings(input)
        assertEquals(listOf(2026, 2027), input.map { it.year })
    }
}
