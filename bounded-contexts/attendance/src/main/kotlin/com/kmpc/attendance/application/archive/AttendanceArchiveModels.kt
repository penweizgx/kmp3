package com.kmpc.attendance.application.archive

import com.kmpc.attendance.domain.archive.UnlockRequestStatus
import com.kmpc.contracts.port.ArchivedAttendanceDayFact
import com.kmpc.contracts.port.StudentAttendanceArchiveSnapshot
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

/** 冻结进学生月快照 JSON 的完整结构（同时服务 UI-03 历史快照查看、D5 报表生成与 Billing P4）。 */
data class AttendanceSnapshotCalendarDay(
    val date: LocalDate,
    val dayType: String,
    val attendanceDay: Boolean,
)

data class AttendanceSnapshotDayItem(
    val date: LocalDate,
    val attendanceDay: Boolean,
    val calendarDayType: String,
    val clazzId: Long,
    val clazzName: String,
    val membershipId: Long,
    val result: String?,
    val leaveRecordId: Long?,
    val leaveType: String?,
    val leaveApplicationId: Long?,
    val auditEventId: String?,
    val remark: String?,
    val recognizedAt: Instant?,
    val actorId: Long?,
    val actorName: String?,
)

data class AttendanceSnapshotPayload(
    val calendarDays: List<AttendanceSnapshotCalendarDay>,
    val expectedDays: Int,
    val presentDays: Int,
    val leaveDays: Int,
    val attendanceRate: BigDecimal?,
    val days: List<AttendanceSnapshotDayItem>,
) {
    fun toContract(
        campusId: Long,
        studentId: Long,
        month: YearMonth,
        archiveVersion: Long,
        archivedBy: Long,
        archivedByName: String?,
        archivedAt: Instant,
        calendarDigest: String,
    ): StudentAttendanceArchiveSnapshot = StudentAttendanceArchiveSnapshot(
        campusId = campusId,
        studentId = studentId,
        month = month,
        archiveVersion = archiveVersion,
        archivedBy = archivedBy,
        archivedByName = archivedByName,
        archivedAt = archivedAt,
        calendarDigest = calendarDigest,
        expectedDays = expectedDays,
        presentDays = presentDays,
        leaveDays = leaveDays,
        attendanceRate = attendanceRate,
        days = days.map { d ->
            ArchivedAttendanceDayFact(
                date = d.date,
                attendanceDay = d.attendanceDay,
                calendarDayType = d.calendarDayType,
                clazzId = d.clazzId,
                membershipId = d.membershipId,
                result = d.result,
                leaveRecordId = d.leaveRecordId,
                leaveType = d.leaveType,
                auditEventId = d.auditEventId,
            )
        },
    )
}

data class StoredStudentSnapshot(
    val snapshotId: Long,
    val studentMonthId: Long,
    val campusId: Long,
    val studentId: Long,
    val month: YearMonth,
    val archiveVersion: Long,
    val archivedBy: Long,
    val archivedByName: String?,
    val archivedAt: Instant,
    val calendarDigest: String,
    val payload: AttendanceSnapshotPayload,
)

data class ArchiveVersionSummary(
    val archiveVersion: Long,
    val active: Boolean,
    val archivedBy: Long,
    val archivedByName: String?,
    val archivedAt: Instant,
    val calendarDigest: String,
)

data class UnlockRequestRecord(
    val requestId: Long,
    val campusId: Long,
    val studentId: Long,
    val month: YearMonth,
    val studentMonthId: Long,
    val targetArchiveVersion: Long,
    val status: UnlockRequestStatus,
    val reason: String,
    val requestedBy: Long,
    val requestedByName: String?,
    val requestedAt: Instant,
    val decidedBy: Long?,
    val decidedByName: String?,
    val decidedAt: Instant?,
    val decisionReason: String?,
    val version: Long,
)

data class LockedStudentMonthState(
    val studentMonthId: Long,
    val locked: Boolean,
    val activeArchiveVersion: Long?,
    val lastArchiveVersion: Long,
)

