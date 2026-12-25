package com.kmpc.enrollment.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.enrollment.application.admission.*
import com.kmpc.enrollment.domain.admission.AdmissionStage
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/enrollment/admissions")
class AdmissionController(private val admissions: Admissions) {
    @GetMapping("/campuses")
    @PreAuthorize("hasAuthority('enroll:admission:read')")
    fun campuses(@AuthenticationPrincipal principal: AccountPrincipal) = ApiResponse.ok(admissions.campuses(principal))

    @GetMapping
    @PreAuthorize("hasAuthority('enroll:admission:read')")
    fun list(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @RequestParam campusId: Long,
        @RequestParam(required = false) keyword: String?,
        @RequestParam(required = false) stage: AdmissionStage?,
        @RequestParam(required = false) ageYears: Int?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "20") size: Int,
    ) = ApiResponse.ok(admissions.list(principal, campusId, AdmissionListFilter(keyword, stage, ageYears), page, size))

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('enroll:admission:read')")
    fun detail(@AuthenticationPrincipal principal: AccountPrincipal, @PathVariable id: Long) =
        ApiResponse.ok(admissions.detail(principal, id))

    @GetMapping("/{id}/notes")
    @PreAuthorize("hasAuthority('enroll:admission:read')")
    fun notes(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @PathVariable id: Long,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "20") size: Int,
    ) = ApiResponse.ok(admissions.notes(principal, id, page, size))

    @GetMapping("/matches")
    @PreAuthorize("hasAuthority('enroll:admission:read')")
    fun matches(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @RequestParam purpose: AdmissionMatchPurpose,
        @RequestParam(required = false) campusId: Long?,
        @RequestParam phone: List<String>,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "20") size: Int,
    ) = ApiResponse.ok(admissions.matches(principal, purpose, campusId, phone, page, size))

    @PostMapping
    @PreAuthorize("hasAuthority('enroll:admission:manage')")
    fun register(@AuthenticationPrincipal principal: AccountPrincipal, @RequestBody input: RegisterAdmission) =
        ApiResponse.ok(admissions.register(principal, input))

    @PostMapping("/{id}/revise")
    @PreAuthorize("hasAuthority('enroll:admission:manage')")
    fun revise(
        @AuthenticationPrincipal principal: AccountPrincipal, @PathVariable id: Long, @RequestBody input: ReviseAdmission,
    ) = ApiResponse.ok(admissions.revise(principal, id, input))

    @PostMapping("/{id}/stage")
    @PreAuthorize("hasAuthority('enroll:admission:manage')")
    fun stage(
        @AuthenticationPrincipal principal: AccountPrincipal, @PathVariable id: Long, @RequestBody input: ChangeAdmissionStage,
    ) = ApiResponse.ok(admissions.stage(principal, id, input))

    @PostMapping("/{id}/notes")
    @PreAuthorize("hasAuthority('enroll:admission:manage')")
    fun addNote(
        @AuthenticationPrincipal principal: AccountPrincipal, @PathVariable id: Long, @RequestBody input: AddAdmissionNote,
    ) = ApiResponse.ok(admissions.addNote(principal, id, input))

    @PostMapping("/{id}/notes/{noteId}/revise")
    @PreAuthorize("hasAuthority('enroll:admission:manage')")
    fun reviseNote(
        @AuthenticationPrincipal principal: AccountPrincipal, @PathVariable id: Long, @PathVariable noteId: Long,
        @RequestBody input: ReviseAdmissionNote,
    ) = ApiResponse.ok(admissions.reviseNote(principal, id, noteId, input))

    @PostMapping("/{id}/enroll")
    @PreAuthorize("hasAuthority('enroll:admission:manage')")
    fun enroll(
        @AuthenticationPrincipal principal: AccountPrincipal, @PathVariable id: Long, @RequestBody input: EnrollAdmission,
    ) = ApiResponse.ok(admissions.enroll(principal, id, input))
}
