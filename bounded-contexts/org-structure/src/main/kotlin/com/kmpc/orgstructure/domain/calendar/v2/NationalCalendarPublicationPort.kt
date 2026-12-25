package com.kmpc.orgstructure.domain.calendar.v2

import java.time.Instant

data class NationalCalendarPublicationPreviewRecord(
    val tokenHash: String,
    val year: Int,
    val actorAccountId: Long,
    val draftRevision: Long,
    val createdAt: Instant,
    val expiresAt: Instant,
    val completedAt: Instant? = null,
    val publishConfirmed: Boolean? = null,
    val receiptRevision: Long? = null,
    val receiptPublishedAt: Instant? = null,
) {
    val isCompleted: Boolean
        get() = completedAt != null && publishConfirmed != null && receiptRevision != null && receiptPublishedAt != null

    fun receipt(): NationalCalendarPublicationReceipt? =
        if (isCompleted) {
            NationalCalendarPublicationReceipt(year, receiptRevision!!, receiptPublishedAt!!)
        } else {
            null
        }
}

data class NationalCalendarPublicationAudit(
    val year: Int,
    val actorAccountId: Long,
    val publishedAt: Instant,
    val revisionBefore: Long,
    val revisionAfter: Long,
    val days: List<NationalCalendarDraftRow>,
    val daysBefore: List<NationalCalendarDraftRow>?,
)

data class NationalCalendarPublicationReceipt(
    val year: Int,
    val revision: Long,
    val publishedAt: Instant,
)

data class NationalCalendarPublicationPreviewResult(
    val year: Int,
    val draftRevision: Long,
    val calendar: List<CalendarDateFact>,
    val specialDateCount: Int,
    val previewToken: String,
    val expiresAt: Instant,
)

class NationalCalendarYearNotDraftException : RuntimeException("仅待发布年度可生成发布预览或确认发布")

class NationalCalendarPublicationPreviewExpiredException : RuntimeException("国家日历发布预览已失效")

class NationalCalendarPublicationActorMismatchException : RuntimeException("发布预览仅可由原操作者确认")

class NationalCalendarPublicationConfirmationRequiredException : RuntimeException("发布前必须显式确认")

class NationalCalendarPublicationConfirmationChangedException : RuntimeException("发布确认内容与原请求不一致")

interface NationalCalendarPublicationPort {
    fun deleteExpiredPreviews(now: Instant)

    fun createPreview(preview: NationalCalendarPublicationPreviewRecord)

    /** 在调用者的年度事务内锁定凭证，保证同一凭证只发布一次。 */
    fun lockPreview(tokenHash: String): NationalCalendarPublicationPreviewRecord?

    fun completePreview(
        tokenHash: String,
        completedAt: Instant,
        publishConfirmed: Boolean,
        receipt: NationalCalendarPublicationReceipt,
    )

    fun recordPublicationAudit(audit: NationalCalendarPublicationAudit)
}
