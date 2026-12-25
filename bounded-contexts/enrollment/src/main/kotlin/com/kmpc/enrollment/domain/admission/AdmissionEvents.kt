package com.kmpc.enrollment.domain.admission

import com.kmpc.platform.domain.DomainEvent
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

data class AdmissionEventMeta(
    val commandId: UUID,
    val tenantId: Long,
    val campusId: Long,
    val admissionId: Long,
    val operatorId: Long,
    val version: Long,
    val at: Instant,
    val ordinal: Int = 0,
    val schemaVersion: Int = 1,
)

sealed interface AdmissionEvent : DomainEvent {
    val meta: AdmissionEventMeta
}

data class AdmissionRegisteredEvt(
    override val meta: AdmissionEventMeta,
    val registeredOn: LocalDate,
    val stage: AdmissionStage,
    val profile: AdmissionProfile,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = "admission:${meta.admissionId}",
    override val occurredAt: Instant = meta.at,
) : AdmissionEvent

data class AdmissionRevisedEvt(
    override val meta: AdmissionEventMeta,
    val profile: AdmissionProfile,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = "admission:${meta.admissionId}",
    override val occurredAt: Instant = meta.at,
) : AdmissionEvent

data class AdmissionStageChangedEvt(
    override val meta: AdmissionEventMeta,
    val from: AdmissionStage,
    val to: AdmissionStage,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = "admission:${meta.admissionId}",
    override val occurredAt: Instant = meta.at,
) : AdmissionEvent

data class AdmissionNoteAddedEvt(
    override val meta: AdmissionEventMeta,
    val noteId: Long,
    val body: String,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = "admission-note:$noteId",
    override val occurredAt: Instant = meta.at,
) : AdmissionEvent

data class AdmissionNoteRevisedEvt(
    override val meta: AdmissionEventMeta,
    val noteId: Long,
    val body: String,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = "admission-note:$noteId",
    override val occurredAt: Instant = meta.at,
) : AdmissionEvent

data class AdmissionEnrolledEvt(
    override val meta: AdmissionEventMeta,
    val studentId: Long,
    val from: AdmissionStage,
    val origin: AdmissionOrigin,
    val createdStudent: Boolean,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = "admission:${meta.admissionId}",
    override val occurredAt: Instant = meta.at,
) : AdmissionEvent
