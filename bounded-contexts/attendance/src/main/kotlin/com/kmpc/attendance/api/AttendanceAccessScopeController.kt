package com.kmpc.attendance.api

import com.kmpc.attendance.application.query.AttendanceAccessGuard
import com.kmpc.attendance.application.query.AttendanceAccessScope
import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.security.AccountPrincipal
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/attendance")
open class AttendanceAccessScopeController(private val access: AttendanceAccessGuard) {
    @GetMapping("/access-scope")
    @PreAuthorize("hasAuthority('attendance:scope:read')")
    open fun scope(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @RequestParam(required = false) campusId: Long?,
    ): ApiResponse<AttendanceAccessScope> = ApiResponse.ok(access.accessScope(principal, campusId))
}
