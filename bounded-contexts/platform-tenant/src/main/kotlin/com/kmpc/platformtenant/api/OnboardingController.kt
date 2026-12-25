package com.kmpc.platformtenant.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.event.OnboardingStep
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.platformtenant.application.OnboardingCommandHandler
import com.kmpc.platformtenant.application.OnboardingProgressView
import com.kmpc.platformtenant.application.ReportOnboardingStepCmd
import com.kmpc.platformtenant.application.ActivateTenantCmd
import com.kmpc.platformtenant.application.StartOnboardingCmd
import com.kmpc.platformtenant.application.StartOnboardingResult
import com.kmpc.platformtenant.application.TenantActivationResult
import com.kmpc.platformtenant.application.TenantQueryService
import com.kmpc.platformtenant.application.TenantView
import com.kmpc.platformtenant.domain.model.StepReport
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import java.time.Instant
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * 入驻受理请求。
 *
 * **没有"创建者账号"字段**（2026-09-18 起）：创建者只能是**调用者本人**，
 * 由服务端从已认证主体取。让请求体自称创建者等于允许替别人开租户——
 * 而"创建者"会被用来建立该租户管理员的员工关联（即把某个账号变成该租户的管理员），
 * 那是一步实打实的授权动作，绝不能由客户端指定。
 */
data class StartOnboardingRequest(
    @field:NotBlank(message = "机构名称不能为空")
    val name: String = "",
    val address: String? = null,
    val instanceKey: String? = null,
)

/** 入驻受理响应。 */
data class StartOnboardingResponse(
    val tenantId: Long,
    val caseId: Long,
    val requiredSteps: List<String>,
    val createdTables: List<String>,
)

/** 步骤回报请求。 */
data class ReportStepRequest(
    val step: OnboardingStep,
    val ok: Boolean,
    val message: String? = null,
)

/** 步骤回报视图。 */
data class StepReportView(
    val step: String,
    val ok: Boolean,
    val message: String?,
    val reportedAt: Instant,
)

/** 入驻进度视图。 */
data class OnboardingProgressResponse(
    val caseId: Long,
    val tenantId: Long,
    val tenantStatus: TenantStatus,
    val requiredSteps: List<String>,
    val reports: List<StepReportView>,
    val ready: Boolean,
    val pendingSteps: List<String>,
    val failedSteps: List<String>,
    val finalizedAt: Instant?,
)

/**
 * 租户与入驻 REST 入口（UC-01 / UC-Q1）；创建要求已登录且创建者取自令牌，端点挂平台层权限码且不带 `X-Tenant-Id`。
 * 响应统一包 [ApiResponse]（`POST /api/onboarding` 例外返回 HTTP 201，见 [start]）。
 * 详见 `docs/backend/design-notes/platform-tenant.md` 与 `docs/backend/API.md`。
 */
