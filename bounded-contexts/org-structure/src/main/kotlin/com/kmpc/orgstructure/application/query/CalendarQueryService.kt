package com.kmpc.orgstructure.application.query

import com.kmpc.contracts.vo.CalendarDay
import com.kmpc.contracts.vo.DayType
import com.kmpc.orgstructure.domain.calendar.composeAttendanceDays
import com.kmpc.orgstructure.domain.calendar.composeDay
import com.kmpc.orgstructure.domain.calendar.composeMaxAttendanceDate
import com.kmpc.orgstructure.domain.calendar.composeMonthView
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateState
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateType
import com.kmpc.orgstructure.domain.calendar.v2.toLegacyDay
import com.kmpc.orgstructure.domain.port.CalendarDayStore
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.time.YearMonth

/**
 * 日历查询服务：三级合成（AD-7）的行装载层。
 *
 * 合成规则本身**全部**在 `domain.calendar.CalendarComposition` 的纯函数里（有单测逐条覆盖边界）；
 * 本类只负责"把哪两组行喂给纯函数"：
 * - 全局模板行 = 目标日所在**年**的 `scope=GLOBAL` 行；
 * - 校区覆盖行 = 目标校区在目标区间内的行（月视图取整月，单日取该日）。
 *
 * 一个 `YearMonth` 永远落在同一年内，因此月视图只取一年的模板行即可——
 * 不需要"合并相邻年份"这种看似稳妥实则多一次查询的防御。
 */
@Transactional("tenantTransactionManager", readOnly = true)
open class CalendarQueryService(
    private val store: CalendarDayStore,
    private val v2: CampusCalendarFacts? = null,
) {

    /** 某日是否需考勤日（合成后的最终判定）。 */
    fun isWorkingDay(campusId: Long, date: LocalDate): Boolean =
        dayTypeOf(campusId, date).isAttendanceDay()

    /** 某日合成后的日型。 */
    fun dayTypeOf(campusId: Long, date: LocalDate): DayType = dayOf(campusId, date).type

    /**
     * 某日合成详情（含备注，供 REST 展示"这个日型是校区的决定还是平台的模板"）。
     *
     * 注意 `remark` 取**生效那一级**的备注（校区覆盖优先）：展示时若显示的是被压掉的
     * 全局模板备注，用户会以为覆盖没生效。
     */
    fun dayOf(campusId: Long, date: LocalDate): CalendarDay =
        v2?.snapshot(campusId, listOf(date))?.fact(date)?.toLegacyDay() ?: composeDay(
            date = date,
            campusOverrides = store.findCampusRange(campusId, date, date),
            globalRows = store.findGlobalYear(date.year),
        )

    /** 某月全部需考勤日（升序）。 */
    fun workingDays(campusId: Long, month: YearMonth): List<LocalDate> =
        v2?.let { monthView(campusId, month).filter { day -> day.type.isAttendanceDay() }.map { day -> day.date } }
            ?: composeAttendanceDays(month, campusOverrides(campusId, month), globalRows(month))

    /**
     * 某月最后一个需考勤日；该月无任何需考勤日时返回 null。
     *
     * attendance C7 月结算用它判定"能否结算"（`maxWorkingDate(month) ≤ today`）。
     */
    fun maxWorkingDate(campusId: Long, month: YearMonth): LocalDate? =
        if (v2 != null) workingDays(campusId, month).lastOrNull()
        else composeMaxAttendanceDate(month, campusOverrides(campusId, month), globalRows(month))

    /** 某月完整日历视图（含非考勤日与其日型）。 */
    fun monthView(campusId: Long, month: YearMonth): List<CalendarDay> =
        v2?.let { facts ->
            val dates = (1..month.lengthOfMonth()).map(month::atDay)
            val snapshot = facts.snapshot(campusId, dates)
            dates.map { snapshot.fact(it).toLegacyDay() }
        } ?: composeMonthView(month, campusOverrides(campusId, month), globalRows(month))

    /**
     * 某校区某年的覆盖行（`scope=CAMPUS`，不含全局模板行）。
     *
     * 刻意**不做合成**：`CalendarQueryPort.yearOverrides` 的契约就是"覆盖行本身"。
     * 调用方（校区日历设置页）要看的是"哪些天被显式设过"，
     * 合成会把它变成整年 365 行，"哪些是人工设的"这一信息就丢了。
     */
    fun yearOverrides(campusId: Long, year: Int): List<CalendarDay> =
        v2?.let { facts ->
            val dates = datesOfYear(year)
            facts.snapshot(campusId, dates).campus.entries.sortedBy { it.key }.mapNotNull { (date, state) ->
                state.definition?.let { definition ->
                    val type = if (definition.type.state == CalendarDateState.NORMAL) DayType.CAMPUS_WORKDAY else DayType.CAMPUS_HOLIDAY
                    CalendarDay(date, type, definition.remark)
                }
            }
        } ?: store.findCampusYear(campusId, year).sortedBy { it.date }

    /** 全局模板某年的行（本上下文 REST 查看模板用）。 */
    fun globalYear(year: Int): List<CalendarDay> =
        v2?.let { facts ->
            facts.published(year)?.year?.days.orEmpty().map {
                val type = if (it.type == CalendarDateType.NATIONAL_HOLIDAY) DayType.HOLIDAY else DayType.ADJUSTED_WORKDAY
                CalendarDay(it.date, type, it.holidayName)
            }
        } ?: store.findGlobalYear(year).sortedBy { it.date }

    private fun datesOfYear(year: Int): List<LocalDate> =
        LocalDate.of(year, 1, 1).datesUntil(LocalDate.of(year + 1, 1, 1)).toList()

    private fun campusOverrides(campusId: Long, month: YearMonth): List<CalendarDay> =
        store.findCampusRange(campusId, month.atDay(1), month.atEndOfMonth())

    private fun globalRows(month: YearMonth): List<CalendarDay> = store.findGlobalYear(month.year)
}
