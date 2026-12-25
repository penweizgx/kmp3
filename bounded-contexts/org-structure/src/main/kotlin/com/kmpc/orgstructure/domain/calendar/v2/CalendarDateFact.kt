package com.kmpc.orgstructure.domain.calendar.v2

import com.kmpc.platform.domain.requireInvariant
import java.time.DayOfWeek
import java.time.LocalDate

enum class CalendarDateState { NORMAL, REST }

enum class CalendarDateSource { NATURAL, NATIONAL, CAMPUS }

enum class CalendarDateType(val source: CalendarDateSource, val state: CalendarDateState) {
    WEEKDAY(CalendarDateSource.NATURAL, CalendarDateState.NORMAL),
    WEEKEND(CalendarDateSource.NATURAL, CalendarDateState.REST),
    NATIONAL_HOLIDAY(CalendarDateSource.NATIONAL, CalendarDateState.REST),
    NATIONAL_MAKEUP_WORKDAY(CalendarDateSource.NATIONAL, CalendarDateState.NORMAL),
    WINTER_BREAK(CalendarDateSource.CAMPUS, CalendarDateState.REST),
    SUMMER_BREAK(CalendarDateSource.CAMPUS, CalendarDateState.REST),
    SPRING_BREAK(CalendarDateSource.CAMPUS, CalendarDateState.REST),
    AUTUMN_BREAK(CalendarDateSource.CAMPUS, CalendarDateState.REST),
    DESIGNATED_NORMAL_DAY(CalendarDateSource.CAMPUS, CalendarDateState.NORMAL),
    DESIGNATED_REST_DAY(CalendarDateSource.CAMPUS, CalendarDateState.REST),
}

data class CalendarDateDefinition(val type: CalendarDateType, val description: String? = null) {
    init {
        when (type) {
            CalendarDateType.DESIGNATED_NORMAL_DAY, CalendarDateType.DESIGNATED_REST_DAY ->
                requireInvariant(!description.isNullOrBlank(), "指定正常日和指定休息日必须填写备注")
            else -> Unit
        }
    }

    val state: CalendarDateState get() = type.state
    val source: CalendarDateSource get() = type.source
}

data class CalendarDateFact(
    val date: LocalDate,
    val natural: CalendarDateDefinition,
    val national: CalendarDateDefinition?,
    val campus: CalendarDateDefinition?,
) {
    val weekday: DayOfWeek get() = date.dayOfWeek
    val isWeekend: Boolean get() = natural.type == CalendarDateType.WEEKEND
    val effective: CalendarDateDefinition get() = campus ?: national ?: natural
}

fun composeCalendarDate(
    date: LocalDate,
    nationalYear: NationalCalendarYear?,
    campus: CalendarDateDefinition?,
): CalendarDateFact {
    require(nationalYear == null || nationalYear.year == date.year) { "国家日历年度必须与查询日期一致" }
    require(campus == null || campus.source == CalendarDateSource.CAMPUS) { "校区层只能使用校区日期类型" }
    val naturalType = when (date.dayOfWeek) {
        DayOfWeek.SATURDAY, DayOfWeek.SUNDAY -> CalendarDateType.WEEKEND
        else -> CalendarDateType.WEEKDAY
    }
    return CalendarDateFact(
        date = date,
        natural = CalendarDateDefinition(naturalType),
        national = nationalYear?.publishedDefinition(date),
        campus = campus,
    )
}
