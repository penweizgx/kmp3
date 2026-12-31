package com.kmpc.attendance.domain.archive

import com.kmpc.platform.domain.DomainEvent
import java.time.Instant
import java.time.YearMonth
import java.util.UUID

enum class UnlockRequestStatus { PENDING_REVIEW, APPROVED, REJECTED }

enum class ClassMonthStatus { NOT_STARTED, NO_ATTENDANCE_DAYS, IN_PROGRESS, READY_TO_ARCHIVE }

data class StudentMonthArchivedEvt(
    val campusId: Long,
    val studentId: Long,
    val month: String,
    val snapshotId: Long,
    val archiveVersion: Long,
    val clazzIds: List<Long>,
    val calendarDigest: String,
    val actorId: Long,
    val commandId: UUID,
    override val occurredAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = "${campusId}:${studentId}:${month}",
) : DomainEvent

data class StudentMonthUnlockRequestedEvt(
    val requestId: Long,
    val campusId: Long,
    val studentId: Long,
    val month: String,
    val targetArchiveVersion: Long,
    val reason: String,
    val actorId: Long,
    val commandId: UUID,
    override val occurredAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = requestId.toString(),
) : DomainEvent

data class StudentMonthUnlockApprovedEvt(
    val requestId: Long,
    val campusId: Long,
    val studentId: Long,
    val month: String,
    val targetArchiveVersion: Long,
    val reason: String?,
    val actorId: Long,
    val commandId: UUID,
    override val occurredAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = requestId.toString(),
) : DomainEvent

data class StudentMonthUnlockRejectedEvt(
    val requestId: Long,
    val campusId: Long,
    val studentId: Long,
    val month: String,
    val targetArchiveVersion: Long,
    val reason: String,
    val actorId: Long,
    val commandId: UUID,
    override val occurredAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = requestId.toString(),
) : DomainEvent

/** 根据当地日期、查询月与本月应考勤日列表推导班月标题状态。 */
fun deriveClassMonthStatus(
    month: YearMonth,
    today: java.time.LocalDate,
    attendanceDates: List<java.time.LocalDate>,
): ClassMonthStatus = when {
    month > YearMonth.from(today) -> ClassMonthStatus.NOT_STARTED
    attendanceDates.isEmpty() -> ClassMonthStatus.NO_ATTENDANCE_DAYS
    today <= attendanceDates.max() -> ClassMonthStatus.IN_PROGRESS
    else -> ClassMonthStatus.READY_TO_ARCHIVE
}
