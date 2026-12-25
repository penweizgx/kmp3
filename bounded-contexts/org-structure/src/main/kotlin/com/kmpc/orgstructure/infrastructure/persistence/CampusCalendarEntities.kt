package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAction
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAudit
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAuditAction
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarDefinition
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarPreviewRecord
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarReceipt
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateState
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateType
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
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate

@Entity
@Table(name = "t_campus_calendar_day")
@TenantTable(TenantTableScope.TENANT)
class CampusCalendarDayEntity : OptAuditedEntity() {
    @Id
    var id: Long = 0
        private set

    @Column(name = "campus_id", nullable = false)
    var campusId: Long = 0
        private set

    @Column(name = "calendar_date", nullable = false)
    var date: LocalDate = LocalDate.EPOCH
        private set

    @Enumerated(EnumType.STRING)
    @Column(name = "day_type", length = 32)
    var type: CalendarDateType? = null
        private set

    @Column(name = "remark", columnDefinition = "text")
    var remark: String? = null
        private set

    @Column(name = "revision", nullable = false)
    var revision: Long = 0
        private set

    fun revise(revision: Long, definition: CampusCalendarDefinition?) {
        check(revision > this.revision)
        this.revision = revision
        type = definition?.type
        remark = definition?.remark
    }

    companion object {
        fun create(id: Long, campusId: Long, date: LocalDate) = CampusCalendarDayEntity().apply {
            this.id = id
            this.campusId = campusId
            this.date = date
        }
    }
}

@Entity
@Table(name = "t_campus_calendar_preview")
@TenantTable(TenantTableScope.TENANT)
class CampusCalendarPreviewEntity : OptAuditedEntity() {
    @Id
    var id: Long = 0
        private set

    @Column(name = "token_hash", length = 64, nullable = false)
    var tokenHash: String = ""
        private set

    @Column(name = "campus_id", nullable = false)
    var campusId: Long = 0
        private set

    @Column(name = "actor_id", nullable = false)
    var actorId: Long = 0
        private set

    @Column(name = "expires_at", columnDefinition = "datetime(6)", nullable = false)
    var expiresAt: Instant = Instant.EPOCH
        private set

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "preview_data", columnDefinition = "json", nullable = false)
    var payload: Map<String, List<String>> = emptyMap()
        private set

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "receipt_data", columnDefinition = "json")
    var receipt: Map<String, String>? = null
        private set

    fun complete(receipt: CampusCalendarReceipt, confirmationFingerprint: String) {
        check(this.receipt == null)
        val fields = mutableMapOf(
            "changedCount" to receipt.changedCount.toString(),
            "skippedCount" to receipt.skippedCount.toString(),
            "effectiveChangedCount" to receipt.effectiveChangedCount.toString(),
            "fingerprint" to confirmationFingerprint,
        )
        receipt.batchId?.let { fields["batchId"] = it.toString() }
        this.receipt = fields
    }

    fun toRecord(): CampusCalendarPreviewRecord {
        fun values(key: String): List<String> = payload[key].orEmpty()
        fun revisions(key: String): Map<String, Long> =
            values(key).chunked(2).associate { (index, revision) -> index to revision.toLong() }
        return CampusCalendarPreviewRecord(
            tokenHash = tokenHash,
            campusId = campusId,
            actorId = actorId,
            expiresAt = expiresAt,
            action = CampusCalendarAction.valueOf(values("action").single()),
            replacement = values("replacement").takeIf { it.isNotEmpty() }?.let {
                CampusCalendarDefinition(CalendarDateType.valueOf(it[0]), it.getOrNull(1))
            },
            candidates = values("candidates").map(LocalDate::parse),
            selectedDates = values("selected").map(LocalDate::parse),
            effectiveStates = payload["states"]?.mapTo(mutableSetOf(), CalendarDateState::valueOf),
            weekdays = payload["weekdays"]?.mapTo(mutableSetOf(), DayOfWeek::valueOf),
            revisions = revisions("revisions").mapKeys { LocalDate.parse(it.key) },
            nationalRevisions = revisions("national").mapKeys { it.key.toInt() },
            historicalDates = values("historical").map(LocalDate::parse),
            receipt = receipt?.let {
                CampusCalendarReceipt(
                    it["batchId"]?.toLong(),
                    it.getValue("changedCount").toInt(),
                    it.getValue("skippedCount").toInt(),
                    it.getValue("effectiveChangedCount").toInt(),
                )
            },
            confirmationFingerprint = receipt?.get("fingerprint"),
        )
    }

    companion object {
        fun create(id: Long, record: CampusCalendarPreviewRecord) = CampusCalendarPreviewEntity().apply {
            this.id = id
            tokenHash = record.tokenHash
            campusId = record.campusId
            actorId = record.actorId
            expiresAt = record.expiresAt
            payload = buildMap {
                put("action", listOf(record.action.name))
                record.replacement?.let {
                    put("replacement", listOfNotNull(it.type.name, it.remark))
                }
                put("candidates", record.candidates.map(LocalDate::toString))
                put("selected", record.selectedDates.map(LocalDate::toString))
                record.effectiveStates?.let { put("states", it.map(CalendarDateState::name)) }
                record.weekdays?.let { put("weekdays", it.map(DayOfWeek::name)) }
                put("revisions", record.revisions.flatMap { (date, revision) -> listOf(date.toString(), revision.toString()) })
                put("national", record.nationalRevisions.flatMap { (year, revision) -> listOf(year.toString(), revision.toString()) })
                put("historical", record.historicalDates.map(LocalDate::toString))
            }
        }
    }
}

