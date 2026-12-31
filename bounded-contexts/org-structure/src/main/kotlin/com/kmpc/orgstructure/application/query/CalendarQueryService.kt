package com.kmpc.orgstructure.application.query

import com.kmpc.contracts.vo.CalendarDay
import com.kmpc.contracts.vo.DayType
import com.kmpc.orgstructure.domain.calendar.CalendarDateState
import com.kmpc.orgstructure.domain.calendar.toLegacyDay
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.time.YearMonth

/**
 * 日历查询服务：为 `CalendarQueryPort` 等跨上下文读端口提供兼容的日型快照。
 *
 * 所有日期事实均来自国家已发布日历、校区逐日定义与自然日的三层合成结果（[CampusCalendarFacts]）。
 */
@Transactional("tenantTransactionManager", readOnly = true)
open class CalendarQueryService(
    private val facts: CampusCalendarFacts,
) {

    /** 某日是否需考勤日（合成后的最终判定）。 */
    fun isWorkingDay(campusId: Long, date: LocalDate): Boolean =
        dayTypeOf(campusId, date).isAttendanceDay()

    /** 某日合成后的日型。 */
    fun dayTypeOf(campusId: Long, date: LocalDate): DayType = dayOf(campusId, date).type

    /** 某日合成详情（含生效层备注）。 */
    fun dayOf(campusId: Long, date: LocalDate): CalendarDay =
        facts.snapshot(campusId, listOf(date)).fact(date).toLegacyDay()

    /** 某月全部需考勤日（升序）。 */
    fun workingDays(campusId: Long, month: YearMonth): List<LocalDate> =
        monthView(campusId, month).filter { day -> day.type.isAttendanceDay() }.map { day -> day.date }

    /**
     * 某月最后一个需考勤日；该月无任何需考勤日时返回 null。
     *
     * attendance C7 月结算用它判定"能否结算"（`maxWorkingDate(month) ≤ today`）。
     */
    fun maxWorkingDate(campusId: Long, month: YearMonth): LocalDate? =
        workingDays(campusId, month).lastOrNull()

    /** 某月完整日历视图（含非考勤日与其日型）。 */
    fun monthView(campusId: Long, month: YearMonth): List<CalendarDay> {
        val dates = (1..month.lengthOfMonth()).map(month::atDay)
        val snapshot = facts.snapshot(campusId, dates)
        return dates.map { snapshot.fact(it).toLegacyDay() }
    }

    /** 某校区某年的显式校区日历定义行（不含自然推断与国家节假日）。 */
    fun yearOverrides(campusId: Long, year: Int): List<CalendarDay> {
        val dates = datesOfYear(year)
        return facts.snapshot(campusId, dates).campus.entries.sortedBy { it.key }.mapNotNull { (date, state) ->
            state.definition?.let { definition ->
                val type = if (definition.type.state == CalendarDateState.NORMAL) DayType.CAMPUS_WORKDAY else DayType.CAMPUS_HOLIDAY
                CalendarDay(date, type, definition.remark)
            }
        }
    }

    private fun datesOfYear(year: Int): List<LocalDate> =
        LocalDate.of(year, 1, 1).datesUntil(LocalDate.of(year + 1, 1, 1)).toList()
}
