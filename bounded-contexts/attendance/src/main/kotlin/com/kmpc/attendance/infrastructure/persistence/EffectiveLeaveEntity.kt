package com.kmpc.attendance.infrastructure.persistence

import com.kmpc.attendance.domain.leave.*
import com.kmpc.platform.persistence.jpa.OptAuditedEntity
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.*
import java.time.LocalDate

/** 有效请假记录；状态迁移只由聚合方法驱动，覆盖单独落表以支持逐日唯一约束。 */
@Entity
@Table(name = "t_effective_leave")
@TenantTable(TenantTableScope.TENANT)
class EffectiveLeaveEntity : OptAuditedEntity() {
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
    @Enumerated(EnumType.STRING)
    @Column(name = "leave_type", length = 32, nullable = false)
    var type: LeaveType = LeaveType.SICK_LEAVE
        private set
    @Enumerated(EnumType.STRING)
    @Column(name = "source_type", length = 16, nullable = false)
    var sourceType: LeaveSourceType = LeaveSourceType.DIRECT
        private set
    @Column(name = "source_application_id")
    var sourceApplicationId: Long? = null
        private set
    @Column(name = "parent_record_id")
    var parentRecordId: Long? = null
        private set
    @Column(name = "from_date", nullable = false)
    var fromDate: LocalDate = LocalDate.EPOCH
        private set
    @Column(name = "to_date", nullable = false)
    var toDate: LocalDate = LocalDate.EPOCH
        private set
    @Enumerated(EnumType.STRING)
    @Column(name = "status", length = 16, nullable = false)
    var status: EffectiveLeaveStatus = EffectiveLeaveStatus.ACTIVE
        private set
    @Column(name = "ended_on")
    var endedOn: LocalDate? = null
        private set

    fun create(record: EffectiveLeave) {
        id = record.id
        tenantId = record.tenantId
        refresh(record)
    }

    fun refresh(record: EffectiveLeave) {
        require(id == record.id && tenantId == record.tenantId) { "有效请假实体与聚合标识不一致：entity=$id, aggregate=${record.id}" }
        campusId = record.campusId
        studentId = record.studentId
        type = record.type
        sourceType = record.sourceType
        sourceApplicationId = record.sourceApplicationId
        parentRecordId = record.parentRecordId
        fromDate = record.fromDate
        toDate = record.toDate
        status = record.status
        endedOn = record.endedOn
    }

    fun toAggregate(coverages: List<EffectiveLeaveCoverage>): EffectiveLeave = EffectiveLeave.restore(
        id, tenantId, campusId, studentId, type, sourceType, sourceApplicationId, parentRecordId,
        fromDate, toDate, coverages, status, endedOn, optVersion.toLong(),
    )
}

/** 请假覆盖日：只物化应考勤日；唯一键防止同一学生同日出现两条有效覆盖。 */
@Entity
@Table(name = "t_effective_leave_coverage")
@TenantTable(TenantTableScope.TENANT)
class EffectiveLeaveCoverageEntity {
    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0
        private set
    @Column(name = "tenant_id", nullable = false)
    var tenantId: Long = 0
        private set
    @Column(name = "record_id", nullable = false)
    var recordId: Long = 0
        private set
    @Column(name = "campus_id", nullable = false)
    var campusId: Long = 0
        private set
    @Column(name = "student_id", nullable = false)
    var studentId: Long = 0
        private set
    @Column(name = "coverage_date", nullable = false)
    var coverageDate: LocalDate = LocalDate.EPOCH
        private set

    fun create(id: Long, record: EffectiveLeave, coverage: EffectiveLeaveCoverage) {
        this.id = id
        tenantId = record.tenantId
        recordId = record.id
        campusId = record.campusId
        studentId = record.studentId
        coverageDate = coverage.date
    }
}
