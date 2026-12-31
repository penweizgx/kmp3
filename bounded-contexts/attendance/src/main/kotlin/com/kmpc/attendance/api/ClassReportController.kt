package com.kmpc.attendance.api

import com.kmpc.attendance.application.report.*
import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import java.time.YearMonth
import java.time.format.DateTimeParseException
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/api/attendance")
open class ClassReportController(
    private val reports: ClassAttendanceReportService,
) {
    @GetMapping("/class-reports")
    @PreAuthorize("hasAuthority('attendance:report:read')")
    open fun list(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @RequestParam campusId: Long,
        @RequestParam(required = false) clazzId: Long?,
        @RequestParam(required = false) month: String?,
        @RequestParam(required = false) gradeLevel: String?,
        @RequestParam(required = false) termId: Long?,
        @RequestParam(defaultValue = "1") page: Int,
        @RequestParam(defaultValue = "20") size: Int,
    ): ApiResponse<ClassReportPageView> = ApiResponse.ok(
        reports.listReports(principal, campusId, clazzId, month?.let(::parseMonth), gradeLevel, termId, page, size),
    )

    @GetMapping("/clazzes/{clazzId}/months/{month}/report")
    @PreAuthorize("hasAuthority('attendance:report:read')")
    open fun get(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @PathVariable clazzId: Long,
        @PathVariable month: String,
        @RequestParam campusId: Long,
    ): ApiResponse<ClassReportDetailView> =
        ApiResponse.ok(reports.getReport(principal, campusId, clazzId, parseMonth(month)))

    @PostMapping("/clazzes/{clazzId}/months/{month}/report/generate")
    @PreAuthorize("hasAuthority('attendance:report:generate')")
    open fun generate(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @PathVariable clazzId: Long,
        @PathVariable month: String,
        @RequestBody body: GenerateClassReportRequest,
    ): ApiResponse<ClassReportDetailView> =
        ApiResponse.ok(reports.generateReport(principal, clazzId, parseMonth(month), body))

    private fun parseMonth(raw: String): YearMonth =
        try { YearMonth.parse(raw) } catch (_: DateTimeParseException) { throw BizException(ErrorCode.PARAM_INVALID) }
}
