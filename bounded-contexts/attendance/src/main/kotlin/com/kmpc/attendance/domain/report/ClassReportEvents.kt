package com.kmpc.attendance.domain.report

import com.kmpc.platform.domain.DomainEvent
import java.time.Instant
import java.util.UUID

enum class ClassReportStatus { PENDING_GENERATION, GENERATED, STALE }

enum class ClassReportTriggerType { MANUAL, SCHEDULED }

data class ClassAttendanceReportPublishedEvt(
    val reportId: Long,
    val campusId: Long,
    val clazzId: Long,
    val month: String,
    val reportVersion: Long,
    val sourceDigest: String,
    val triggerType: ClassReportTriggerType,
    val actorId: Long,
    val commandId: UUID,
    override val occurredAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = reportId.toString(),
) : DomainEvent

data class ClassAttendanceReportStaleEvt(
    val reportId: Long,
    val campusId: Long,
    val clazzId: Long,
    val month: String,
    val latestVersion: Long,
    val publishedSourceDigest: String,
    val currentSourceDigest: String,
    val triggerEventId: UUID,
    override val occurredAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = reportId.toString(),
) : DomainEvent
