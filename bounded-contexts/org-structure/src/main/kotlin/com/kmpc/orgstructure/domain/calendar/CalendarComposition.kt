package com.kmpc.orgstructure.domain.calendar

import com.kmpc.contracts.vo.CalendarDay
import com.kmpc.contracts.vo.DayType
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth

/*
 * 日历三级合成（AD-7）——**纯函数**，不碰数据库、不碰 Spring。
 *
 * 为什么要把它抽成纯函数：合成规则是 attendance 点名骨架的直接前提
 * （`CalendarQueryPort` 的全部方法都由它派生），而它的边界条件恰恰是最容易写错的地方——
 * 跨月、跨年、某月一行日历数据都没有、自然周末被调休、校区覆盖把全局行盖掉。
 * 纯函数意味着这些边界可以用极便宜的用例逐个钉死，不必启动数据库。
 *
 * 有效类型优先级：**校区覆盖(CAMPUS) > 全局模板(GLOBAL) > 自然周末推断**。
 * 需考勤日 = WORKING ∪ CAMPUS_WORKDAY ∪ ADJUSTED_WORKDAY（复用契约的 [DayType.isAttendanceDay]）。
 */

/**
 * 合成某日的日类型（三级优先）。
 *
 * @param date 目标日
 * @param campusType 校区覆盖行的类型；null = 该日无校区覆盖
 * @param globalType 全局模板行的类型；null = 该日无模板行
 * @return 合成后的日类型：校区覆盖 → 全局模板 → 自然周末推断（周六/周日 = CAMPUS_HOLIDAY）
 *
 * `CAMPUS_HOLIDAY` 作为**自然周末的推断值**而不是 `HOLIDAY`：语义上它是"校区不上课"，
 * 与全局模板的"法定节假日"是两件事——attendance 的月结算若按 `HOLIDAY` 统计节假日天数，
 * 用全局类型会把每个周末都算成法定节假日。这也与 [DayType] 的 KDoc 一致：
 * 取值都可能落在任意自然日上。
 */
fun resolveDayType(date: LocalDate, campusType: DayType?, globalType: DayType?): DayType =
    campusType ?: globalType ?: naturalTypeOf(date)

/** 自然周末推断：周六/周日视为校区放假日，其余为自然工作日。 */
fun naturalTypeOf(date: LocalDate): DayType = when (date.dayOfWeek) {
    DayOfWeek.SATURDAY, DayOfWeek.SUNDAY -> DayType.CAMPUS_HOLIDAY
    else -> DayType.WORKING
}

/**
 * 合成某月的完整日历视图（`CalendarQueryPort.monthView` 的领域实现）。
 *
 * 返回**当月每一天**一行（含非考勤日），升序。某月没有任何日历行时全部按自然周末推断——
 * 这是 attendance 最常见的"还没导入节假日模板"的状态，必须给出可用的结果而不是空列表。
 *
 * @param campusOverrides 校区覆盖行（`scope=CAMPUS`）
 * @param globalRows 全局模板行（`scope=GLOBAL`）
 */
fun composeMonthView(
    month: YearMonth,
    campusOverrides: Collection<CalendarDay>,
    globalRows: Collection<CalendarDay>,
): List<CalendarDay> {
    val overrides = campusOverrides.associateBy { it.date }
    val globals = globalRows.associateBy { it.date }

    return (1..month.lengthOfMonth()).map { dayOfMonth ->
        val date = month.atDay(dayOfMonth)
        val override = overrides[date]
        val type = resolveDayType(date, override?.type, globals[date]?.type)
        // remark 取"生效那一级"的备注：展示上要能解释这个日型是校区的决定还是平台的模板。
        CalendarDay(date = date, type = type, remark = override?.remark ?: globals[date]?.remark)
    }
}

/** 合成某日的最终结果（`CalendarQueryPort.isWorkingDay` 的领域实现）。 */
fun composeDay(
    date: LocalDate,
    campusOverrides: Collection<CalendarDay>,
    globalRows: Collection<CalendarDay>,
): CalendarDay {
    val override = campusOverrides.firstOrNull { it.date == date }
    val global = globalRows.firstOrNull { it.date == date }
    val type = resolveDayType(date, override?.type, global?.type)
    return CalendarDay(date = date, type = type, remark = override?.remark ?: global?.remark)
}
/**
 * 某月的全部需考勤日（升序）。
 *
 * = 该月合成结果里 [DayType.isAttendanceDay] 为真的日期。刻意不"先筛一遍原始行再合成"——
 * 那样会把"周末被调休成工作日"（全局 ADJUSTED_WORKDAY）与"校区覆盖掉全局行"两类情形写错。
 */
fun composeAttendanceDays(
    month: YearMonth,
    campusOverrides: Collection<CalendarDay>,
    globalRows: Collection<CalendarDay>,
): List<LocalDate> =
    composeMonthView(month, campusOverrides, globalRows)
        .filter { it.type.isAttendanceDay() }
        .map { it.date }

/**
 * 某月的最后一个需考勤日；该月无任何需考勤日时返回 null。
 *
 * attendance C7 月结算用它判定"能否结算"（`maxWorkingDate(month) <= today`）。
 */
fun composeMaxAttendanceDate(
    month: YearMonth,
    campusOverrides: Collection<CalendarDay>,
    globalRows: Collection<CalendarDay>,
): LocalDate? = composeAttendanceDays(month, campusOverrides, globalRows).lastOrNull()
