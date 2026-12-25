package com.kmpc.attendance.infrastructure.persistence

import com.kmpc.attendance.domain.leave.*
import com.kmpc.platform.persistence.jpa.OptAuditedEntity
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.*
import java.time.Instant
import java.time.LocalDate

/** 请假申请持久化；待受理数据由受控测试夹具或既有数据产生。 */
@Entity
@Table(name = "t_leave_application")
@TenantTable(TenantTableScope.TENANT)
class LeaveApplicationEntity : OptAuditedEntity() {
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
    @Column(name = "from_date", nullable = false)
    var fromDate: LocalDate = LocalDate.EPOCH
        private set
    @Column(name = "to_date", nullable = false)
    var toDate: LocalDate = LocalDate.EPOCH
        private set
    @Enumerated(EnumType.STRING)
    @Column(name = "leave_type", length = 32, nullable = false)
    var type: LeaveType = LeaveType.SICK_LEAVE
        private set
    @Column(name = "reason", length = 1000, nullable = false)
    var reason: String = ""
        private set
    @Enumerated(EnumType.STRING)
    @Column(name = "source_type", length = 16, nullable = false)
    var sourceType: LeaveSourceType = LeaveSourceType.APPLICATION
        private set
    @Enumerated(EnumType.STRING)
    @Column(name = "status", length = 24, nullable = false)
    var status: LeaveApplicationStatus = LeaveApplicationStatus.PENDING_REVIEW
        private set
    @Column(name = "decided_at", columnDefinition = "datetime(6)")
    var decidedAt: Instant? = null
        private set
    @Column(name = "decided_by")
    var decidedBy: Long? = null
        private set
    @Column(name = "decision_reason", length = 1000)
    var decisionReason: String? = null
        private set

    fun create(application: LeaveApplication) {
        id = application.id
        tenantId = application.tenantId
        refresh(application)
    }

    fun refresh(application: LeaveApplication) {
        require(id == application.id && tenantId == application.tenantId) { "请假申请实体与聚合标识不一致：entity=$id, aggregate=${application.id}" }
        campusId = application.campusId
        studentId = application.studentId
        fromDate = application.fromDate
        toDate = application.toDate
        type = application.type
        reason = application.reason
        sourceType = application.sourceType
        status = application.status
        decidedAt = application.decidedAt
        decidedBy = application.decidedBy
        decisionReason = application.decisionReason
    }

    fun toAggregate(): LeaveApplication = LeaveApplication.restore(
        id, tenantId, campusId, studentId, fromDate, toDate, type, reason, sourceType, status,
        decidedAt, decidedBy, decisionReason, optVersion.toLong(),
    )
}
