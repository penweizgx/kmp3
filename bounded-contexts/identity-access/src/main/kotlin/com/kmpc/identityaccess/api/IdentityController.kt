package com.kmpc.identityaccess.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode

import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.identityaccess.application.auth.WorkspaceQueryService
import com.kmpc.identityaccess.application.query.AccountQueryService
import com.kmpc.identityaccess.application.query.ResourceQueryService
import org.springframework.http.HttpStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

/**
 * 身份查询端点（登录后客户端入口，提供工作空间、当前租户身份与权限码）。
 * `/me` 为账号级自助端点，不挂权限码且允许缺 `X-Tenant-Id`；平台管理员口径与登录一致。
 * 详见 `docs/backend/design-notes/identity-access.md` 与 `docs/backend/api/identity.md`。
 */
@RestController
@RequestMapping("/api/identity")
class IdentityController(
    private val accounts: AccountQueryService,
    private val workspaces: WorkspaceQueryService,
    private val resources: ResourceQueryService,
) {

    /** 当前用户信息（UC-Q1 最小版）。 */
    @GetMapping("/me")
    fun me(@AuthenticationPrincipal principal: AccountPrincipal): ApiResponse<MeResponse> {
        val profile = accounts.profileOf(principal.accountId)
            ?: throw BizException(ErrorCode.UNAUTHENTICATED, "令牌指向的账号已不存在")

        return ApiResponse.ok(
            MeResponse(
                accountId = profile.accountId,
                phone = profile.phone,
                email = profile.email,
                phoneVerified = profile.phoneVerified,
                disabled = profile.disabled,
                registeredAt = profile.registeredAt,
                platformAdmin = principal.platformAdmin,
                workspaces = workspaces.workspacesOf(principal.accountId, principal.platformAdmin)
                    .map { WorkspaceResponse.of(it) },
                currentTenant = principal.tenantId?.let { tenantId ->
                    CurrentTenantResponse(
                        tenantId = tenantId,
                        // 员工身份**可以为 null**：平台管理员进入一个自己没有员工档案的租户时
                        // 就是这种情况（见 TenantAccess 的 KDoc 表格）。旧实现在这里
                        // `requireNotNull`（把"必然有员工身份"当成不变量），平台管理员一来
                        // 它就会变成 500——因此改成如实转述。
                        employeeId = principal.employeeId,
                        employeeName = principal.employeeName,
                        platformAdmin = principal.platformAdmin,
                    )
                },
                authorities = principal.authorities,
            ),
        )
    }

    /**
     * 当前用户在当前租户下已剪枝的菜单树（UI 收敛用，非安全边界）。
     * 不挂权限码，缺 `X-Tenant-Id` 时仅返回登录可见项；详见 `docs/backend/design-notes/identity-access.md`。
     */
    @GetMapping("/menus")
    fun menus(@AuthenticationPrincipal principal: AccountPrincipal): ApiResponse<List<ResourceNode>> =
        ApiResponse.ok(resources.menuTreeFor(principal.authorities))

    /**
     * 全量**租户层**资源树（角色配置界面用）。
     *
     * 与 [menus] 的关键差别：**不按权限剪枝**。配角色的人需要看到全部可选权限，
     * 否则勾不出还没授出去的码。它的授权是 `identity:role:manage` 的读侧——
     * "能看角色目录"的人才能看权限清单。
     *
     * 含按钮：角色的权限勾选树要精确到按钮级（一个按钮一个码）。
     */
    @GetMapping("/resources")
    @PreAuthorize("hasAuthority('identity:role:read')")
    fun resources(): ApiResponse<List<ResourceNode>> =
        ApiResponse.ok(resources.allTenantResources())
}
