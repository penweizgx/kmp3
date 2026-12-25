package com.kmpc.billing.application

import com.kmpc.billing.domain.Period
import com.kmpc.contracts.port.BillingStudent
import java.time.Instant
import java.time.LocalDate

internal data class Account(val cleared: Boolean = false)
internal data class Plan(
    val studentId: Long, val subjectId: Long, val rateId: Long, val startDate: LocalDate, val endDate: LocalDate?,
    val pauses: List<Period>, val agreementCents: Long?, val agreementReason: String?, val active: Boolean = true,
)
internal data class ChannelFact(val channelId: String, val name: String, val amountCents: Long)
internal data class AdmissionSnapshot(val id: Long, val nicknameAtReceipt: String?)

internal data class Document(
    val student: BillingStudent?, val kind: String, val businessDate: LocalDate, val committedAt: Instant,
    val operatorId: Long, val operatorName: String, val amountCents: Long, val receivedCents: Long = 0,
    val refundedCents: Long = 0, val internalCents: Long = 0, val channels: List<ChannelFact> = emptyList(),
    val relatedId: Long? = null, val reason: String? = null, val status: String = "VALID",
    val admission: AdmissionSnapshot? = null,
)
internal data class Line(
    val accountId: Long, val recordId: Long, val kind: String, val amountCents: Long, val subjectId: Long? = null,
    val subjectName: String? = null, val rateId: Long? = null, val rateName: String? = null,
    val suggestedCents: Long = amountCents, val quantity: Int? = null, val originalStartDate: LocalDate? = null,
    val originalEndDate: LocalDate? = null, val startDate: LocalDate? = originalStartDate,
    val endDate: LocalDate? = originalEndDate, val adjustmentReason: String? = null,
    val balanceCents: Long = 0, val externalCents: Long = 0, val deposits: List<DepositAllocation> = emptyList(),
    val sourceId: Long? = null, val month: String? = null, val restoreBalanceCents: Long = 0,
    val restoreDeposits: List<DepositAllocation> = emptyList(), val transferredCents: Long = 0,
    val externalRefundCents: Long = 0, val transferExternalCents: Long = 0,
    val transferBalanceCents: Long = 0, val transferDeposits: List<DepositAllocation> = emptyList(), val retentionStatus: String? = null, val decisionReason: String? = null,
    val requestedBy: Long? = null, val decidedBy: Long? = null, val termId: Long? = null, val termName: String? = null,
    val termStartDate: LocalDate? = null, val termEndDate: LocalDate? = null,
) {
    val period get() = if (startDate != null && endDate != null) Period(startDate, endDate) else null
    val originalPeriod get() =
        if (originalStartDate != null && originalEndDate != null) Period(originalStartDate, originalEndDate) else null

    val depositCents get() = deposits.sumOf { it.amountCents }
}
internal data class Movement(
    val amountCents: Long, val fromKind: String, val fromId: Long?, val toKind: String, val toId: Long?,
    val channelId: String? = null, val sourceMovementId: Long? = null,
)
internal data class Receipt(val commandId: String, val action: String, val entityId: Long, val version: Long, val committedAt: Instant)
internal data class Operation(
    val fingerprint: String, val actorId: Long, val actorName: String, val receipt: Receipt,
    val reason: String?, val before: String?, val after: String?,
)
internal data class MonthReview(
    val suggestedCents: Long, val processedCents: Long, val resolvedCents: Long, val evidence: String,
    val reason: String, val attendanceDays: Int?, val attendedDays: Int?, val leaveDays: Int?,
    val refundableDays: Int?, val lineId: Long?, val resolutionRecordIds: List<Long> = emptyList(),
)
