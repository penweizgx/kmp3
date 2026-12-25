package com.kmpc.attendance.api

import com.kmpc.attendance.application.leave.*
import com.kmpc.attendance.application.query.AttendanceAccessGuard
import com.kmpc.attendance.domain.leave.EffectiveLeaveStatus
import com.kmpc.attendance.domain.leave.LeaveApplicationStatus
import com.kmpc.attendance.domain.leave.LeaveType
import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import java.time.LocalDate
import java.time.format.DateTimeParseException
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*

data class DecideLeaveBody(val campusId: Long, val expectedVersion: Long, val reason: String? = null, val commandId: java.util.UUID)
data class RegisterLeaveBody(
    val campusId: Long, val studentId: Long, val fromDate: LocalDate, val toDate: LocalDate,
    val type: String, val reason: String, val commandId: java.util.UUID,
)
data class AdjustLeaveBody(
    val campusId: Long, val expectedVersion: Long, val reason: String,
    val fromDate: LocalDate, val toDate: LocalDate, val commandId: java.util.UUID,
)
data class EndLeaveBody(
    val campusId: Long, val expectedVersion: Long, val reason: String, val returnDate: LocalDate, val commandId: java.util.UUID,
)
data class SplitLeaveBody(
    val campusId: Long, val expectedVersion: Long, val reason: String, val splitDate: LocalDate, val commandId: java.util.UUID,
)
data class VoidLeaveBody(val campusId: Long, val expectedVersion: Long, val reason: String, val commandId: java.util.UUID)

