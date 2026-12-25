package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateType
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarDraftRow
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationAudit
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicationPreviewRecord
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYear
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYearState
import com.kmpc.platform.persistence.jpa.OptAuditedEntity
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant
import java.time.LocalDate

@Entity
@Table(name = "p_national_calendar_year")
@TenantTable(TenantTableScope.PLATFORM)
class NationalCalendarYearEntity : OptAuditedEntity() {
    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0
        private set

    @Enumerated(EnumType.STRING)
    @Column(name = "year_state", nullable = false, length = 16)
    var state: NationalCalendarYearState = NationalCalendarYearState.DRAFT
        private set

    @Column(name = "revision", nullable = false)
    var revision: Long = 0
        private set

    @Column(name = "published_revision")
    var publishedRevision: Long? = null
        private set

    @Column(name = "published_at", columnDefinition = "datetime(6)")
    var publishedAt: Instant? = null
        private set

    fun update(year: NationalCalendarYear) {
        require(id == 0L || id == year.year.toLong())
        id = year.year.toLong()
        state = year.state
        revision = checkNotNull(year.revision)
        publishedRevision = year.publishedRevision
        publishedAt = year.publishedAt
    }

    fun toDomain(rows: List<NationalCalendarDraftRow>): NationalCalendarYear =
        NationalCalendarYear.restore(id.toInt(), state, revision, rows, publishedRevision, publishedAt)
}

enum class NationalCalendarDefinitionLayer { DRAFT, PUBLISHED }

@Entity
@Table(name = "p_national_calendar_day")
@TenantTable(TenantTableScope.PLATFORM)
class NationalCalendarDayEntity {
    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0
        private set

    @Column(name = "calendar_year_id", nullable = false)
    var calendarYearId: Long = 0
        private set

    @Enumerated(EnumType.STRING)
    @Column(name = "definition_layer", nullable = false, length = 16)
    var layer: NationalCalendarDefinitionLayer = NationalCalendarDefinitionLayer.DRAFT
        private set

    @Column(name = "calendar_date", nullable = false)
    var calendarDate: LocalDate = LocalDate.EPOCH
        private set

    @Enumerated(EnumType.STRING)
    @Column(name = "day_type", nullable = false, length = 32)
    var type: CalendarDateType = CalendarDateType.NATIONAL_HOLIDAY
        private set

    @Column(name = "holiday_name", nullable = false, columnDefinition = "text")
    var holidayName: String = ""
        private set

    fun toDomain(): NationalCalendarDraftRow = NationalCalendarDraftRow(calendarDate, type, holidayName)

    companion object {
        fun create(id: Long, yearId: Long, layer: NationalCalendarDefinitionLayer, row: NationalCalendarDraftRow) = NationalCalendarDayEntity().apply {
            this.id = id
            calendarYearId = yearId
            this.layer = layer
            calendarDate = row.date
            type = row.type
            holidayName = checkNotNull(row.holidayName)
        }
    }
}

@Entity
@Table(name = "p_national_calendar_draft_audit")
@TenantTable(TenantTableScope.PLATFORM)
class NationalCalendarDraftAuditEntity {
    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0
        private set

    @Column(name = "calendar_year_id", nullable = false)
    var calendarYearId: Long = 0
        private set

    @Column(name = "actor_account_id", nullable = false)
    var actorAccountId: Long = 0
        private set

    @Column(name = "imported_at", nullable = false, columnDefinition = "datetime(6)")
    var importedAt: Instant = Instant.EPOCH
        private set

    @Column(name = "revision_before")
    var revisionBefore: Long? = null
        private set

    @Column(name = "revision_after", nullable = false)
    var revisionAfter: Long = 0
        private set

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "days_before", columnDefinition = "json")
    var daysBefore: List<Map<String, String>>? = null
        private set

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "days_after", nullable = false, columnDefinition = "json")
    var daysAfter: List<Map<String, String>> = emptyList()
        private set

    companion object {
        fun create(
            id: Long,
            previous: NationalCalendarYear,
            replacement: NationalCalendarYear,
            actorAccountId: Long,
            importedAt: Instant,
        ) = NationalCalendarDraftAuditEntity().apply {
            this.id = id
            calendarYearId = replacement.year.toLong()
            this.actorAccountId = actorAccountId
            this.importedAt = importedAt
            revisionBefore = previous.revision
            revisionAfter = checkNotNull(replacement.revision)
            daysBefore = previous.takeIf { it.revision != null }?.days?.map { it.toAuditDay() }
            daysAfter = replacement.days.map { it.toAuditDay() }
        }

    }
}

