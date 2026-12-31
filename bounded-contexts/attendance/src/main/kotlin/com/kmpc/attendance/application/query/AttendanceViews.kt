package com.kmpc.attendance.application.query

import com.kmpc.attendance.application.port.AttendanceMonthLock
import com.kmpc.attendance.application.port.AttendanceStoredDay
import com.kmpc.attendance.domain.recognition.*
import com.kmpc.contracts.vo.DayType
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

enum class AttendanceDayStatus { PRESENT, ON_LEAVE, PENDING_SIGN_IN, UNHANDLED_ABSENCE, NOT_STARTED, NON_ATTENDANCE_DAY, OUTSIDE_MEMBERSHIP }
data class AttendanceCalendarDayView(val date: LocalDate, val type: DayType, val remark: String?, val attendanceDay: Boolean)
data class AttendanceActionView(val action: String, val allowed: Boolean, val reasonCode: String?)
data class AttendanceRecognitionView(
    val attendanceId: Long, val version: Long, val result: DayAttendanceResult?, val remark: String?,
    val leaveRecordId: Long?, val leaveApplicationId: Long?, val recognizedAt: Instant?, val actorId: Long?, val actorName: String?,
) {
    companion object {
        fun from(record: AttendanceStoredDay): AttendanceRecognitionView = record.attendance.let { day ->
            AttendanceRecognitionView(day.id, day.version, day.current?.result, day.current?.remark,
                day.current?.leave?.recordId, day.current?.leave?.applicationId, record.occurredAt, record.actorId, record.actorName)
        }
    }
}
data class AttendanceRosterItem(
    val studentId: Long, val studentName: String?, val clazzId: Long, val clazzName: String,
    val status: AttendanceDayStatus, val recognition: AttendanceRecognitionView?,
    val monthLock: AttendanceMonthLock, val actions: List<AttendanceActionView>,
)
data class AttendanceRosterSummary(val expectedCount: Int, val presentCount: Int, val leaveCount: Int, val pendingCount: Int, val unprocessedAbsenceCount: Int)
data class AttendanceTodayClazz(
    val clazzId: Long, val displayName: String, val studentCount: Int, val summary: AttendanceRosterSummary,
)
data class AttendanceTodayOverview(
    val campusId: Long, val today: LocalDate, val scope: AttendanceAccessScopeType,
    val calendarDay: AttendanceCalendarDayView, val clazzes: List<AttendanceTodayClazz>,
)
data class AttendanceDailyRosterView(
    val campusId: Long, val clazzId: Long, val date: LocalDate, val today: LocalDate,
    val calendarDay: AttendanceCalendarDayView, val summary: AttendanceRosterSummary, val items: List<AttendanceRosterItem>,
)
data class AttendanceAuthorizedRange(val membershipId: Long, val clazzId: Long, val clazzName: String, val fromDate: LocalDate, val toDate: LocalDate)
data class AttendanceStudentDayView(
    val date: LocalDate, val clazzId: Long, val clazzName: String, val calendarDay: AttendanceCalendarDayView,
    val status: AttendanceDayStatus, val recognition: AttendanceRecognitionView?, val monthLock: AttendanceMonthLock,
    val actions: List<AttendanceActionView>,
)
data class AttendanceStudentSummary(
    val expectedDays: Int, val presentDays: Int, val leaveDays: Int, val pendingDays: Int,
    val unprocessedAbsenceDays: Int, val attendanceRatePercent: BigDecimal?,
)
data class AttendanceArchiveVersionView(
    val archiveVersion: Long, val active: Boolean, val archivedBy: Long, val archivedByName: String?,
    val archivedAt: Instant, val calendarDigest: String,
)
data class AttendanceStudentMonthView(
    val campusId: Long, val studentId: Long, val studentName: String?, val month: YearMonth, val today: LocalDate,
    val mode: String, val authorizedRanges: List<AttendanceAuthorizedRange>, val summary: AttendanceStudentSummary,
    val days: List<AttendanceStudentDayView>,
    val lock: AttendanceMonthLock = AttendanceMonthLock(false, null),
    val archiveVersion: Long? = null,
    val archiveVersions: List<AttendanceArchiveVersionView> = emptyList(),
)
data class AttendanceFactView(val result: DayAttendanceResult, val remark: String?, val leaveRecordId: Long?, val leaveApplicationId: Long?) {
    companion object { fun from(fact: DayAttendanceFact?): AttendanceFactView? = fact?.let { AttendanceFactView(it.result, it.remark, it.leave?.recordId, it.leave?.applicationId) } }
}
data class AttendanceAuditView(
    val eventId: UUID, val attendanceId: Long, val campusId: Long, val studentId: Long, val clazzId: Long,
    val attendanceDate: LocalDate, val action: DayAttendanceAction, val before: AttendanceFactView?, val after: AttendanceFactView?,
    val reason: String?, val actorId: Long, val actorName: String?, val occurredAt: Instant, val version: Long, val relatedLeaveApplicationId: Long?,
)
data class AttendanceHistoryPage(val items: List<AttendanceAuditView>, val page: Int, val size: Int, val total: Long, val totalPages: Int)
