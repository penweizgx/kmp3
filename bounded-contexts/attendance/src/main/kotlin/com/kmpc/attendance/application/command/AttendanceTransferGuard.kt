package com.kmpc.attendance.application.command

import com.kmpc.attendance.application.port.AttendanceStorage
import com.kmpc.attendance.domain.recognition.DayAttendanceResult
import com.kmpc.contracts.port.AttendanceCalendarWritePort
import com.kmpc.contracts.port.AttendanceEnrollmentWritePort
import com.kmpc.contracts.port.TransferAttendanceGuardPort
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import java.time.LocalDate
import java.time.YearMonth

class AttendanceTransferGuard(
    private val calendars: AttendanceCalendarWritePort,
    private val enrollment: AttendanceEnrollmentWritePort,
    private val storage: AttendanceStorage,
) : TransferAttendanceGuardPort {
    override fun prepareCalendar(year: Int) = calendars.prepareYears(listOf(year))

    override fun lockCalendar(year: Int) = calendars.lockYears(listOf(year))

    override fun requireComplete(studentId: Long, campusId: Long, sourceClazzId: Long, effectiveFrom: LocalDate) {
        val month = YearMonth.from(effectiveFrom)
        if (effectiveFrom == month.atDay(1)) return
        val from = month.atDay(1)
        val to = effectiveFrom.minusDays(1)
        val memberships = enrollment.currentPrimaryMemberships(studentId, from, to)
            .filter { it.clazzId == sourceClazzId && it.campusId == campusId }
        val required = calendars.currentMonth(campusId, month).filter { day ->
            day.date <= to && day.type.isAttendanceDay() && memberships.any { day.date in it.effectiveFrom..it.effectiveTo }
        }.map { it.date }
        val facts = storage.currentDays(campusId, studentId, from, to).associateBy { it.key.date }
        val missing = required.filter { date -> facts[date]?.current?.result !in setOf(DayAttendanceResult.PRESENT, DayAttendanceResult.ON_LEAVE) }
        if (missing.isNotEmpty()) throw BizException(ErrorCode.ATTENDANCE_TRANSFER_INCOMPLETE, data = AttendanceFailureDetail(
            studentId, campusId, sourceClazzId, missing.map { AttendanceDateFailure(it, "ATTENDANCE_INCOMPLETE") },
        ))
    }
}
