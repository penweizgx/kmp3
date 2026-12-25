package com.kmpc.attendance.application.leave

import com.kmpc.attendance.domain.leave.*
import java.time.LocalDate

/** 请假申请读模型行（应用层端口返回，避免应用层依赖持久化实体）。 */
data class LeaveApplicationRow(
    val applicationId: Long, val tenantId: Long, val campusId: Long, val studentId: Long,
    val fromDate: LocalDate, val toDate: LocalDate, val type: LeaveType, val reason: String,
    val sourceType: LeaveSourceType, val status: LeaveApplicationStatus,
    val decidedAt: String?, val decidedBy: Long?, val decisionReason: String?, val version: Long,
)
data class EffectiveLeaveRow(
    val recordId: Long, val tenantId: Long, val campusId: Long, val studentId: Long, val type: LeaveType,
    val status: EffectiveLeaveStatus, val fromDate: LocalDate, val toDate: LocalDate,
    val sourceType: LeaveSourceType, val sourceApplicationId: Long?, val parentRecordId: Long?,
    val endedOn: LocalDate?, val version: Long,
)
data class LeaveQueryFilter(
    val tenantId: Long, val campusId: Long, val studentId: Long?,
    val from: LocalDate?, val to: LocalDate?, val page: Int, val size: Int,
)

/** 请假独立查询端口；只做读取，不承载业务规则。 */
interface LeaveQueryPort {
    fun applications(
        filter: LeaveQueryFilter,
        status: LeaveApplicationStatus?,
    ): Pair<List<LeaveApplicationRow>, Long>

    fun application(tenantId: Long, campusId: Long, applicationId: Long): LeaveApplicationRow?

    fun effectiveLeaves(
        filter: LeaveQueryFilter,
        type: LeaveType?,
        status: EffectiveLeaveStatus?,
    ): Pair<List<EffectiveLeaveRow>, Long>

    fun effectiveLeave(tenantId: Long, campusId: Long, recordId: Long): EffectiveLeaveRow?

    fun coveredDates(recordIds: Collection<Long>): Map<Long, List<LocalDate>>
}
