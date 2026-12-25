package com.kmpc.attendance.application.leave

import com.kmpc.attendance.application.query.AttendanceAccessGuard
import com.kmpc.attendance.application.query.AttendancePermissions
import com.kmpc.attendance.domain.leave.*
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import java.time.LocalDate
import java.time.YearMonth
import org.springframework.transaction.annotation.Transactional

data class LeaveTypeView(val code: String, val displayName: String, val enabled: Boolean, val isSuspension: Boolean)
data class LeaveApplicationView(
    val applicationId: Long, val campusId: Long, val studentId: Long,
    val fromDate: LocalDate, val toDate: LocalDate, val type: LeaveType, val reason: String,
    val status: LeaveApplicationStatus, val decidedAt: String?, val decidedBy: Long?, val decisionReason: String?, val version: Long,
)
data class EffectiveLeaveView(
    val recordId: Long, val campusId: Long, val studentId: Long, val type: LeaveType,
    val status: EffectiveLeaveStatus, val fromDate: LocalDate, val toDate: LocalDate,
    val sourceType: LeaveSourceType, val sourceApplicationId: Long?, val parentRecordId: Long?,
    val coveredDates: List<LocalDate>, val endedOn: LocalDate?, val version: Long,
)
data class LeavePage<T>(val items: List<T>, val page: Int, val size: Int, val total: Long, val totalPages: Int)

/**
 * 请假只读查询：动作码通过后按学生对象范围复核，与 D2 的读路径同口径。
 * 查询走 [LeaveQueryPort]，不依赖持久化实体。
 */
@Transactional("tenantTransactionManager", readOnly = true)
open class LeaveQueryService(
    private val access: AttendanceAccessGuard,
    private val port: LeaveQueryPort,
) {

    open fun leaveTypes(): List<LeaveTypeView> = LeaveType.entries.map {
        LeaveTypeView(it.name, it.displayName, enabled = true, isSuspension = it.suspension)
    }

    /** 类型是全局预设，但读取仍需通过动作码与校区范围资格。 */
    open fun requireTypeAccess(principal: AccountPrincipal, campusId: Long) {
        access.requireOperation(principal, campusId, AttendancePermissions.LEAVE_READ)
    }

    open fun applications(
        principal: AccountPrincipal, campusId: Long, studentId: Long?, status: LeaveApplicationStatus?,
        from: LocalDate?, to: LocalDate?, page: Int, size: Int,
    ): LeavePage<LeaveApplicationView> {
        validate(page, size)
        access.requireOperation(principal, campusId, AttendancePermissions.LEAVE_READ)
        requireStudent(principal, campusId, studentId, from, to)
        val filter = LeaveQueryFilter(principal.tenantId!!, campusId, studentId, from, to, page, size)
        val (rows, total) = port.applications(filter, status)
        return page(rows.map(::view), total, page, size)
    }

    open fun application(principal: AccountPrincipal, campusId: Long, applicationId: Long): LeaveApplicationView {
        access.requireOperation(principal, campusId, AttendancePermissions.LEAVE_READ)
        val row = port.application(principal.tenantId!!, campusId, applicationId)
            ?: throw BizException(ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND)
        access.requireStudentObject(principal, campusId, row.studentId, AttendancePermissions.LEAVE_READ, YearMonth.from(row.fromDate))
        return view(row)
    }

    open fun effectiveLeaves(
        principal: AccountPrincipal, campusId: Long, studentId: Long?, type: LeaveType?, status: EffectiveLeaveStatus?,
        from: LocalDate?, to: LocalDate?, page: Int, size: Int,
    ): LeavePage<EffectiveLeaveView> {
        validate(page, size)
        access.requireOperation(principal, campusId, AttendancePermissions.LEAVE_READ)
        requireStudent(principal, campusId, studentId, from, to)
        val filter = LeaveQueryFilter(principal.tenantId!!, campusId, studentId, from, to, page, size)
        val (rows, total) = port.effectiveLeaves(filter, type, status)
        val dates = port.coveredDates(rows.map { it.recordId })
        return page(rows.map { view(it, dates[it.recordId].orEmpty()) }, total, page, size)
    }

    open fun effectiveLeave(principal: AccountPrincipal, campusId: Long, recordId: Long): EffectiveLeaveView {
        access.requireOperation(principal, campusId, AttendancePermissions.LEAVE_READ)
        val row = port.effectiveLeave(principal.tenantId!!, campusId, recordId)
            ?: throw BizException(ErrorCode.ATTENDANCE_OBJECT_NOT_FOUND)
        access.requireStudentObject(principal, campusId, row.studentId, AttendancePermissions.LEAVE_READ, YearMonth.from(row.fromDate))
        return view(row, port.coveredDates(listOf(recordId))[recordId].orEmpty())
    }

    private fun requireStudent(principal: AccountPrincipal, campusId: Long, studentId: Long?, from: LocalDate?, to: LocalDate?) {
        if (studentId == null) return
        access.requireStudentObject(principal, campusId, studentId, AttendancePermissions.LEAVE_READ,
            YearMonth.from(from ?: to ?: LocalDate.now()))
    }

    private fun validate(page: Int, size: Int) {
        if (page < 1 || size !in 1..200) throw BizException(ErrorCode.PARAM_INVALID)
    }

    private fun <T> page(items: List<T>, total: Long, page: Int, size: Int) =
        LeavePage(items, page, size, total, if (total == 0L) 0 else ((total + size - 1) / size).toInt())

    private fun view(row: LeaveApplicationRow) = LeaveApplicationView(
        row.applicationId, row.campusId, row.studentId, row.fromDate, row.toDate, row.type, row.reason,
        row.status, row.decidedAt, row.decidedBy, row.decisionReason, row.version,
    )

    private fun view(row: EffectiveLeaveRow, dates: List<LocalDate>) = EffectiveLeaveView(
        row.recordId, row.campusId, row.studentId, row.type, row.status, row.fromDate, row.toDate,
        row.sourceType, row.sourceApplicationId, row.parentRecordId, dates, row.endedOn, row.version,
    )
}
