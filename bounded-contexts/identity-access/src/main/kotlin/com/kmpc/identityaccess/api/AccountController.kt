package com.kmpc.identityaccess.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.identityaccess.application.AccountNotFoundException
import com.kmpc.identityaccess.application.account.ChangeAccountStatusHandler
import com.kmpc.identityaccess.application.account.SetAccountStatusCmd
import com.kmpc.identityaccess.application.query.AccountPageView
import com.kmpc.identityaccess.application.query.AccountProfileView
import com.kmpc.identityaccess.application.query.AccountQueryService
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

/**
 * 账号管理端点（Phase 4.5：消费 `identity:account:read` / `identity:account:manage`）。
 * 仅 GET/POST；所有返回 DTO 均基于 [AccountProfileView]，绝不包含口令哈希/凭据。
 * 禁用与启用操作从 `SecurityContextHolder` 读取操作者 `accountId` 交给 [ChangeAccountStatusHandler]
 * 校验防自禁守卫并在禁用时吊销存量刷新令牌。
 */
@RestController
@RequestMapping("/api/identity/accounts")
class AccountController(
    private val accounts: AccountQueryService,
    private val changeAccountStatus: ChangeAccountStatusHandler,
) {

    /** 分页查询账号列表（支持关键词匹配手机号/邮箱及禁用状态筛选）。 */
    @GetMapping
    @PreAuthorize("hasAuthority('identity:account:read')")
    fun list(
        @RequestParam(required = false) keyword: String? = null,
        @RequestParam(required = false) disabled: Boolean? = null,
        @RequestParam(defaultValue = "1") page: Int = AccountQueryService.DEFAULT_PAGE,
        @RequestParam(defaultValue = "20") size: Int = AccountQueryService.DEFAULT_SIZE,
    ): ApiResponse<AccountPageResponse> =
        ApiResponse.ok(
            AccountPageResponse.of(
                accounts.page(
                    keyword = keyword,
                    disabled = disabled,
                    page = page,
                    size = size,
                ),
            ),
        )

    /** 按账号 id 查询账号资料（不含凭据）。 */
    @GetMapping("/{accountId}")
    @PreAuthorize("hasAuthority('identity:account:read')")
    fun detail(@PathVariable accountId: Long): ApiResponse<AccountProfileResponse> =
        ApiResponse.ok(
            AccountProfileResponse.of(
                accounts.profileOf(accountId) ?: throw AccountNotFoundException(accountId),
            ),
        )

    /** 禁用账号：拒绝自禁（10013），事务提交后吊销该账号存量刷新令牌。 */
    @PostMapping("/{accountId}/disable")
    @PreAuthorize("hasAuthority('identity:account:manage')")
    fun disable(
        @PathVariable accountId: Long,
        @RequestBody(required = false) request: ChangeAccountStatusRequest? = null,
    ): ApiResponse<Nothing?> {
        changeAccountStatus.handle(
            SetAccountStatusCmd(
                accountId = accountId,
                disabled = true,
                operatorId = currentOperatorId(),
                reason = request?.reason,
            ),
        )
        return ApiResponse.ok()
    }

    /** 启用账号：不吊销刷新令牌（禁用期间签发的旧令牌仍被此前吊销时刻拦截）。 */
    @PostMapping("/{accountId}/enable")
    @PreAuthorize("hasAuthority('identity:account:manage')")
    fun enable(
        @PathVariable accountId: Long,
        @RequestBody(required = false) request: ChangeAccountStatusRequest? = null,
    ): ApiResponse<Nothing?> {
        changeAccountStatus.handle(
            SetAccountStatusCmd(
                accountId = accountId,
                disabled = false,
                operatorId = currentOperatorId(),
                reason = request?.reason,
            ),
        )
        return ApiResponse.ok()
    }

    private fun currentOperatorId(): Long =
        (SecurityContextHolder.getContext().authentication?.principal as? AccountPrincipal)?.accountId
            ?: throw BizException(ErrorCode.UNAUTHENTICATED, "无法获取当前操作者身份")
}

/** 启用/禁用账号请求体（可选原因）。 */
data class ChangeAccountStatusRequest(
    val reason: String? = null,
)

/** 账号资料响应 DTO（不含任何凭据或口令哈希）。 */
data class AccountProfileResponse(
    val accountId: Long,
    val phone: String,
    val email: String?,
    val phoneVerified: Boolean,
    val disabled: Boolean,
    val registeredAt: Instant,
) {
    companion object {
        fun of(view: AccountProfileView): AccountProfileResponse = AccountProfileResponse(
            accountId = view.accountId,
            phone = view.phone,
            email = view.email,
            phoneVerified = view.phoneVerified,
            disabled = view.disabled,
            registeredAt = view.registeredAt,
        )
    }
}

/** 账号分页查询响应 DTO。 */
data class AccountPageResponse(
    val items: List<AccountProfileResponse>,
    val page: Int,
    val size: Int,
    val total: Long,
    val totalPages: Int,
) {
    companion object {
        fun of(view: AccountPageView): AccountPageResponse = AccountPageResponse(
            items = view.items.map { AccountProfileResponse.of(it) },
            page = view.page,
            size = view.size,
            total = view.total,
            totalPages = view.totalPages,
        )
    }
}
