package com.kmpc.orgstructure.application.command

import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationActorMismatchException
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationAudit
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationConfirmationChangedException
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationConfirmationRequiredException
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationPort
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationPreviewRecord
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationPreviewExpiredException
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationPreviewResult
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationReceipt
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicReader
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarRevisionConflictException
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYear
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYearPort
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYearNotDraftException
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYearState
import com.kmpc.orgstructure.domain.event.NationalCalendarYearPublishedEvt
import com.kmpc.orgstructure.domain.event.toPublishedDay
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.platform.outbox.OutboxEventCodec
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.temporal.ChronoUnit
import java.time.Clock
import java.time.Duration
import java.util.Base64

/** 平台年度发布编排。凭证、年度状态、审计与平台事件在同一事务内提交。 */
open class NationalCalendarPublicationService(
    private val years: NationalCalendarYearPort,
    private val publicReader: NationalCalendarPublicReader,
    private val publications: NationalCalendarPublicationPort,
    private val outbox: OutboxRecorder,
    private val clock: Clock,
    private val codec: OutboxEventCodec,
    private val previewLifetime: Duration = DEFAULT_PREVIEW_LIFETIME,
    private val random: SecureRandom = SecureRandom(),
) {

    @Transactional("platformTransactionManager", isolation = Isolation.READ_COMMITTED)
    open fun preview(year: Int, expectedRevision: Long, actorAccountId: Long): NationalCalendarPublicationPreviewResult {
        require(actorAccountId > 0) { "操作者账号必须有效" }
        require(previewLifetime > Duration.ZERO) { "发布预览有效期必须大于零" }

        val current = years.lockYear(year) ?: NationalCalendarYear.unimported(year)
        val now = clock.instant()
        current.requireMaintainable(now)
        if (current.state != NationalCalendarYearState.DRAFT) throw NationalCalendarYearNotDraftException()
        if (current.revision != expectedRevision) {
            throw NationalCalendarRevisionConflictException(current.revision)
        }
        codec.checkNationalPublicationCapacity(current)

        val token = newToken()
        val expiresAt = now.plus(previewLifetime)
        val tokenHash = hashToken(token)
        publications.deleteExpiredPreviews(now)
        publications.createPreview(
            NationalCalendarPublicationPreviewRecord(
                tokenHash = tokenHash,
                year = year,
                actorAccountId = actorAccountId,
                draftRevision = expectedRevision,
                createdAt = now,
                expiresAt = expiresAt,
            ),
        )

        return NationalCalendarPublicationPreviewResult(
            year = year,
            draftRevision = expectedRevision,
            calendar = current.draftPreviewFacts(),
            specialDateCount = current.days.size,
            previewToken = token,
            expiresAt = expiresAt,
        )
    }

    @Transactional("platformTransactionManager", isolation = Isolation.READ_COMMITTED)
    open fun confirm(
        year: Int,
        previewToken: String,
        publishConfirmed: Boolean,
        actorAccountId: Long,
    ): NationalCalendarPublicationReceipt {
        require(actorAccountId > 0) { "操作者账号必须有效" }
        val tokenHash = hashToken(previewToken)
        val current = years.lockYear(year) ?: NationalCalendarYear.unimported(year)
        val record = publications.lockPreview(tokenHash)
        // 截断至微秒与 MySQL datetime(6) 精度对齐，保证首次回执与落库重放的 publishedAt 逐字符一致
        val publishedAt = clock.instant().truncatedTo(ChronoUnit.MICROS)
        current.requireMaintainable(publishedAt)
        val preview = record ?: throw NationalCalendarPublicationPreviewExpiredException()
        verifyActorAndYear(preview, year, actorAccountId)
        if (!publishedAt.isBefore(preview.expiresAt)) throw NationalCalendarPublicationPreviewExpiredException()

        if (preview.isCompleted) {
            if (preview.publishConfirmed != publishConfirmed) {
                throw NationalCalendarPublicationConfirmationChangedException()
            }
            return checkNotNull(preview.receipt())
        }
        if (!publishConfirmed) throw NationalCalendarPublicationConfirmationRequiredException()
        if (current.state != NationalCalendarYearState.DRAFT) throw NationalCalendarYearNotDraftException()
        if (current.revision != preview.draftRevision) {
            throw NationalCalendarRevisionConflictException(current.revision)
        }

        val daysBefore = publicReader.published(year)?.year?.days
        val published = current.publish(preview.draftRevision, publishedAt)
        val receipt = NationalCalendarPublicationReceipt(
            year = year,
            revision = checkNotNull(published.revision),
            publishedAt = publishedAt,
        )
        val event = NationalCalendarYearPublishedEvt(
            year = year,
            revisionBefore = checkNotNull(current.revision),
            revision = receipt.revision,
            publishedAt = publishedAt,
            actorAccountId = actorAccountId,
            days = published.days.map { it.toPublishedDay() },
        )
        codec.checkNationalPublicationCapacity(event)
        years.savePublishedYear(published)
        publications.recordPublicationAudit(
            NationalCalendarPublicationAudit(
                year = year,
                actorAccountId = actorAccountId,
                publishedAt = publishedAt,
                revisionBefore = checkNotNull(current.revision),
                revisionAfter = receipt.revision,
                days = published.days,
                daysBefore = daysBefore,
            ),
        )
        publications.completePreview(tokenHash, publishedAt, publishConfirmed, receipt)
        outbox.record(listOf(event))
        return receipt
    }

    private fun verifyActorAndYear(preview: NationalCalendarPublicationPreviewRecord, year: Int, actorAccountId: Long) {
        if (preview.year != year) throw NationalCalendarPublicationPreviewExpiredException()
        if (preview.actorAccountId != actorAccountId) throw NationalCalendarPublicationActorMismatchException()
    }

    private fun newToken(): String {
        val bytes = ByteArray(TOKEN_BYTE_LENGTH)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun hashToken(token: String): String = MessageDigest.getInstance("SHA-256")
        .digest(token.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte) }

    private companion object {
        val DEFAULT_PREVIEW_LIFETIME: Duration = Duration.ofMinutes(5)
        const val TOKEN_BYTE_LENGTH = 32
    }
}
