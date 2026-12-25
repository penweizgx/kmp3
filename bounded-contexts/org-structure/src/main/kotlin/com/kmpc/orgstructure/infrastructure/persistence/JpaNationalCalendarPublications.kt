package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationAudit
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationPort
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationPreviewRecord
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationReceipt
import com.kmpc.platform.domain.id.IdGenerator
import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType
import java.time.Instant

class JpaNationalCalendarPublications(
    private val entityManager: EntityManager,
    private val ids: IdGenerator,
) : NationalCalendarPublicationPort {

    override fun deleteExpiredPreviews(now: Instant) {
        entityManager.createQuery(
            "delete from NationalCalendarPublicationPreviewEntity p where p.expiresAt <= :now",
        ).setParameter("now", now).executeUpdate()
    }

    override fun createPreview(preview: NationalCalendarPublicationPreviewRecord) {
        entityManager.persist(NationalCalendarPublicationPreviewEntity.create(ids.nextId(), preview))
    }

    override fun lockPreview(tokenHash: String): NationalCalendarPublicationPreviewRecord? =
        previewQuery(tokenHash).setLockMode(LockModeType.PESSIMISTIC_WRITE).resultList.firstOrNull()?.toDomain()

    override fun completePreview(
        tokenHash: String,
        completedAt: Instant,
        publishConfirmed: Boolean,
        receipt: NationalCalendarPublicationReceipt,
    ) {
        val entity = checkNotNull(previewQuery(tokenHash).resultList.firstOrNull()) { "国家日历发布凭证不存在" }
        entity.complete(completedAt, publishConfirmed, receipt.revision, receipt.publishedAt)
    }

    override fun recordPublicationAudit(audit: NationalCalendarPublicationAudit) {
        entityManager.persist(NationalCalendarPublicationAuditEntity.create(ids.nextId(), audit))
    }

    private fun previewQuery(tokenHash: String) = entityManager.createQuery(
        "select p from NationalCalendarPublicationPreviewEntity p where p.tokenHash = :tokenHash",
        NationalCalendarPublicationPreviewEntity::class.java,
    ).setParameter("tokenHash", tokenHash)
}
