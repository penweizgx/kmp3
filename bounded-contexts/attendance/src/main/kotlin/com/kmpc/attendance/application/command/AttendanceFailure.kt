package com.kmpc.attendance.application.command

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import java.time.LocalDate

data class AttendanceDateFailure(val date: LocalDate, val reasonCode: String)
data class AttendanceFailureDetail(
    val studentId: Long?, val campusId: Long, val clazzId: Long?,
    val dates: List<AttendanceDateFailure>, val months: List<String> = emptyList(), val currentVersion: Long? = null,
    val reasonCode: String = dates.firstOrNull()?.reasonCode ?: "ATTENDANCE_FAILURE",
)

fun attendanceFailure(
    code: ErrorCode, campusId: Long, studentId: Long?, clazzId: Long?, date: LocalDate,
    reason: String, version: Long? = null, months: List<String> = emptyList(),
): Nothing = throw BizException(code, data = AttendanceFailureDetail(
    studentId, campusId, clazzId, listOf(AttendanceDateFailure(date, reason)), months, version,
))
