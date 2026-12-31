package com.kmpc.contracts.port

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth

/**
 * 供 billing P4 等下游读取的学生月归档不可变快照端口（由 attendance 实现）。
 * 仅暴露已归档版本，实时月视图不通过此端口返回。
 */
interface StudentAttendanceArchiveQueryPort {
    fun activeSnapshot(campusId: Long, studentId: Long, month: YearMonth): StudentAttendanceArchiveSnapshot?
    fun activeSnapshots(campusId: Long, studentIds: Collection<Long>, month: YearMonth): Map<Long, StudentAttendanceArchiveSnapshot>
    fun snapshot(campusId: Long, studentId: Long, month: YearMonth, archiveVersion: Long): StudentAttendanceArchiveSnapshot?
}

data class ArchivedAttendanceDayFact(
    val date: LocalDate,
    val attendanceDay: Boolean,
    val calendarDayType: String,
    val clazzId: Long,
    val membershipId: Long,
    val result: String?,
    val leaveRecordId: Long?,
    val leaveType: String?,
    val auditEventId: String?,
)

data class StudentAttendanceArchiveSnapshot(
    val campusId: Long,
    val studentId: Long,
    val month: YearMonth,
    val archiveVersion: Long,
    val archivedBy: Long,
    val archivedByName: String?,
    val archivedAt: Instant,
    val calendarDigest: String,
    val expectedDays: Int,
    val presentDays: Int,
    val leaveDays: Int,
    val attendanceRate: BigDecimal?,
    val days: List<ArchivedAttendanceDayFact>,
)
