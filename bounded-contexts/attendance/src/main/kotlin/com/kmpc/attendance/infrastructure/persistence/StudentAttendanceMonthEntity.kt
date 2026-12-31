package com.kmpc.attendance.infrastructure.persistence

import com.kmpc.platform.persistence.jpa.OptAuditedEntity
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.*
import java.time.YearMonth

/** 同校区学生自然月共享真实归档锁；D4 将沿用此根而不另建平行锁。 */
@Entity
@Table(name = "t_attendance_student_month")
@TenantTable(TenantTableScope.TENANT)
class StudentAttendanceMonthEntity : OptAuditedEntity() {
    @Id @Column(name = "id", nullable = false)
    var id: Long = 0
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
    @Column(name = "locked", nullable = false)
    var locked: Boolean = false
        private set
    @Column(name = "archive_version")
    var archiveVersion: Long? = null
        private set
    @Column(name = "last_archive_version", nullable = false)
    var lastArchiveVersion: Long = 0
        private set

    fun create(id: Long, campusId: Long, studentId: Long, month: YearMonth) {
        this.id = id
        this.campusId = campusId
        this.studentId = studentId
        this.month = month.toString()
        this.lastArchiveVersion = 0
    }

    fun lockArchive(version: Long) {
        require(version > 0 && !locked)
        archiveVersion = version
        if (version > lastArchiveVersion) lastArchiveVersion = version
        locked = true
    }

    fun lockNextArchive(): Long {
        check(!locked) { "学生月份已归档锁定" }
        val next = lastArchiveVersion + 1
        lastArchiveVersion = next
        archiveVersion = next
        locked = true
        return next
    }

    fun unlock() {
        check(locked) { "学生月份当前未锁定" }
        locked = false
        archiveVersion = null
    }
}
