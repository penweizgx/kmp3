package com.kmpc.billing.api

import com.kmpc.billing.application.*
import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.security.AccountPrincipal
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.ModelAttribute
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate

@RestController
@RequestMapping("/api/billing/campuses")
internal class BillingController(private val service: BillingService) {

    @GetMapping
    @PreAuthorize("isAuthenticated()")
    fun campuses(@AuthenticationPrincipal actor: AccountPrincipal) = ApiResponse.ok(service.campuses(actor))

    @GetMapping("/{campusId}/clazzes")
    @PreAuthorize("isAuthenticated()")
    fun clazzes(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long) =
        ApiResponse.ok(service.context(actor, campusId).clazzes())

    @GetMapping("/{campusId}/terms")
    @PreAuthorize("hasAuthority('billing:campus:read')")
    fun terms(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long) =
        ApiResponse.ok(service.context(actor, campusId).terms())

    @GetMapping("/{campusId}/receipts/{commandId}")
    @PreAuthorize("isAuthenticated()")
    fun receipt(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @PathVariable commandId: String) =
        ApiResponse.ok(service.context(actor, campusId).receipt(commandId))

    @GetMapping("/{campusId}/students")
    @PreAuthorize("hasAuthority('billing:campus:read')")
    fun students(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long,
        @RequestParam(required = false) clazzId: Long?, @RequestParam(required = false) keyword: String?,
        @RequestParam(required = false) departed: Boolean?, @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "20") size: Int) =
        ApiResponse.ok(service.context(actor, campusId).studentList(clazzId, keyword, departed, page, size))

    @GetMapping("/{campusId}/payment-statuses")
    @PreAuthorize("hasAuthority('billing:status:read')")
    fun statuses(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long,
        @RequestParam(required = false) clazzId: Long?, @RequestParam(required = false) keyword: String?,
        @RequestParam(defaultValue = "0") page: Int, @RequestParam(defaultValue = "20") size: Int) =
        ApiResponse.ok(service.context(actor, campusId).paymentStatuses(clazzId, keyword, page, size))

    @GetMapping("/{campusId}/catalog")
    @PreAuthorize("hasAuthority('billing:campus:read') or hasAuthority('billing:settings:write')")
    fun catalog(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long) =
        ApiResponse.ok(service.context(actor, campusId).catalog())

    @PostMapping("/{campusId}/settings")
    @PreAuthorize("hasAuthority('billing:settings:write')")
    fun settings(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @RequestBody input: Settings) =
        ApiResponse.ok(service.context(actor, campusId).saveSettings(input))

    @PostMapping("/{campusId}/subjects")
    @PreAuthorize("hasAuthority('billing:settings:write')")
    fun subject(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @RequestBody input: SubjectInput) =
        ApiResponse.ok(service.context(actor, campusId).saveSubject(input))

    @PostMapping("/{campusId}/rates")
    @PreAuthorize("hasAuthority('billing:settings:write')")
    fun rate(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @RequestBody input: RateInput) =
        ApiResponse.ok(service.context(actor, campusId).saveRate(input))

    @GetMapping("/{campusId}/students/{studentId}")
    @PreAuthorize("hasAuthority('billing:campus:read')")
    fun profile(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @PathVariable studentId: Long,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) from: LocalDate?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) to: LocalDate?) =
        ApiResponse.ok(service.context(actor, campusId).profile(studentId, from, to))

    @GetMapping("/{campusId}/dues")
    @PreAuthorize("hasAuthority('billing:campus:read')")
    fun dues(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) from: LocalDate?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) to: LocalDate?,
        @RequestParam(required = false) clazzId: Long?, @RequestParam(required = false) keyword: String?,
        @RequestParam(required = false) subjectId: Long?, @RequestParam(required = false) status: String?,
        @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "20") size: Int) =
        ApiResponse.ok(service.context(actor, campusId).dues(from, to, clazzId, keyword, subjectId, status, page, size))

    @PostMapping("/{campusId}/plans/preview")
    @PreAuthorize("hasAuthority('billing:plan:write')")
    fun previewPlans(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @RequestBody input: PlanInput) =
        ApiResponse.ok(service.context(actor, campusId).previewPlans(input))

    @PostMapping("/{campusId}/plans")
    @PreAuthorize("hasAuthority('billing:plan:write')")
    fun plans(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @RequestBody input: PlanInput) =
        ApiResponse.ok(service.context(actor, campusId).savePlans(input))

    @PostMapping("/{campusId}/students/{studentId}/clearance")
    @PreAuthorize("hasAuthority('billing:clearance:write')")
    fun clearance(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @PathVariable studentId: Long,
        @RequestBody input: ConfirmInput) = ApiResponse.ok(service.context(actor, campusId).clear(studentId, input))

    @PostMapping("/{campusId}/charges/preview")
    @PreAuthorize("hasAuthority('billing:charge:write')")
    fun previewCharge(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @RequestBody input: ChargeInput) =
        ApiResponse.ok(service.context(actor, campusId).previewCharge(input))

    @PostMapping("/{campusId}/charges")
    @PreAuthorize("hasAuthority('billing:charge:write')")
    fun charge(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @RequestBody input: ChargeInput) =
        ApiResponse.ok(service.context(actor, campusId).saveCharge(input))

    @PostMapping("/{campusId}/charges/batch/preview")
    @PreAuthorize("hasAuthority('billing:charge:write')")
    fun previewCharges(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @RequestBody input: ChargeBatch) =
        ApiResponse.ok(mapOf("items" to batch(input, "preview") { service.context(actor, campusId).previewCharge(it) }))

    @PostMapping("/{campusId}/charges/batch")
    @PreAuthorize("hasAuthority('billing:charge:write')")
    fun charges(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @RequestBody input: ChargeBatch) =
        ApiResponse.ok(mapOf("items" to batch(input, "receipt") { service.context(actor, campusId).saveCharge(it) }))

    private fun batch(input: ChargeBatch, key: String, action: (ChargeInput) -> Any): List<Map<String, Any?>> {
        if (input.items.size !in 1..100 || input.items.map { it.studentId }.distinct().size != input.items.size) {
            invalid("BATCH_INVALID", "请选择 1 至 100 名不同学生")
        }
        return input.items.map { item ->
            try {
                mapOf("studentId" to item.studentId, key to action(item))
            } catch (e: BizException) {
                mapOf("studentId" to item.studentId, "error" to ((e.data as? Map<*, *>).orEmpty() +
                    mapOf("code" to e.errorCode.code, "message" to e.message)))
            } catch (_: org.springframework.security.access.AccessDeniedException) {
                mapOf("studentId" to item.studentId, "error" to mapOf("code" to 403, "reason" to "FORBIDDEN", "message" to "无收费操作权限"))
            }
        }
    }

    @PostMapping("/{campusId}/lines/{lineId}/supplement")
    @PreAuthorize("hasAuthority('billing:charge:adjust')")
    fun supplement(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @PathVariable lineId: Long,
        @RequestBody input: SupplementInput) = ApiResponse.ok(service.context(actor, campusId).supplement(lineId, input))

    @PostMapping("/{campusId}/lines/{lineId}/coverage")
    @PreAuthorize("hasAuthority('billing:charge:adjust')")
    fun coverage(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @PathVariable lineId: Long,
        @RequestBody input: CoverageInput) = ApiResponse.ok(service.context(actor, campusId).adjustCoverage(lineId, input))

    @GetMapping("/{campusId}/deposit-admissions")
    @PreAuthorize("hasAuthority('billing:charge:write')")
    fun depositAdmissions(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long,
        @RequestParam(required = false) keyword: String?, @RequestParam(defaultValue = "0") page: Int,
        @RequestParam(defaultValue = "20") size: Int) =
        ApiResponse.ok(service.context(actor, campusId).depositAdmissions(keyword, page, size))

    @GetMapping("/{campusId}/deposits")
    @PreAuthorize("hasAuthority('billing:campus:read')")
    fun deposits(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long,
        @RequestParam(required = false) admissionId: Long?, @RequestParam(required = false) studentId: Long?, @RequestParam(required = false) keyword: String?,
        @RequestParam(required = false) status: String?, @RequestParam(required = false) needsAttention: Boolean?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) from: LocalDate?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) to: LocalDate?,
        @RequestParam(defaultValue = "0") page: Int, @RequestParam(defaultValue = "20") size: Int) =
        ApiResponse.ok(service.context(actor, campusId).depositList(studentId, admissionId, keyword, status, from, to, needsAttention, page, size))

    @GetMapping("/{campusId}/deposits/{depositId}")
    @PreAuthorize("hasAuthority('billing:campus:read')")
    fun deposit(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @PathVariable depositId: Long) =
        ApiResponse.ok(service.context(actor, campusId).depositDetail(depositId))

    @PostMapping("/{campusId}/deposits")
    @PreAuthorize("hasAuthority('billing:charge:write')")
    fun receiveDeposit(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @RequestBody input: DepositInput) =
        ApiResponse.ok(service.context(actor, campusId).receiveDeposit(input))

    @PostMapping("/{campusId}/deposits/{depositId}/retentions")
    @PreAuthorize("hasAuthority('billing:deposit:retain')")
    fun requestRetention(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @PathVariable depositId: Long,
        @RequestBody input: RetentionInput) = ApiResponse.ok(service.context(actor, campusId).requestRetention(depositId, input))

    @PostMapping("/{campusId}/retentions/{retentionId}/decision")
    @PreAuthorize("hasAuthority('billing:deposit:approve')")
    fun decideRetention(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @PathVariable retentionId: Long,
        @RequestBody input: RetentionDecision) = ApiResponse.ok(service.context(actor, campusId).decideRetention(retentionId, input))

    @PostMapping("/{campusId}/dispositions/preview")
    @PreAuthorize("hasAuthority('billing:refund:write') or hasAuthority('billing:fund:transfer')")
    fun previewDisposition(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @RequestBody input: DispositionInput) =
        ApiResponse.ok(service.context(actor, campusId).previewDisposition(input))

    @PostMapping("/{campusId}/dispositions")
    @PreAuthorize("hasAuthority('billing:refund:write') or hasAuthority('billing:fund:transfer')")
    fun disposition(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @RequestBody input: DispositionInput) =
        ApiResponse.ok(service.context(actor, campusId).saveDisposition(input))

    @GetMapping("/{campusId}/months/{month}")
    @PreAuthorize("hasAuthority('billing:campus:read')")
    fun months(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @PathVariable month: String,
        @RequestParam subjectId: Long, @RequestParam(required = false) clazzId: Long?, @RequestParam(required = false) keyword: String?,
        @RequestParam(required = false) status: String?, @RequestParam(defaultValue = "0") page: Int, @RequestParam(defaultValue = "20") size: Int) =
        ApiResponse.ok(service.context(actor, campusId).monthList(month, subjectId, clazzId, keyword, status, page, size))

    @PostMapping("/{campusId}/months/{month}/preview")
    @PreAuthorize("hasAuthority('billing:month:write')")
    fun previewMonth(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @PathVariable month: String,
        @RequestBody input: MonthInput) = ApiResponse.ok(service.context(actor, campusId).previewMonth(month, input))

    @PostMapping("/{campusId}/months/{month}")
    @PreAuthorize("hasAuthority('billing:month:write')")
    fun saveMonth(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @PathVariable month: String,
        @RequestBody input: MonthInput) = ApiResponse.ok(service.context(actor, campusId).saveMonth(month, input))

    @PostMapping("/{campusId}/months/{month}/reconciliations")
    @PreAuthorize("hasAuthority('billing:month:reconcile')")
    fun reconcileMonth(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @PathVariable month: String,
        @RequestBody input: ReconciliationInput) = ApiResponse.ok(service.context(actor, campusId).reconcileMonth(month, input))

    @GetMapping("/{campusId}/records")
    @PreAuthorize("hasAuthority('billing:record:read')")
    fun records(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @ModelAttribute filter: RecordFilters,
        @RequestParam(defaultValue = "0") page: Int, @RequestParam(defaultValue = "20") size: Int) =
        ApiResponse.ok(service.context(actor, campusId).records(filter, page, size))

    @GetMapping("/{campusId}/records/{recordId}")
    @PreAuthorize("hasAuthority('billing:record:read')")
    fun record(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @PathVariable recordId: Long) =
        ApiResponse.ok(service.context(actor, campusId).recordDetail(recordId))

    @GetMapping("/{campusId}/records/export")
    @PreAuthorize("hasAuthority('billing:record:export')")
    fun export(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @ModelAttribute filter: RecordFilters): ResponseEntity<ByteArray> {
        val context = service.context(actor, campusId)
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=billing-records.xlsx").body(billingWorkbook(context, filter))
    }

    @GetMapping("/{campusId}/audit")
    @PreAuthorize("hasAuthority('billing:settings:write') or hasAuthority('billing:campus:read')")
    fun audit(@AuthenticationPrincipal actor: AccountPrincipal, @PathVariable campusId: Long, @RequestParam entityId: Long,
        @RequestParam(defaultValue = "0") page: Int, @RequestParam(defaultValue = "20") size: Int) =
        ApiResponse.ok(service.context(actor, campusId).audit(entityId, page, size))
}
