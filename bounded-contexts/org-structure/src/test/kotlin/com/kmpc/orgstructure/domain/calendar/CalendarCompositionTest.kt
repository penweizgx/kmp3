package com.kmpc.orgstructure.domain.calendar

import com.kmpc.contracts.vo.CalendarDay
import com.kmpc.contracts.vo.DayType
import java.time.LocalDate
import java.time.YearMonth
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 日历**三级合成**的纯函数单测（AD-7）。
 *
 * 合成规则是 attendance 点名骨架的直接前提，而它的正确性几乎完全取决于边界条件——
 * 因此这些用例逐条钉住六个最容易写错的场景：
 *
 * 1. **自然周末推断**：无任何行时周六周日 = 放假日；
 * 2. **全局模板调休**：自然周末被 `ADJUSTED_WORKDAY` 变成需考勤日（"周末被调休"）；
 * 3. **校区覆盖压掉全局行**：优先级是 `CAMPUS > GLOBAL`，两个方向都要验证
 *    （校区把全局的假日改成工作日、以及把全局的工作日改成假日）；
 * 4. **无任何行的月份**：必须给出可用的整月推断，而不是空列表（attendance 在
 *    "还没导入节假日模板"的月份也要能点名）；
 * 5. **跨月/跨年**：2 月/闰年 2 月/12 月的天数正确，且不属于该月的行不影响结果；
 * 6. **需考勤日集合**：`WORKING ∪ CAMPUS_WORKDAY ∪ ADJUSTED_WORKDAY`，
 *    且 `maxWorkingDate` 是该集合的最后一个元素（无考勤日时返回 null）。
 */
class CalendarCompositionTest {

    private fun override(date: String, type: DayType) =
        CalendarDay(LocalDate.parse(date), type, "校区覆盖")

    private fun global(date: String, type: DayType) =
        CalendarDay(LocalDate.parse(date), type, "全局模板")

    // ── 1. 自然周末推断 ───────────────────────────────────────────────────────

    @Test
    fun `无任何行时按自然周末推断`() {
        // 2026-03-02 是周一，2026-03-07 是周六，03-08 是周日
        assertEquals(DayType.WORKING, resolveDayType(LocalDate.parse("2026-03-02"), null, null))
        assertEquals(DayType.CAMPUS_HOLIDAY, naturalTypeOf(LocalDate.parse("2026-03-07")))
        assertEquals(DayType.CAMPUS_HOLIDAY, resolveDayType(LocalDate.parse("2026-03-08"), null, null))
    }

    @Test
    fun `无任何行的月份也要给出整月推断（不能返回空列表）`() {
        val view = composeMonthView(YearMonth.of(2026, 3), emptyList(), emptyList())

        assertEquals(31, view.size)
        assertEquals(LocalDate.parse("2026-03-01"), view.first().date)
        assertEquals(LocalDate.parse("2026-03-31"), view.last().date)
        // 2026-03 的需考勤日 = 22 个工作日（3 月 1 日是周日）
        assertEquals(22, view.count { it.type.isAttendanceDay() })
    }

    // ── 2. 全局模板调休 ───────────────────────────────────────────────────────

    @Test
    fun `全局模板把自然周末调休成需考勤日`() {
        val saturday = LocalDate.parse("2026-03-07")
        assertEquals(DayType.CAMPUS_HOLIDAY, naturalTypeOf(saturday))

        val view = composeMonthView(
            YearMonth.of(2026, 3),
            campusOverrides = emptyList(),
            globalRows = listOf(global("2026-03-07", DayType.ADJUSTED_WORKDAY)),
        )

        val day = view.single { it.date == saturday }
        assertEquals(DayType.ADJUSTED_WORKDAY, day.type)
        assertTrue(day.type.isAttendanceDay(), "调休上班日必须计入需考勤日")
        assertEquals("全局模板", day.remark, "备注要取生效那一级的")
    }

    @Test
    fun `全局模板把工作日变成法定节假日`() {
        // 2026-05-01 是周五
        val view = composeMonthView(
            YearMonth.of(2026, 5),
            campusOverrides = emptyList(),
            globalRows = listOf(global("2026-05-01", DayType.HOLIDAY)),
        )
        val day = view.single { it.date == LocalDate.parse("2026-05-01") }
        assertEquals(DayType.HOLIDAY, day.type)
        assertFalse(day.type.isAttendanceDay())
    }

    // ── 3. 校区覆盖压掉全局行 ─────────────────────────────────────────────────

    @Test
    fun `校区覆盖优先于全局模板：校区把全局的假日改成上课日`() {
        val date = LocalDate.parse("2026-05-01")
        val view = composeMonthView(
            YearMonth.of(2026, 5),
            campusOverrides = listOf(override("2026-05-01", DayType.CAMPUS_WORKDAY)),
            globalRows = listOf(global("2026-05-01", DayType.HOLIDAY)),
        )

        val day = view.single { it.date == date }
        assertEquals(DayType.CAMPUS_WORKDAY, day.type, "CAMPUS 覆盖必须压掉 GLOBAL 行")
        assertTrue(day.type.isAttendanceDay())
        assertEquals("校区覆盖", day.remark)
    }

    @Test
    fun `校区覆盖优先于全局模板：校区把全局的调休改成放假日`() {
        val date = LocalDate.parse("2026-03-07")
        val day = composeDay(
            date = date,
            campusOverrides = listOf(override("2026-03-07", DayType.CAMPUS_HOLIDAY)),
            globalRows = listOf(global("2026-03-07", DayType.ADJUSTED_WORKDAY)),
        )

        assertEquals(DayType.CAMPUS_HOLIDAY, day.type)
        assertFalse(day.type.isAttendanceDay(), "校区放假日必须不计入需考勤日，哪怕全局标了调休")
    }

