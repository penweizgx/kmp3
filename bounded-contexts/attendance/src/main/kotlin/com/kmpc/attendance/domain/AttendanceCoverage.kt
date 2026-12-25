package com.kmpc.attendance.domain

import java.time.LocalDate

/** 应考勤日期来自有效校历和实际主班归属区间的交集，两个区间端点均有效。 */
data class AttendanceCoverage(
    val from: LocalDate,
    val to: LocalDate,
) {
    init {
        require(!from.isAfter(to)) { "考勤区间起点必须在终点或之前" }
    }

    fun requiredDays(calendarWorkingDays: List<LocalDate>): List<LocalDate> =
        calendarWorkingDays.filter { it in from..to }
}
