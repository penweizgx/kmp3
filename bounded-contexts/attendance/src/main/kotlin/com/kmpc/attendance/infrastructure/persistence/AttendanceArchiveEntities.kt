package com.kmpc.attendance.infrastructure.persistence

import com.kmpc.attendance.application.archive.AttendanceSnapshotPayload
import com.kmpc.attendance.domain.archive.UnlockRequestStatus
import com.kmpc.platform.persistence.jpa.OptAuditedEntity
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant
import java.time.YearMonth
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes

/** 学生月归档不可变快照（`(student_month_id, archive_version)` 唯一）。 */
@Entity
@Table(name = "t_attendance_student_month_snapshot")
@TenantTable(TenantTableScope.TENANT)
class StudentMonthSnapshotEntity {
    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0
        private set

    @Column(name = "tenant_id", nullable = false)
    var tenantId: Long = 0
        private set

    @Column(name = "campus_id", nullable = false)
    var campusId: Long = 0
        private set

    @Column(name = "student_id", nullable = false)
    var studentId: Long = 0
        private set

    @Column(name = "attendance_month", nullable = false, length = 7)
    var month: String = ""
        private set

    @Column(name = "student_month_id", nullable = false)
    var studentMonthId: Long = 0
        private set

    @Column(name = "archive_version", nullable = false)
    var archiveVersion: Long = 0
        private set

    @Column(name = "archived_by", nullable = false)
    var archivedBy: Long = 0
        private set

    @Column(name = "archived_by_name", length = 100)
    var archivedByName: String? = null
        private set

    @Column(name = "archived_at", nullable = false)
    var archivedAt: Instant = Instant.EPOCH
        private set

    @Column(name = "calendar_digest", nullable = false, length = 64)
    var calendarDigest: String = ""
        private set

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "snapshot_payload", nullable = false, columnDefinition = "json")
    var snapshotPayload: AttendanceSnapshotPayload? = null
        private set

    fun create(
        id: Long,
        tenantId: Long,
        campusId: Long,
        studentId: Long,
        month: YearMonth,
        studentMonthId: Long,
        archiveVersion: Long,
        archivedBy: Long,
        archivedByName: String?,
        archivedAt: Instant,
        calendarDigest: String,
        payload: AttendanceSnapshotPayload,
    ) {
        this.id = id
        this.tenantId = tenantId
        this.campusId = campusId
        this.studentId = studentId
        this.month = month.toString()
        this.studentMonthId = studentMonthId
        this.archiveVersion = archiveVersion
        this.archivedBy = archivedBy
        this.archivedByName = archivedByName
        this.archivedAt = archivedAt
        this.calendarDigest = calendarDigest
        this.snapshotPayload = payload
    }
}

/** 学生月归档撤销申请（`active_pending_key` 唯一键保证同学生月仅一条待审）。 */
@Entity
@Table(name = "t_attendance_unlock_request")
@TenantTable(TenantTableScope.TENANT)
class StudentMonthUnlockRequestEntity : OptAuditedEntity() {
    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0
        private set

    @Column(name = "tenant_id", nullable = false)
    var tenantId: Long = 0
        private set

    @Column(name = "campus_id", nullable = false)
    var campusId: Long = 0
        private set

    @Column(name = "student_id", nullable = false)
    var studentId: Long = 0
        private set

    @Column(name = "attendance_month", nullable = false, length = 7)
    var month: String = ""
        private set

    @Column(name = "student_month_id", nullable = false)
    var studentMonthId: Long = 0
        private set

    @Column(name = "target_archive_version", nullable = false)
    var targetArchiveVersion: Long = 0
        private set

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 24)
    var status: UnlockRequestStatus = UnlockRequestStatus.PENDING_REVIEW
        private set

    @Column(name = "reason", nullable = false, length = 1000)
    var reason: String = ""
        private set

    @Column(name = "requested_by", nullable = false)
    var requestedBy: Long = 0
        private set

    @Column(name = "requested_by_name", length = 100)
    var requestedByName: String? = null
        private set

    @Column(name = "requested_at", nullable = false)
    var requestedAt: Instant = Instant.EPOCH
        private set

    @Column(name = "decided_by")
    var decidedBy: Long? = null
        private set

    @Column(name = "decided_by_name", length = 100)
    var decidedByName: String? = null
        private set

    @Column(name = "decided_at")
    var decidedAt: Instant? = null
        private set

    @Column(name = "decision_reason", length = 1000)
    var decisionReason: String? = null
        private set

    @Column(name = "active_pending_key", length = 128)
    var activePendingKey: String? = null
        private set

    fun create(
        id: Long,
        tenantId: Long,
        campusId: Long,
        studentId: Long,
        month: YearMonth,
        studentMonthId: Long,
        targetArchiveVersion: Long,
        reason: String,
        requestedBy: Long,
        requestedByName: String?,
        requestedAt: Instant,
    ) {
        this.id = id
        this.tenantId = tenantId
        this.campusId = campusId
        this.studentId = studentId
        this.month = month.toString()
        this.studentMonthId = studentMonthId
        this.targetArchiveVersion = targetArchiveVersion
        this.status = UnlockRequestStatus.PENDING_REVIEW
        this.reason = reason
        this.requestedBy = requestedBy
        this.requestedByName = requestedByName
        this.requestedAt = requestedAt
        this.activePendingKey = pendingKey(campusId, studentId, month)
    }

    fun approve(actorId: Long, actorName: String?, at: Instant, reason: String?) {
        check(status == UnlockRequestStatus.PENDING_REVIEW) { "只有待审批撤销申请可以批准" }
        status = UnlockRequestStatus.APPROVED
        decidedBy = actorId
        decidedByName = actorName
        decidedAt = at
        decisionReason = reason
        activePendingKey = null
    }

    fun reject(actorId: Long, actorName: String?, at: Instant, reason: String) {
        check(status == UnlockRequestStatus.PENDING_REVIEW) { "只有待审批撤销申请可以驳回" }
        status = UnlockRequestStatus.REJECTED
        decidedBy = actorId
        decidedByName = actorName
        decidedAt = at
        decisionReason = reason
        activePendingKey = null
    }

    companion object {
        fun pendingKey(campusId: Long, studentId: Long, month: YearMonth): String =
            "$campusId:$studentId:$month"
    }
}