/** D3 请假端点：类型/申请/有效记录的只读查询，以及批准、驳回、直接登记三个写入。 */
@RestController
@RequestMapping("/api/attendance")
open class LeaveController(
    private val queries: LeaveQueryService,
    private val commands: com.kmpc.attendance.application.leave.LeaveCommandService,
) {

    @GetMapping("/leave-types")
    @PreAuthorize("hasAuthority('attendance:leave:read')")
    open fun types(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @RequestParam campusId: Long,
    ): ApiResponse<List<LeaveTypeView>> {
        queries.requireTypeAccess(principal, campusId)
        return ApiResponse.ok(queries.leaveTypes())
    }

    @GetMapping("/leave-applications")
    @PreAuthorize("hasAuthority('attendance:leave:read')")
    open fun applications(
        @AuthenticationPrincipal principal: AccountPrincipal, @RequestParam campusId: Long,
        @RequestParam(required = false) studentId: Long?, @RequestParam(required = false) status: String?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) fromDate: LocalDate?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) toDate: LocalDate?,
        @RequestParam(defaultValue = "1") page: Int, @RequestParam(defaultValue = "20") size: Int,
    ): ApiResponse<LeavePage<LeaveApplicationView>> = ApiResponse.ok(
        queries.applications(principal, campusId, studentId, applicationStatus(status), fromDate, toDate, page, size),
    )

    @GetMapping("/leave-applications/{applicationId}")
    @PreAuthorize("hasAuthority('attendance:leave:read')")
    open fun application(
        @AuthenticationPrincipal principal: AccountPrincipal, @PathVariable applicationId: Long, @RequestParam campusId: Long,
    ): ApiResponse<LeaveApplicationView> = ApiResponse.ok(queries.application(principal, campusId, applicationId))

    @GetMapping("/effective-leaves")
    @PreAuthorize("hasAuthority('attendance:leave:read')")
    open fun effectiveLeaves(
        @AuthenticationPrincipal principal: AccountPrincipal, @RequestParam campusId: Long,
        @RequestParam(required = false) studentId: Long?, @RequestParam(required = false) type: String?,
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) fromDate: LocalDate?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) toDate: LocalDate?,
        @RequestParam(defaultValue = "1") page: Int, @RequestParam(defaultValue = "20") size: Int,
    ): ApiResponse<LeavePage<EffectiveLeaveView>> = ApiResponse.ok(
        queries.effectiveLeaves(principal, campusId, studentId, leaveType(type), effectiveStatus(status), fromDate, toDate, page, size),
    )

    @GetMapping("/effective-leaves/{recordId}")
    @PreAuthorize("hasAuthority('attendance:leave:read')")
    open fun effectiveLeave(
        @AuthenticationPrincipal principal: AccountPrincipal, @PathVariable recordId: Long, @RequestParam campusId: Long,
    ): ApiResponse<EffectiveLeaveView> = ApiResponse.ok(queries.effectiveLeave(principal, campusId, recordId))

    @PostMapping("/leave-applications/{applicationId}/approve")
    @PreAuthorize("hasAuthority('attendance:leave:decide')")
    open fun approve(
        @AuthenticationPrincipal principal: AccountPrincipal, @PathVariable applicationId: Long,
        @RequestBody body: DecideLeaveBody,
    ): ApiResponse<LeaveWriteReceipt> = ApiResponse.ok(
        commands.approve(principal, applicationId, DecideLeaveRequest(body.campusId, body.expectedVersion, body.reason, body.commandId)),
    )

    @PostMapping("/leave-applications/{applicationId}/reject")
    @PreAuthorize("hasAuthority('attendance:leave:decide')")
    open fun reject(
        @AuthenticationPrincipal principal: AccountPrincipal, @PathVariable applicationId: Long,
        @RequestBody body: DecideLeaveBody,
    ): ApiResponse<LeaveWriteReceipt> {
        if (body.reason.isNullOrBlank()) throw BizException(ErrorCode.PARAM_INVALID, "驳回原因不能为空")
        return ApiResponse.ok(
            commands.reject(principal, applicationId, DecideLeaveRequest(body.campusId, body.expectedVersion, body.reason, body.commandId)),
        )
    }

    @PostMapping("/effective-leaves/register")
    @PreAuthorize("hasAuthority('attendance:leave:manage')")
    open fun register(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @RequestBody body: RegisterLeaveBody,
    ): ApiResponse<LeaveWriteReceipt> {
        val type = LeaveType.of(body.type) ?: throw BizException(ErrorCode.PARAM_INVALID)
        if (body.reason.isBlank()) throw BizException(ErrorCode.PARAM_INVALID, "登记原因不能为空")
        return ApiResponse.ok(
            commands.register(principal, RegisterLeaveRequest(
                body.campusId, body.studentId, body.fromDate, body.toDate, type, body.reason, body.commandId,
            )),
        )
    }

    @PostMapping("/effective-leaves/{recordId}/adjust")
    @PreAuthorize("hasAuthority('attendance:leave:manage')")
    open fun adjust(
        @AuthenticationPrincipal principal: AccountPrincipal, @PathVariable recordId: Long,
        @RequestBody body: AdjustLeaveBody,
    ): ApiResponse<LeaveWriteReceipt> {
        if (body.reason.isBlank()) throw BizException(ErrorCode.PARAM_INVALID, "调整原因不能为空")
        return ApiResponse.ok(commands.adjust(principal, recordId, AdjustLeaveRequest(
            body.campusId, body.expectedVersion, body.reason, body.fromDate, body.toDate, body.commandId,
        )))
    }

    @PostMapping("/effective-leaves/{recordId}/end")
    @PreAuthorize("hasAuthority('attendance:leave:manage')")
    open fun end(
        @AuthenticationPrincipal principal: AccountPrincipal, @PathVariable recordId: Long,
        @RequestBody body: EndLeaveBody,
    ): ApiResponse<LeaveWriteReceipt> {
        if (body.reason.isBlank()) throw BizException(ErrorCode.PARAM_INVALID, "销假原因不能为空")
        return ApiResponse.ok(commands.end(principal, recordId, EndLeaveRequest(
            body.campusId, body.expectedVersion, body.reason, body.returnDate, body.commandId,
        )))
    }

    @PostMapping("/effective-leaves/{recordId}/split")
    @PreAuthorize("hasAuthority('attendance:leave:manage')")
    open fun split(
        @AuthenticationPrincipal principal: AccountPrincipal, @PathVariable recordId: Long,
        @RequestBody body: SplitLeaveBody,
    ): ApiResponse<LeaveWriteReceipt> {
        if (body.reason.isBlank()) throw BizException(ErrorCode.PARAM_INVALID, "拆分原因不能为空")
        return ApiResponse.ok(commands.split(principal, recordId, SplitLeaveRequest(
            body.campusId, body.expectedVersion, body.reason, body.splitDate, body.commandId,
        )))
    }

    @PostMapping("/effective-leaves/{recordId}/void")
    @PreAuthorize("hasAuthority('attendance:leave:manage')")
    open fun void(
        @AuthenticationPrincipal principal: AccountPrincipal, @PathVariable recordId: Long,
        @RequestBody body: VoidLeaveBody,
    ): ApiResponse<LeaveWriteReceipt> {
        if (body.reason.isBlank()) throw BizException(ErrorCode.PARAM_INVALID, "作废原因不能为空")
        return ApiResponse.ok(commands.void(principal, recordId, VoidLeaveRequest(
            body.campusId, body.expectedVersion, body.reason, body.commandId,
        )))
    }

    private fun applicationStatus(value: String?): LeaveApplicationStatus? =
        value?.let { runCatching { LeaveApplicationStatus.valueOf(it) }.getOrNull() ?: throw BizException(ErrorCode.PARAM_INVALID) }

    private fun effectiveStatus(value: String?): EffectiveLeaveStatus? =
        value?.let { runCatching { EffectiveLeaveStatus.valueOf(it) }.getOrNull() ?: throw BizException(ErrorCode.PARAM_INVALID) }

    private fun leaveType(value: String?): LeaveType? =
        value?.let { LeaveType.of(it) ?: throw BizException(ErrorCode.PARAM_INVALID) }
}