@Entity
@Table(name = "t_campus_calendar_audit")
@TenantTable(TenantTableScope.TENANT)
class CampusCalendarAuditEntity {
    @Id
    var id: Long = 0
        private set

    @Column(name = "campus_id", nullable = false)
    var campusId: Long = 0
        private set

    @Column(name = "campus_name", length = 100, nullable = false)
    var campusName: String = ""
        private set

    @Column(name = "calendar_date", nullable = false)
    var date: LocalDate = LocalDate.EPOCH
        private set

    @Column(name = "batch_id", nullable = false)
    var batchId: Long = 0
        private set

    @Column(name = "actor_id", nullable = false)
    var actorId: Long = 0
        private set

    @Column(name = "occurred_at", columnDefinition = "datetime(6)", nullable = false)
    var occurredAt: Instant = Instant.EPOCH
        private set

    @Enumerated(EnumType.STRING)
    @Column(name = "action", length = 16, nullable = false)
    var action: CampusCalendarAuditAction = CampusCalendarAuditAction.CREATE
        private set

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "definition_before", columnDefinition = "json")
    var before: Map<String, String>? = null
        private set

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "definition_after", columnDefinition = "json")
    var after: Map<String, String>? = null
        private set

    @Column(name = "operation_reason", columnDefinition = "text")
    var operationReason: String? = null
        private set

    fun toDomain() = CampusCalendarAudit(
        id, campusId, campusName, date, batchId, actorId, occurredAt, action,
        before?.toDefinition(), after?.toDefinition(), operationReason,
    )

    companion object {
        fun create(entry: CampusCalendarAudit) = CampusCalendarAuditEntity().apply {
            id = entry.id
            campusId = entry.campusId
            campusName = entry.campusName
            date = entry.date
            batchId = entry.batchId
            actorId = entry.actorId
            occurredAt = entry.occurredAt
            action = entry.action
            before = entry.before?.toValues()
            after = entry.after?.toValues()
            operationReason = entry.operationReason
        }

        private fun Map<String, String>.toDefinition() =
            CampusCalendarDefinition(CalendarDateType.valueOf(getValue("type")), get("remark"))

        private fun CampusCalendarDefinition.toValues() = buildMap {
            put("type", type.name)
            remark?.let { put("remark", it) }
        }
    }
}
