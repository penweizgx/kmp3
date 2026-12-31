package com.kmpc.attendance.infrastructure.persistence

import com.kmpc.attendance.application.report.ClassReportPayload
import com.kmpc.attendance.domain.report.ClassReportTriggerType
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

/** 班级月度考勤归档报表根（`(campus_id, clazz_id, attendance_month)` 唯一）。 */
@Entity
@Table(name = "t_attendance_class_report")
@TenantTable(TenantTableScope.TENANT)
class ClassAttendanceReportEntity : OptAuditedEntity() {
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

    @Column(name = "clazz_id", nullable = false)
    var clazzId: Long = 0
        private set

    @Column(name = "attendance_month", nullable = false, length = 7)
    var month: String = ""
        private set

    @Column(name = "latest_version", nullable = false)
    var latestVersion: Long = 0
        private set

    @Column(name = "stale_flagged", nullable = false)
    var staleFlagged: Boolean = false
        private set

    @Column(name = "last_term_id")
    var lastTermId: Long? = null
        private set

    @Column(name = "last_grade_level", length = 64)
    var lastGradeLevel: String? = null
        private set

    @Column(name = "last_published_at")
    var lastPublishedAt: Instant? = null
        private set

    @Column(name = "last_source_digest", length = 64)
    var lastSourceDigest: String? = null
        private set

    fun create(id: Long, tenantId: Long, campusId: Long, clazzId: Long, month: YearMonth) {
        this.id = id
        this.tenantId = tenantId
        this.campusId = campusId
        this.clazzId = clazzId
        this.month = month.toString()
        this.latestVersion = 0
        this.staleFlagged = false
    }

    fun recordPublished(
        version: Long,
        termId: Long?,
        gradeLevel: String?,
        publishedAt: Instant,
        sourceDigest: String,
    ) {
        this.latestVersion = version
        this.staleFlagged = false
        this.lastTermId = termId
        this.lastGradeLevel = gradeLevel
        this.lastPublishedAt = publishedAt
        this.lastSourceDigest = sourceDigest
    }

    fun markStale() {
        this.staleFlagged = true
    }
}

/** 班级月度考勤归档报表不可变版本（冻结完整打印矩阵）。 */
@Entity
@Table(name = "t_attendance_class_report_version")
@TenantTable(TenantTableScope.TENANT)
class ClassAttendanceReportVersionEntity {
    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0
        private set

    @Column(name = "tenant_id", nullable = false)
    var tenantId: Long = 0
        private set

    @Column(name = "report_id", nullable = false)
    var reportId: Long = 0
        private set

    @Column(name = "campus_id", nullable = false)
    var campusId: Long = 0
        private set

    @Column(name = "clazz_id", nullable = false)
    var clazzId: Long = 0
        private set

    @Column(name = "attendance_month", nullable = false, length = 7)
    var month: String = ""
        private set

    @Column(name = "report_version", nullable = false)
    var reportVersion: Long = 0
        private set

    @Enumerated(EnumType.STRING)
    @Column(name = "trigger_type", nullable = false, length = 24)
    var triggerType: ClassReportTriggerType = ClassReportTriggerType.MANUAL
        private set

    @Column(name = "generated_by", nullable = false)
    var generatedBy: Long = 0
        private set

    @Column(name = "generated_by_name", length = 100)
    var generatedByName: String? = null
        private set

    @Column(name = "generated_at", nullable = false)
    var generatedAt: Instant = Instant.EPOCH
        private set

    @Column(name = "campus_name", nullable = false, length = 100)
    var campusName: String = ""
        private set

    @Column(name = "clazz_display_name", nullable = false, length = 120)
    var clazzDisplayName: String = ""
        private set

    @Column(name = "term_id")
    var termId: Long? = null
        private set

    @Column(name = "term_name", length = 100)
    var termName: String? = null
        private set

    @Column(name = "grade_level", length = 64)
    var gradeLevel: String? = null
        private set

    @Column(name = "calendar_digest", nullable = false, length = 64)
    var calendarDigest: String = ""
        private set

    @Column(name = "source_digest", nullable = false, length = 64)
    var sourceDigest: String = ""
        private set

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "payload", nullable = false, columnDefinition = "json")
    var payload: ClassReportPayload? = null
        private set

    fun create(
        id: Long,
        tenantId: Long,
        reportId: Long,
        campusId: Long,
        clazzId: Long,
        month: YearMonth,
        reportVersion: Long,
        triggerType: ClassReportTriggerType,
        generatedBy: Long,
        generatedByName: String?,
        generatedAt: Instant,
        campusName: String,
        clazzDisplayName: String,
        termId: Long?,
        termName: String?,
        gradeLevel: String?,
        calendarDigest: String,
        sourceDigest: String,
        payload: ClassReportPayload,
    ) {
        this.id = id
        this.tenantId = tenantId
        this.reportId = reportId
        this.campusId = campusId
        this.clazzId = clazzId
        this.month = month.toString()
        this.reportVersion = reportVersion
        this.triggerType = triggerType
        this.generatedBy = generatedBy
        this.generatedByName = generatedByName
        this.generatedAt = generatedAt
        this.campusName = campusName
        this.clazzDisplayName = clazzDisplayName
        this.termId = termId
        this.termName = termName
        this.gradeLevel = gradeLevel
        this.calendarDigest = calendarDigest
        this.sourceDigest = sourceDigest
        this.payload = payload
    }
}

/** 班级月度报表定时首跑幂等记账。 */
@Entity
@Table(name = "t_attendance_report_schedule_run")
@TenantTable(TenantTableScope.TENANT)
class ClassReportScheduleRunEntity {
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

    @Column(name = "clazz_id", nullable = false)
    var clazzId: Long = 0
        private set

    @Column(name = "attendance_month", nullable = false, length = 7)
    var month: String = ""
        private set

    @Column(name = "status", nullable = false, length = 24)
    var status: String = "RUNNING"
        private set

    @Column(name = "report_version")
    var reportVersion: Long? = null
        private set

    @Column(name = "detail", length = 500)
    var detail: String? = null
        private set

    @Column(name = "attempted_at", nullable = false)
    var attemptedAt: Instant = Instant.EPOCH
        private set

    @Column(name = "finished_at")
    var finishedAt: Instant? = null
        private set

    fun create(id: Long, tenantId: Long, campusId: Long, clazzId: Long, month: YearMonth, at: Instant) {
        this.id = id
        this.tenantId = tenantId
        this.campusId = campusId
        this.clazzId = clazzId
        this.month = month.toString()
        this.status = "RUNNING"
        this.attemptedAt = at
    }

    fun finish(status: String, reportVersion: Long?, detail: String?, at: Instant) {
        this.status = status
        this.reportVersion = reportVersion
        this.detail = detail?.take(500)
        this.finishedAt = at
    }
}