@RestController
@RequestMapping("/api/onboarding")
class OnboardingController(
    private val commandHandler: OnboardingCommandHandler,
    private val queryService: TenantQueryService,
) {

    /**
     * 受理入驻（**成功码 201**）。
     *
     * ## 201 是刻意的，不要为了"统一"改成 200
     *
     * 本端点**创建了一个新资源**（租户 + 入驻案 + 该租户的全部分表），
     * 201 Created 是 HTTP 语义上唯一正确的成功码。统一返回体统一的是**响应体形状**
     * （`{code,data,msg}`），不是状态码：把 201 抹成 200 会让"创建"与"查询/更新"
     * 在网关、监控与客户端重试逻辑里再也分不开。
     *
     * 因此这是**全项目唯一**保留非 200 成功码的端点；它由 `ResponseEntity` 显式给出，
     * 而不是 `@ResponseStatus`——后者会让方法签名看起来返回裸 DTO，读代码的人
     * 容易以为这里也遵循"200 + 外壳"的默认，从而把状态码当成笔误改掉。
     */
    @PostMapping
    @PreAuthorize("hasAuthority('platform:onboarding:create')")
    fun start(
        @AuthenticationPrincipal principal: AccountPrincipal?,
        @Valid @RequestBody request: StartOnboardingRequest,
    ): ResponseEntity<ApiResponse<StartOnboardingResponse>> {
        // 安全链已经保证"未认证进不来"，这里再判一次是因为"取不到主体"与"匿名"在
        // 某些放行配置下可能同时成立，而把 null 当账号 id 会写出 creatorAccountId=null 的租户。
        // 抛 `BizException(UNAUTHENTICATED)` 而不是 `ResponseStatusException`：
        // 状态码仍是 401（语义不变），但响应体与其余端点一致，且不再绕过唯一的全局 advice。
        val creatorAccountId = principal?.accountId
            ?: throw BizException(ErrorCode.UNAUTHENTICATED, "创建租户需要已登录的账号")
        val result: StartOnboardingResult = commandHandler.start(
            StartOnboardingCmd(
                name = request.name,
                creatorAccountId = creatorAccountId,
                address = request.address,
                instanceKey = request.instanceKey,
            )
        )
        return ResponseEntity.status(HttpStatus.CREATED).body(
            ApiResponse.ok(
                StartOnboardingResponse(
                    tenantId = result.tenantId,
                    caseId = result.caseId,
                    requiredSteps = result.requiredSteps.map { it.name }.sorted(),
                    createdTables = result.createdTables,
                )
            )
        )
    }

    /**
     * 回报一个入驻步骤。
     *
     * **200 + 空载荷**（改造前是 204）：204 按 HTTP 定义**不能带响应体**，
     * 而"统一外壳"要求每个成功响应都有 `{code,data,msg}`。留着 204 就会出现一个
     * 没有外壳的例外，客户端要为此多写一条分支（`code` 判据在这里缺失），
     * 于是"统一"名存实亡。无载荷的成功用 `data = null`、`code = 0` 表达。
     */
    @PostMapping("/{caseId}/steps")
    @PreAuthorize("hasAuthority('platform:onboarding:report')")
    fun reportStep(
        @PathVariable caseId: Long,
        @RequestBody request: ReportStepRequest,
    ): ApiResponse<Nothing?> {
        commandHandler.reportStep(
            ReportOnboardingStepCmd(
                caseId = caseId,
                step = request.step,
                ok = request.ok,
                message = request.message,
            )
        )
        return ApiResponse.ok()
    }

    @PostMapping("/{caseId}/activate")
    @PreAuthorize("hasAuthority('platform:onboarding:activate')")
    fun activate(@PathVariable caseId: Long): ApiResponse<TenantActivationResponse> {
        val result: TenantActivationResult = commandHandler.activate(ActivateTenantCmd(caseId))
        return ApiResponse.ok(
            TenantActivationResponse(
                tenantId = result.tenantId,
                activatedAt = result.activatedAt,
            )
        )
    }

    @GetMapping("/{caseId}")
    @PreAuthorize("hasAuthority('platform:onboarding:read')")
    fun progress(@PathVariable caseId: Long): ApiResponse<OnboardingProgressResponse> =
        ApiResponse.ok(queryService.onboardingProgress(caseId).toResponse())
}

/** 激活响应。 */
data class TenantActivationResponse(
    val tenantId: Long,
    val activatedAt: Instant,
)

/** 租户状态视图。 */
data class TenantViewResponse(
    val tenantId: Long,
    val name: String,
    val address: String?,
    val status: TenantStatus,
    val registeredAt: Instant,
    val activatedAt: Instant?,
    /** 该租户的分校区数（`Int` ⇒ JSON 数字；口径见 `TenantCampusCountPort`）。 */
    val campusCount: Int,
)

/**
 * 运营侧租户清单与状态查询（UC-Q2）。
 *
 * 响应同样包 [ApiResponse]（与 [OnboardingController] 一致）：租户不存在时由
 * [com.kmpc.platformtenant.application.TenantNotFoundException] 带出 404 +
 * `{code: 40002, data: null, msg: "租户不存在：…"}`，本类不自己拼错误体。
 */
@RestController
@RequestMapping("/api/tenants")
class TenantQueryController(
    private val queryService: TenantQueryService,
) {

    @GetMapping
    @PreAuthorize("hasAuthority('platform:tenant:list')")
    fun list(): ApiResponse<List<TenantViewResponse>> =
        ApiResponse.ok(queryService.tenantList().map { it.toResponse() })

    @GetMapping("/{tenantId}")
    @PreAuthorize("hasAuthority('platform:tenant:detail')")
    fun get(@PathVariable tenantId: Long): ApiResponse<TenantViewResponse> =
        ApiResponse.ok(queryService.tenantView(tenantId).toResponse())
}

private fun TenantView.toResponse(): TenantViewResponse = TenantViewResponse(
    tenantId = tenantId,
    name = name,
    address = address,
    status = status,
    registeredAt = registeredAt,
    activatedAt = activatedAt,
    campusCount = campusCount,
)

private fun StepReport.toView(): StepReportView = StepReportView(
    step = step.name,
    ok = ok,
    message = message,
    reportedAt = reportedAt,
)

private fun OnboardingProgressView.toResponse(): OnboardingProgressResponse = OnboardingProgressResponse(
    caseId = caseId,
    tenantId = tenantId,
    tenantStatus = tenantStatus,
    requiredSteps = requiredSteps.map { it.name }.sorted(),
    reports = reports.map { it.toView() },
    ready = ready,
    pendingSteps = pendingSteps.map { it.name },
    failedSteps = failedSteps.map { it.name },
    finalizedAt = finalizedAt,
)
