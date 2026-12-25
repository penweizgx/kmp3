package com.kmpc.billing.application

import com.kmpc.billing.domain.Period
import java.time.LocalDate

data class Channel(val id: String, val name: String, val active: Boolean = true)
data class Payment(val channelId: String, val amountCents: Long)
data class Settings(
    val channels: List<Channel> = listOf(Channel("CASH", "现金"), Channel("WECHAT", "微信"),
        Channel("ALIPAY", "支付宝"), Channel("BANK_TRANSFER", "银行转账")),
    val renewalNoticeDays: Int = 7,
    val depositsEnabled: Boolean = true,
    val balanceReminder: Boolean = true,
    val depositNoticeDays: Int = 30,
    val partialMonthMode: String = "MANUAL",
    val commandId: String? = null,
    val expectedVersion: Long? = null,
    val confirmed: Boolean = false,
)
data class SubjectInput(
    val name: String,
    val kind: String,
    val collectionTiming: String? = null,
    val attendanceLinked: Boolean = false,
    val leavePolicy: String? = null,
    val leaveThresholdDays: Int? = null,
    val refundMode: String? = null,
    val dailyRefundCents: Long? = null,
    val postChargeMode: String? = null,
    val dailyChargeCents: Long? = null,
    val active: Boolean = true,
    val commandId: String? = null,
    val id: Long? = null,
    val expectedVersion: Long? = null,
    val confirmed: Boolean = false,
)
data class RateInput(
    val subjectId: Long,
    val name: String,
    val amountCents: Long,
    val unit: String,
    val dailyRefundCents: Long? = null,
    val active: Boolean = true,
    val commandId: String? = null,
    val id: Long? = null,
    val expectedVersion: Long? = null,
    val confirmed: Boolean = false,
)
data class PlanInput(
    val studentIds: List<Long>,
    val subjectId: Long,
    val rateId: Long,
    val planId: Long? = null,
    val startDate: LocalDate? = null,
    val endDate: LocalDate? = null,
    val pauses: List<Period> = emptyList(),
    val agreementCents: Long? = null,
    val agreementReason: String? = null,
    val mode: String = "MISSING_ONLY",
    val agreementMode: String = "KEEP",
    val commandId: String? = null,
    val previewToken: String? = null,
)
data class DepositAllocation(val depositId: Long, val amountCents: Long)
data class ChargeLineInput(
    val rateId: Long,
    val startDate: LocalDate? = null,
    val endDate: LocalDate? = null,
    val quantity: Int? = null,
    val amountCents: Long? = null,
    val adjustmentReason: String? = null,
    val balanceCents: Long = 0,
    val deposits: List<DepositAllocation> = emptyList(),
    val partialMonthMode: String? = null,
    val reviewMonth: String? = null,
    val termId: Long? = null,
)
data class ChargeInput(
    val studentId: Long,
    val lines: List<ChargeLineInput>,
    val channels: List<Payment> = emptyList(),
    val confirmOverpayment: Boolean = false,
    val overpaymentSubjectId: Long? = null,
    val confirmGap: Boolean = false,
    val confirmSimilar: Boolean = false,
    val commandId: String? = null,
    val previewToken: String? = null,
    val confirmed: Boolean = false,
)
data class ChargeBatch(val items: List<ChargeInput>)
data class ConfirmInput(val commandId: String, val expectedVersion: Long, val confirmed: Boolean)
data class SupplementInput(
    val commandId: String, val expectedVersion: Long, val amountCents: Long, val channels: List<Payment>,
    val reason: String, val confirmed: Boolean,
)
data class CoverageInput(
    val commandId: String, val expectedVersion: Long, val endDate: LocalDate, val reason: String, val confirmed: Boolean,
)
data class DepositInput(
    val commandId: String, val studentId: Long? = null, val amountCents: Long, val channels: List<Payment>,
    val reason: String, val confirmed: Boolean, val admissionId: Long? = null, val admissionVersion: Long? = null,
)
data class RetentionInput(
    val commandId: String, val expectedVersion: Long, val amountCents: Long, val reason: String, val confirmed: Boolean,
)
data class RetentionDecision(
    val commandId: String, val expectedVersion: Long, val approved: Boolean, val reason: String, val confirmed: Boolean,
)
data class DispositionInput(
    val source: String, val sourceId: Long, val kind: String, val amountCents: Long, val month: String? = null,
    val depositRestores: List<DepositAllocation>? = null, val channelId: String? = null, val refundDate: LocalDate? = null,
    val reason: String? = null, val newEndDate: LocalDate? = null, val subjectId: Long? = null,
    val commandId: String? = null, val previewToken: String? = null, val confirmed: Boolean = false,
)
data class MonthInput(
    val studentId: Long, val subjectId: Long, val amountCents: Long, val reason: String, val evidence: String,
    val attendanceDays: Int? = null, val attendedDays: Int? = null, val leaveDays: Int? = null,
    val refundableDays: Int? = null, val lineId: Long? = null, val disposition: DispositionInput? = null,
    val commandId: String? = null, val previewToken: String? = null, val confirmed: Boolean = false,
)
data class ReconciliationInput(
    val commandId: String, val studentId: Long, val subjectId: Long, val expectedVersion: Long, val amountCents: Long,
    val reason: String, val evidence: String, val recordId: Long? = null, val confirmed: Boolean,
)
data class RecordFilters(
    val from: LocalDate? = null, val to: LocalDate? = null, val studentId: Long? = null, val keyword: String? = null,
    val clazzId: Long? = null, val subjectId: Long? = null, val channelId: String? = null, val operatorId: Long? = null,
    val status: String? = null, val admissionId: Long? = null,
)
