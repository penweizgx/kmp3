package com.kmpc.contracts.port

import java.time.LocalDate

/**
 * 考勤使用的学籍历史查询端口，由 enrollment 提供。
 *
 * 查询窗口为闭区间。结果包含与窗口有交集的历史主班归属，与应考勤日、学生当前状态无关。
 * 调用方负责授权；涉及考勤写入或调班守卫时，须另行做事务内的当前读和并发控制。
 */
interface AttendanceEnrollmentQueryPort {

    fun primaryMembershipsForClazz(
        clazzId: Long,
        from: LocalDate,
        to: LocalDate,
    ): List<AttendancePrimaryMembership>

    fun primaryMembershipsForStudent(
        studentId: Long,
        from: LocalDate,
        to: LocalDate,
    ): List<AttendancePrimaryMembership>

    /** 已离校的学籍仍存在，可以查阅历史。 */
    fun studentExists(studentId: Long): Boolean

    /** 查询班级在闭区间内的主班学籍变动事件（含非考勤日），供班月矩阵展示。 */
    fun enrollmentEventsForClazz(
        clazzId: Long,
        from: LocalDate,
        to: LocalDate,
    ): List<AttendanceEnrollmentEvent> = emptyList()
}

enum class AttendanceEnrollmentEventType {
    ENROLLED,
    LEFT_SCHOOL,
    TRANSFERRED_IN,
    TRANSFERRED_OUT,
    REMOVED,
}

data class AttendanceEnrollmentEvent(
    val studentId: Long,
    val clazzId: Long,
    val membershipId: Long,
    val date: LocalDate,
    val type: AttendanceEnrollmentEventType,
)

data class AttendancePrimaryMembership(
    val membershipId: Long,
    val studentId: Long,
    val studentName: String?,
    val clazzId: Long,
    val campusId: Long,
    val membershipFrom: LocalDate,
    val membershipTo: LocalDate?,
    /** 归属、班级在读期及查询窗口相交后的闭区间。 */
    val effectiveFrom: LocalDate,
    val effectiveTo: LocalDate,
)
