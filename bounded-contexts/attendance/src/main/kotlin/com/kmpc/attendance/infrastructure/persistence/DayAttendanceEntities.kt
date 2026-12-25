package com.kmpc.attendance.infrastructure.persistence

import com.kmpc.attendance.application.command.DayAttendanceWriteReceipt
import com.kmpc.attendance.domain.recognition.*
import com.kmpc.platform.persistence.jpa.OptAuditedEntity
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.*
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes

@Entity
@Table(name = "t_attendance_day")
@TenantTable(TenantTableScope.TENANT)
class DayAttendanceEntity : OptAuditedEntity() {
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
    @Column(name = "attendance_date", nullable = false)
    var attendanceDate: LocalDate = LocalDate.EPOCH
        private set
    @Column(name = "clazz_id", nullable = false)
    var clazzId: Long = 0
        private set
    @Column(name = "membership_id", nullable = false)
    var membershipId: Long = 0
        private set
    @Enumerated(EnumType.STRING)
    @Column(name = "result", length = 16)
    var result: DayAttendanceResult? = null
        private set
    @Column(name = "remark", length = 1000)
    var remark: String? = null
        private set
    @Column(name = "leave_record_id")
    var leaveRecordId: Long? = null
        private set
    @Column(name = "leave_application_id")
    var leaveApplicationId: Long? = null
        private set
    @Column(name = "event_id", nullable = false)
    var lastEventId: UUID = UUID(0, 0)
        private set

    fun create(day: DayAttendance, eventId: UUID) {
        id = day.id
        tenantId = day.tenantId
        campusId = day.key.campusId
        studentId = day.key.studentId
        attendanceDate = day.key.date
        refresh(day, eventId)
    }

    fun refresh(day: DayAttendance, eventId: UUID) {
        require(id == day.id && tenantId == day.tenantId)
        require(campusId == day.key.campusId && studentId == day.key.studentId && attendanceDate == day.key.date)
        clazzId = day.attribution.clazzId
        membershipId = day.attribution.membershipId
        result = day.current?.result
        remark = day.current?.remark
        leaveRecordId = day.current?.leave?.recordId
        leaveApplicationId = day.current?.leave?.applicationId
        lastEventId = eventId
    }

    fun toAggregate(): DayAttendance = DayAttendance.restore(
        id, tenantId, DayAttendanceKey(campusId, studentId, attendanceDate),
        DayAttendanceAttribution(clazzId, membershipId),
        result?.let { DayAttendanceFact(it, remark, leaveRecordId?.let { leave -> DayAttendanceLeaveRef(leave, leaveApplicationId) }) },
        optVersion.toLong(),
    )
}

/** 审计只追加，完整前后值独立于发件箱保留周期。 */
@Entity
@Table(name = "t_attendance_day_audit")
@TenantTable(TenantTableScope.TENANT)
class DayAttendanceAuditEntity {
    @Id
    @Column(name = "id", nullable = false)
    var id: UUID = UUID(0, 0)
        private set
    @Column(name = "tenant_id", nullable = false)
    var tenantId: Long = 0
        private set
    @Column(name = "attendance_id", nullable = false)
    var attendanceId: Long = 0
        private set
    @Column(name = "campus_id", nullable = false)
    var campusId: Long = 0
        private set
    @Column(name = "student_id", nullable = false)
    var studentId: Long = 0
        private set
    @Column(name = "attendance_date", nullable = false)
    var attendanceDate: LocalDate = LocalDate.EPOCH
        private set
    @Column(name = "saved_version", nullable = false)
    var savedVersion: Long = 0
        private set
    @Column(name = "occurred_at", nullable = false, columnDefinition = "datetime(6)")
    var occurredAt: Instant = Instant.EPOCH
        private set
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "event_payload", nullable = false, columnDefinition = "json")
    var eventPayload: DayAttendanceChangedEvt? = null
        private set

    fun create(event: DayAttendanceChangedEvt, version: Long) {
        id = event.eventId
        tenantId = event.tenantId
        attendanceId = event.attendanceId
        campusId = event.key.campusId
        studentId = event.key.studentId
        attendanceDate = event.key.date
        savedVersion = version
        occurredAt = event.occurredAt
        eventPayload = event
    }
}

/** 成功回执只追加，失败事务不会留下占用命令 ID 的记录。 */
@Entity
@Table(name = "t_attendance_command")
@TenantTable(TenantTableScope.TENANT)
class AttendanceCommandEntity {
    @Id
    @Column(name = "id", nullable = false)
    var id: UUID = UUID(0, 0)
        private set
    @Column(name = "tenant_id", nullable = false)
    var tenantId: Long = 0
        private set
    @Column(name = "input_fingerprint", nullable = false, length = 64)
    var inputFingerprint: String = ""
        private set
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "receipt", nullable = false, columnDefinition = "json")
    var receipt: DayAttendanceWriteReceipt? = null
        private set

    fun create(commandId: UUID, tenantId: Long, fingerprint: String, receipt: DayAttendanceWriteReceipt) {
        id = commandId
        this.tenantId = tenantId
        inputFingerprint = fingerprint
        this.receipt = receipt
    }
}
