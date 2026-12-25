package com.kmpc.attendance.api

import com.kmpc.attendance.application.command.*
import com.kmpc.attendance.application.query.*
import com.kmpc.attendance.domain.recognition.DayAttendanceAction
import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeParseException
import java.util.UUID
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*

data class AttendanceChangeBody(
    val campusId: Long, val studentId: Long, val action: DayAttendanceAction, val expectedVersion: Long? = null,
    val remark: String? = null, val reason: String? = null, val commandId: UUID,
) {
    fun request() = ChangeAttendanceRequest(studentId, action, expectedVersion, remark, reason, commandId)
}
data class AttendanceBatchChangeBody(val campusId: Long, val items: List<ChangeAttendanceRequest>)

@RestController
@RequestMapping("/api/attendance")
open class AttendanceDayController(private val queries: AttendanceQueryService, private val commands: DayAttendanceCommandService) {
    @GetMapping("/today-overview")
    @PreAuthorize("hasAuthority('attendance:scope:read') and hasAuthority('attendance:day:read')")
    open fun todayOverview(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @RequestParam(required = false) campusId: Long?,
    ): ApiResponse<AttendanceTodayOverview> = ApiResponse.ok(queries.todayOverview(principal, campusId))

    @GetMapping("/clazzes/{clazzId}/daily-roster")
    @PreAuthorize("hasAuthority('attendance:day:read')")
    open fun daily(
        @AuthenticationPrincipal principal: AccountPrincipal, @PathVariable clazzId: Long, @RequestParam campusId: Long,
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) date: LocalDate,
    ): ApiResponse<AttendanceDailyRosterView> = ApiResponse.ok(queries.daily(principal, campusId, clazzId, date))

    @GetMapping("/students/{studentId}/months/{month}")
    @PreAuthorize("hasAuthority('attendance:student:read')")
    open fun studentMonth(
        @AuthenticationPrincipal principal: AccountPrincipal, @PathVariable studentId: Long, @PathVariable month: String,
        @RequestParam campusId: Long, @RequestParam(required = false) clazzId: Long?,
        @RequestParam(required = false) archiveVersion: Long?,
    ): ApiResponse<AttendanceStudentMonthView> {
        val parsed = try { YearMonth.parse(month) } catch (failure: DateTimeParseException) { throw BizException(ErrorCode.PARAM_INVALID) }
        return ApiResponse.ok(queries.studentMonth(principal, campusId, studentId, parsed, clazzId, archiveVersion))
    }

    @GetMapping("/students/{studentId}/attendance-history")
    @PreAuthorize("hasAuthority('attendance:audit:read')")
    open fun history(
        @AuthenticationPrincipal principal: AccountPrincipal, @PathVariable studentId: Long, @RequestParam campusId: Long,
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) fromDate: LocalDate,
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) toDate: LocalDate,
        @RequestParam(required = false) clazzId: Long?, @RequestParam(defaultValue = "1") page: Int,
        @RequestParam(defaultValue = "20") size: Int,
    ): ApiResponse<AttendanceHistoryPage> = ApiResponse.ok(queries.history(principal, campusId, studentId, fromDate, toDate, clazzId, page, size))

    @PostMapping("/clazzes/{clazzId}/days/{date}/recognitions/change")
    @PreAuthorize("hasAuthority('attendance:day:manage')")
    open fun change(
        @AuthenticationPrincipal principal: AccountPrincipal, @PathVariable clazzId: Long,
        @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) date: LocalDate,
        @RequestBody body: AttendanceChangeBody,
    ): ApiResponse<ChangeAttendanceReceipt> = ApiResponse.ok(commands.change(principal, body.campusId, clazzId, date, body.request()))

    @PostMapping("/clazzes/{clazzId}/days/{date}/recognitions/batch-change")
    @PreAuthorize("hasAuthority('attendance:day:batch-manage')")
    open fun batch(
        @AuthenticationPrincipal principal: AccountPrincipal, @PathVariable clazzId: Long,
        @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) date: LocalDate,
        @RequestBody body: AttendanceBatchChangeBody,
    ): ApiResponse<AttendanceBatchResult> = ApiResponse.ok(commands.batch(principal, body.campusId, clazzId, date, body.items))
}