@Entity
@Table(name = "p_national_calendar_publication_preview")
@TenantTable(TenantTableScope.PLATFORM)
class NationalCalendarPublicationPreviewEntity : OptAuditedEntity() {
    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0
        private set

    @Column(name = "preview_token_hash", nullable = false, length = 64)
    var tokenHash: String = ""
        private set

    @Column(name = "calendar_year_id", nullable = false)
    var calendarYearId: Long = 0
        private set

    @Column(name = "actor_account_id", nullable = false)
    var actorAccountId: Long = 0
        private set

    @Column(name = "draft_revision", nullable = false)
    var draftRevision: Long = 0
        private set

    @Column(name = "created_at", nullable = false, columnDefinition = "datetime(6)")
    var createdAt: Instant = Instant.EPOCH
        private set

    @Column(name = "expires_at", nullable = false, columnDefinition = "datetime(6)")
    var expiresAt: Instant = Instant.EPOCH
        private set

    @Column(name = "completed_at", columnDefinition = "datetime(6)")
    var completedAt: Instant? = null
        private set

    @Column(name = "publish_confirmed")
    var publishConfirmed: Boolean? = null
        private set

    @Column(name = "receipt_revision")
    var receiptRevision: Long? = null
        private set

    @Column(name = "receipt_published_at", columnDefinition = "datetime(6)")
    var receiptPublishedAt: Instant? = null
        private set

    fun complete(
        completedAt: Instant,
        publishConfirmed: Boolean,
        receiptRevision: Long,
        receiptPublishedAt: Instant,
    ) {
        check(this.completedAt == null) { "国家日历发布凭证已完成" }
        this.completedAt = completedAt
        this.publishConfirmed = publishConfirmed
        this.receiptRevision = receiptRevision
        this.receiptPublishedAt = receiptPublishedAt
    }

    fun toDomain(): NationalCalendarPublicationPreviewRecord = NationalCalendarPublicationPreviewRecord(
        tokenHash = tokenHash,
        year = calendarYearId.toInt(),
        actorAccountId = actorAccountId,
        draftRevision = draftRevision,
        createdAt = createdAt,
        expiresAt = expiresAt,
        completedAt = completedAt,
        publishConfirmed = publishConfirmed,
        receiptRevision = receiptRevision,
        receiptPublishedAt = receiptPublishedAt,
    )

    companion object {
        fun create(id: Long, preview: NationalCalendarPublicationPreviewRecord) =
            NationalCalendarPublicationPreviewEntity().apply {
                this.id = id
                tokenHash = preview.tokenHash
                calendarYearId = preview.year.toLong()
                actorAccountId = preview.actorAccountId
                draftRevision = preview.draftRevision
                createdAt = preview.createdAt
                expiresAt = preview.expiresAt
            }
    }
}

@Entity
@Table(name = "p_national_calendar_publication_audit")
@TenantTable(TenantTableScope.PLATFORM)
class NationalCalendarPublicationAuditEntity {
    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0
        private set

    @Column(name = "calendar_year_id", nullable = false)
    var calendarYearId: Long = 0
        private set

    @Column(name = "actor_account_id", nullable = false)
    var actorAccountId: Long = 0
        private set

    @Column(name = "published_at", nullable = false, columnDefinition = "datetime(6)")
    var publishedAt: Instant = Instant.EPOCH
        private set

    @Column(name = "revision_before", nullable = false)
    var revisionBefore: Long = 0
        private set

    @Column(name = "revision_after", nullable = false)
    var revisionAfter: Long = 0
        private set

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "days_before", columnDefinition = "json")
    var daysBefore: List<Map<String, String>>? = null
        private set

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "days_snapshot", nullable = false, columnDefinition = "json")
    var daysSnapshot: List<Map<String, String>> = emptyList()
        private set

    companion object {
        fun create(id: Long, audit: NationalCalendarPublicationAudit) =
            NationalCalendarPublicationAuditEntity().apply {
                this.id = id
                calendarYearId = audit.year.toLong()
                actorAccountId = audit.actorAccountId
                publishedAt = audit.publishedAt
                revisionBefore = audit.revisionBefore
                revisionAfter = audit.revisionAfter
                daysBefore = audit.daysBefore?.map { it.toAuditDay() }
                daysSnapshot = audit.days.map { it.toAuditDay() }
            }
    }
}

private fun NationalCalendarDraftRow.toAuditDay(): Map<String, String> =
    mapOf("date" to date.toString(), "type" to type.name, "holidayName" to checkNotNull(holidayName))
