package com.kmpc.attendance.application.query

import com.kmpc.attendance.domain.AttendanceCoverage
import com.kmpc.contracts.port.AttendanceEnrollmentQueryPort
import com.kmpc.contracts.port.AttendancePrimaryMembership
import com.kmpc.contracts.port.CalendarQueryPort
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.vo.CalendarDay
import java.time.LocalDate
import java.time.YearMonth
import org.springframework.transaction.annotation.Transactional

/**
 * 内部日历及学籍范围读取。调用方负责对象级授权；班级必须属于传入校区。
 * 排班和正式考勤写入有独立的事务内当前读与并发规则。
 */
@Transactional("tenantTransactionManager", readOnly = true)
class AttendanceScopeQuery(
    private val businessDate: AttendanceBusinessDate,
    private val calendars: CalendarQueryPort,
    private val enrollment: AttendanceEnrollmentQueryPort,
    private val clazzes: ClazzQueryPort,
) {

    fun forClassDay(campusId: Long, clazzId: Long, date: LocalDate): ClassAttendanceScope =
        forClass(campusId, clazzId, AttendanceCoverage(date, date))

    fun forClassMonth(campusId: Long, clazzId: Long, month: YearMonth): ClassAttendanceScope =
        forClass(campusId, clazzId, AttendanceCoverage(month.atDay(1), month.atEndOfMonth()))

    fun forStudentMonth(campusId: Long, studentId: Long, month: YearMonth): StudentAttendanceScope {
        val today = businessDate.today(campusId)
        require(enrollment.studentExists(studentId)) { "学籍不存在：studentId=$studentId" }
        val calendar = calendar(campusId, month, today)
        val memberships = enrollment.primaryMembershipsForStudent(studentId, month.atDay(1), month.atEndOfMonth())
        return StudentAttendanceScope(
            studentId = studentId,
            calendar = calendar,
            memberships = memberships.filter { it.campusId == campusId }.map { it.withCalendar(calendar) },
        )
    }

    private fun forClass(campusId: Long, clazzId: Long, coverage: AttendanceCoverage): ClassAttendanceScope {
        val today = businessDate.today(campusId)
        require(clazzes.campusOf(clazzId) == campusId) {
            "班级不存在或不属于当前校区：campusId=$campusId, clazzId=$clazzId"
        }
        val calendar = calendar(campusId, YearMonth.from(coverage.from), today)
        val memberships = enrollment.primaryMembershipsForClazz(clazzId, coverage.from, coverage.to)
        check(memberships.all { it.clazzId == clazzId && it.campusId == campusId }) {
            "班级主班归属无法与目标校区和班级核对：campusId=$campusId, clazzId=$clazzId"
        }
        return ClassAttendanceScope(
            clazzId = clazzId,
            calendar = calendar,
            members = memberships.groupBy { it.studentId }.map { (studentId, segments) ->
                AttendanceClassMemberScope(studentId, segments.map { it.withCalendar(calendar) })
            },
        )
    }

    private fun calendar(campusId: Long, month: YearMonth, today: LocalDate): AttendanceCalendar {
        val days = calendars.monthView(campusId, month).sortedBy { it.date }
        val expectedDates = (1..month.lengthOfMonth()).map(month::atDay)
        check(days.map { it.date } == expectedDates) {
            "校历月份不完整：campusId=$campusId, month=$month"
        }
        return AttendanceCalendar(campusId, today, month, days)
    }

    private fun AttendancePrimaryMembership.withCalendar(calendar: AttendanceCalendar): AttendanceMembershipScope =
        AttendanceMembershipScope(
            membership = this,
            requiredDays = AttendanceCoverage(effectiveFrom, effectiveTo).requiredDays(calendar.workingDays),
        )
}

/** 在应用查询入口按目标校区取得本次查询的业务日期。 */
fun interface AttendanceBusinessDate {
    fun today(campusId: Long): LocalDate
}

data class AttendanceCalendar(
    val campusId: Long,
    val today: LocalDate,
    val month: YearMonth,
    val days: List<CalendarDay>,
) {
    val workingDays: List<LocalDate> = days.filter { it.type.isAttendanceDay() }.map { it.date }
}

data class AttendanceMembershipScope(
    val membership: AttendancePrimaryMembership,
    val requiredDays: List<LocalDate>,
)

data class AttendanceClassMemberScope(
    val studentId: Long,
    val memberships: List<AttendanceMembershipScope>,
)

data class ClassAttendanceScope(
    val clazzId: Long,
    val calendar: AttendanceCalendar,
    val members: List<AttendanceClassMemberScope>,
)

data class StudentAttendanceScope(
    val studentId: Long,
    val calendar: AttendanceCalendar,
    val memberships: List<AttendanceMembershipScope>,
)