data class ArchiveCommandReceipt(
    val studentId: Long,
    val campusId: Long,
    val month: String,
    val studentMonthId: Long,
    val snapshotId: Long,
    val archiveVersion: Long,
    val expectedDays: Int,
    val presentDays: Int,
    val leaveDays: Int,
    val attendanceRatePercent: BigDecimal?,
    val eventId: UUID,
)

data class UnlockCommandReceipt(
    val requestId: Long,
    val studentId: Long,
    val campusId: Long,
    val month: String,
    val targetArchiveVersion: Long,
    val status: String,
    val version: Long,
    val locked: Boolean,
    val eventId: UUID,
)

data class ArchiveBatchItemResult(
    val studentId: Long,
    val code: Int,
    val msg: String,
    val retryable: Boolean,
    val data: Any?,
)

data class ArchiveBatchResult(
    val succeededCount: Int,
    val failedCount: Int,
    val items: List<ArchiveBatchItemResult>,
)

interface AttendanceArchivePort {
    fun lockOrCreateMonth(campusId: Long, studentId: Long, month: YearMonth): LockedStudentMonthState
    fun saveArchive(
        commandId: UUID,
        tenantId: Long,
        fingerprint: String,
        campusId: Long,
        studentId: Long,
        month: YearMonth,
        clazzIds: List<Long>,
        actorId: Long,
        actorName: String?,
        occurredAt: Instant,
        calendarDigest: String,
        payload: AttendanceSnapshotPayload,
    ): ArchiveCommandReceipt

    fun replayArchive(commandId: UUID, tenantId: Long, fingerprint: String): ArchiveCommandReceipt?
    fun replayUnlock(commandId: UUID, tenantId: Long, fingerprint: String): UnlockCommandReceipt?

    fun findSnapshot(campusId: Long, studentId: Long, month: YearMonth, version: Long): StoredStudentSnapshot?
    fun findActiveSnapshot(campusId: Long, studentId: Long, month: YearMonth): StoredStudentSnapshot?
    fun findActiveSnapshots(campusId: Long, studentIds: Collection<Long>, month: YearMonth): Map<Long, StoredStudentSnapshot>
    fun listVersionSummaries(campusId: Long, studentId: Long, month: YearMonth, activeVersion: Long?): List<ArchiveVersionSummary>
    fun findLeaveTypesByRecordIds(recordIds: Collection<Long>): Map<Long, String>

    fun createUnlockRequest(
        commandId: UUID,
        tenantId: Long,
        fingerprint: String,
        campusId: Long,
        studentId: Long,
        month: YearMonth,
        studentMonthId: Long,
        targetArchiveVersion: Long,
        reason: String,
        actorId: Long,
        actorName: String?,
        occurredAt: Instant,
    ): UnlockCommandReceipt

    fun findUnlockRequest(campusId: Long, requestId: Long): UnlockRequestRecord?
    fun findPendingUnlockRequests(campusId: Long, studentIds: Collection<Long>, month: YearMonth): Map<Long, UnlockRequestRecord>
    fun listUnlockRequests(
        campusId: Long,
        studentIds: Set<Long>?,
        month: YearMonth?,
        status: UnlockRequestStatus?,
        offset: Int,
        size: Int,
    ): Pair<List<UnlockRequestRecord>, Long>

    fun decideUnlockRequest(
        commandId: UUID,
        tenantId: Long,
        fingerprint: String,
        campusId: Long,
        requestId: Long,
        expectedVersion: Long,
        approve: Boolean,
        reason: String?,
        actorId: Long,
        actorName: String?,
        occurredAt: Instant,
    ): UnlockCommandReceipt
}

object CalendarDigest {
    fun of(days: List<AttendanceSnapshotCalendarDay>): String {
        val canonical = days.sortedBy { it.date }.joinToString("|") {
            "v1:${it.date}:${it.dayType}:${if (it.attendanceDay) "1" else "0"}"
        }
        return sha256(canonical)
    }

    fun sha256(raw: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