    @Test
    fun `校区覆盖优先于自然周末推断`() {
        // 周日被校区标成上课日
        val sunday = LocalDate.parse("2026-03-08")
        val day = composeDay(sunday, listOf(override("2026-03-08", DayType.CAMPUS_WORKDAY)), emptyList())
        assertEquals(DayType.CAMPUS_WORKDAY, day.type)
        assertTrue(day.type.isAttendanceDay())
    }

    // ── 4/5. 跨月、跨年、闰年 ─────────────────────────────────────────────────

    @Test
    fun `月份天数正确（含闰年二月与十二月）`() {
        assertEquals(28, composeMonthView(YearMonth.of(2026, 2), emptyList(), emptyList()).size)
        assertEquals(29, composeMonthView(YearMonth.of(2028, 2), emptyList(), emptyList()).size)
        assertEquals(31, composeMonthView(YearMonth.of(2026, 12), emptyList(), emptyList()).size)
        assertEquals(30, composeMonthView(YearMonth.of(2026, 4), emptyList(), emptyList()).size)
    }

    @Test
    fun `不属于该月的行不影响结果（不会把相邻月份的行算进来）`() {
        val view = composeMonthView(
            YearMonth.of(2026, 3),
            campusOverrides = listOf(
                override("2026-02-28", DayType.CAMPUS_HOLIDAY), // 上个月
                override("2026-04-01", DayType.CAMPUS_WORKDAY),  // 下个月
            ),
            globalRows = listOf(global("2026-12-31", DayType.HOLIDAY)), // 跨年
        )

        assertEquals(31, view.size)
        assertTrue(view.all { it.date.monthValue == 3 })
        // 3 月的每一天都只由自然推断决定
        assertEquals(31, view.count { it.remark == null })
    }

    @Test
    fun `跨年边界：12 月 31 日与次年 1 月 1 日各自按自己的年份合成`() {
        val december = composeDay(
            LocalDate.parse("2026-12-31"),
            emptyList(),
            listOf(global("2026-12-31", DayType.HOLIDAY)),
        )
        val january = composeDay(
            LocalDate.parse("2027-01-01"),
            emptyList(),
            listOf(global("2027-01-01", DayType.ADJUSTED_WORKDAY)),
        )

        assertEquals(DayType.HOLIDAY, december.type)
        assertEquals(DayType.ADJUSTED_WORKDAY, january.type)
        assertTrue(january.type.isAttendanceDay())
    }

    // ── 6. 需考勤日集合与 maxWorkingDate ──────────────────────────────────────

    @Test
    fun `需考勤日 = WORKING 并 CAMPUS_WORKDAY 并 ADJUSTED_WORKDAY`() {
        val month = YearMonth.of(2026, 3)
        val days = composeAttendanceDays(
            month = month,
            campusOverrides = listOf(override("2026-03-07", DayType.CAMPUS_WORKDAY)), // 周六上课
            globalRows = listOf(
                global("2026-03-02", DayType.HOLIDAY),             // 周一放假
                global("2026-03-08", DayType.ADJUSTED_WORKDAY),     // 周日调休上班
            ),
        )

        assertFalse(days.contains(LocalDate.parse("2026-03-02")), "法定节假日不是需考勤日")
        assertTrue(days.contains(LocalDate.parse("2026-03-07")), "校区上课日（周六）是需考勤日")
        assertTrue(days.contains(LocalDate.parse("2026-03-08")), "调休上班日（周日）是需考勤日")
        assertEquals(days.sorted(), days, "需考勤日必须升序")
        assertEquals(days.distinct(), days, "需考勤日不得重复")
    }

    @Test
    fun `maxWorkingDate 取该月最后一个需考勤日`() {
        val month = YearMonth.of(2026, 3)
        val max = composeMaxAttendanceDate(
            month = month,
            campusOverrides = emptyList(),
            globalRows = emptyList(),
        )
        // 2026-03-31 是周二，因此它就是最后一个需考勤日
        assertEquals(LocalDate.parse("2026-03-31"), max)
    }

    @Test
    fun `maxWorkingDate 在该月无任何需考勤日时返回 null`() {
        // 极端构造：把 2026-04 的每一天都标成 HOLIDAY（全球停摆）
        val april = YearMonth.of(2026, 4)
        val allHolidays = (1..april.lengthOfMonth()).map { global("2026-04-%02d".format(it), DayType.HOLIDAY) }

        assertNull(composeMaxAttendanceDate(april, emptyList(), allHolidays))
        assertTrue(composeAttendanceDays(april, emptyList(), allHolidays).isEmpty())
        // 但月视图仍然要有 30 行（"全是假日"也是一种有效结果）
        assertEquals(30, composeMonthView(april, emptyList(), allHolidays).size)
    }

    @Test
    fun `isAttendanceDay 的判定与契约文档一致`() {
        assertTrue(DayType.WORKING.isAttendanceDay())
        assertTrue(DayType.CAMPUS_WORKDAY.isAttendanceDay())
        assertTrue(DayType.ADJUSTED_WORKDAY.isAttendanceDay())
        assertFalse(DayType.HOLIDAY.isAttendanceDay())
        assertFalse(DayType.CAMPUS_HOLIDAY.isAttendanceDay())
    }
}
