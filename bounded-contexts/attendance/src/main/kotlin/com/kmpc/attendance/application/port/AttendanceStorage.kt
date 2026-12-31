package com.kmpc.attendance.application.port

import com.kmpc.attendance.domain.recognition.*
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth

data class AttendanceStoredDay(
    val attendance: DayAttendance,
    val occurredAt: Instant?,
    val actorId: Long?,
    val actorName: String?,
    val eventId: java.util.UUID? = null,
)

data class AttendanceMonthLock(val locked: Boolean, val archiveVersion: Long?)
data class AttendanceAuditEntry(val event: DayAttendanceChangedEvt, val version: Long)
data class AttendanceAuditPage(val items: List<AttendanceAuditEntry>, val total: Long)

interface AttendanceStorage {
    fun currentDay(key: DayAttendanceKey): DayAttendance?
    fun currentDays(campusId: Long, studentId: Long, from: LocalDate, to: LocalDate): List<DayAttendance>
    fun days(campusId: Long, studentIds: Collection<Long>, from: LocalDate, to: LocalDate): List<AttendanceStoredDay>
    fun lockMonth(campusId: Long, studentId: Long, month: YearMonth): AttendanceMonthLock
    fun monthLocks(campusId: Long, studentIds: Collection<Long>, month: YearMonth): Map<Long, AttendanceMonthLock>
    fun auditPage(campusId: Long, studentId: Long, dates: Set<LocalDate>, offset: Int, size: Int, clazzId: Long?): AttendanceAuditPage
}

interface AttendanceTransactions { fun <T> independent(block: () -> T): T }
