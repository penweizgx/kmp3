package com.kmpc.attendance.api

import com.kmpc.attendance.application.archive.*
import com.kmpc.attendance.domain.archive.UnlockRequestStatus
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
open class AttendanceMonthController(
    private val queries: AttendanceMonthQueryService,
    private val commands: AttendanceArchiveCommandService,
) {
    @GetMapping("/clazzes/{clazzId}/months/{month}/matrix")
    @PreAuthorize("hasAuthority('attendance:month:read')")
    open fun matrix(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @PathVariable clazzId: Long,
        @PathVariable month: String,
        @RequestParam campusId: Long,
    ): ApiResponse<ClassMonthMatrixView> =
        ApiResponse.ok(queries.classMonthMatrix(principal, campusId, clazzId, parseMonth(month)))

    @PostMapping("/students/{studentId}/months/{month}/archive")
    @PreAuthorize("hasAuthority('attendance:month:archive')")
    open fun archiveStudent(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @PathVariable studentId: Long,
        @PathVariable month: String,
        @RequestBody body: ArchiveStudentRequest,
    ): ApiResponse<ArchiveCommandReceipt> =
        ApiResponse.ok(commands.archiveStudent(principal, studentId, parseMonth(month), body))

    @PostMapping("/clazzes/{clazzId}/months/{month}/archive-batch")
    @PreAuthorize("hasAuthority('attendance:month:archive')")
    open fun archiveBatch(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @PathVariable clazzId: Long,
        @PathVariable month: String,
        @RequestBody body: ArchiveBatchRequest,
    ): ApiResponse<ArchiveBatchResult> =
        ApiResponse.ok(commands.archiveBatch(principal, clazzId, parseMonth(month), body))

    @PostMapping("/students/{studentId}/months/{month}/unlock-requests/create")
    @PreAuthorize("hasAuthority('attendance:month:request-unlock')")
    open fun createUnlockRequest(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @PathVariable studentId: Long,
        @PathVariable month: String,
        @RequestBody body: CreateUnlockRequest,
    ): ApiResponse<UnlockCommandReceipt> =
        ApiResponse.ok(commands.requestUnlock(principal, studentId, parseMonth(month), body))

    @PostMapping("/clazzes/{clazzId}/months/{month}/unlock-requests/batch-create")
    @PreAuthorize("hasAuthority('attendance:month:request-unlock')")
    open fun batchCreateUnlockRequests(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @PathVariable clazzId: Long,
        @PathVariable month: String,
        @RequestBody body: BatchCreateUnlockRequest,
    ): ApiResponse<ArchiveBatchResult> =
        ApiResponse.ok(commands.requestUnlockBatch(principal, clazzId, parseMonth(month), body))

    @GetMapping("/unlock-requests")
    @PreAuthorize("hasAuthority('attendance:month:read')")
    open fun listUnlockRequests(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @RequestParam campusId: Long,
        @RequestParam(required = false) clazzId: Long?,
        @RequestParam(required = false) month: String?,
        @RequestParam(required = false) studentId: Long?,
        @RequestParam(required = false) status: UnlockRequestStatus?,
        @RequestParam(defaultValue = "1") page: Int,
        @RequestParam(defaultValue = "20") size: Int,
    ): ApiResponse<UnlockRequestPageView> =
        ApiResponse.ok(
            queries.listUnlockRequests(principal, campusId, clazzId, month?.let(::parseMonth), studentId, status, page, size),
        )

    @GetMapping("/unlock-requests/{requestId}")
    @PreAuthorize("hasAuthority('attendance:month:read')")
    open fun getUnlockRequest(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @PathVariable requestId: Long,
        @RequestParam campusId: Long,
    ): ApiResponse<UnlockRequestView> =
        ApiResponse.ok(queries.getUnlockRequest(principal, campusId, requestId))

    @PostMapping("/unlock-requests/{requestId}/approve")
    @PreAuthorize("hasAuthority('attendance:month:decide-unlock')")
    open fun approveUnlock(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @PathVariable requestId: Long,
        @RequestBody body: DecideUnlockRequest,
    ): ApiResponse<UnlockCommandReceipt> =
        ApiResponse.ok(commands.approveUnlock(principal, requestId, body))

    @PostMapping("/unlock-requests/{requestId}/reject")
    @PreAuthorize("hasAuthority('attendance:month:decide-unlock')")
    open fun rejectUnlock(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @PathVariable requestId: Long,
        @RequestBody body: DecideUnlockRequest,
    ): ApiResponse<UnlockCommandReceipt> =
        ApiResponse.ok(commands.rejectUnlock(principal, requestId, body))

    private fun parseMonth(raw: String): YearMonth =
        try { YearMonth.parse(raw) } catch (_: DateTimeParseException) { throw BizException(ErrorCode.PARAM_INVALID) }
}
