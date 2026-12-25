package com.kmpc.identityaccess.application.auth

import com.kmpc.contracts.port.StaffDirectoryPort
import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.contracts.port.WorkspaceBrief
import com.kmpc.contracts.vo.TenantStatus

/**
 * "账号可进入哪些租户"的唯一实现（登录、刷新、`/me` 共用）。
 * 平台管理员走全部非 `CLOSED` 租户（`employeeId` 留空，不与员工关系叠加），其余走有效员工关系。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
class WorkspaceQueryService(
    private val staffDirectory: StaffDirectoryPort,
    private val tenantView: TenantViewPort,
) {

    /**
     * 工作空间清单：平台管理员走"全部租户"，其他人走"有效员工关系"。
     *
     * @param platformAdmin 该账号是否是平台管理员（由调用方判定后传入：登录路径自己判一次，
     *   `/me` 直接用 `AccountPrincipal.platformAdmin`——那个值本来就是每请求现算的，
     *   在控制器里再查一次纯属重复）
     */
    fun workspacesOf(accountId: Long, platformAdmin: Boolean): List<WorkspaceBrief> =
        if (platformAdmin) platformAdminWorkspaces() else staffDirectory.findWorkspaces(accountId)

    /**
     * 平台管理员的工作空间 = 平台上**全部非 CLOSED** 租户（含 `ONBOARDING` 与 `SUSPENDED`）。
     *
     * 为什么非 ACTIVE 也要列出来：这两个状态的租户恰恰是平台管理员**需要**进去处理的对象
     * （看入驻进度、排查停用原因），而普通账号根本不会看到它们。
     * 为什么排除 `CLOSED`：关闭是不可逆的终态，数据对外已不可用，放进去只会让"关闭"失去意义。
     */
    fun platformAdminWorkspaces(): List<WorkspaceBrief> =
        tenantView.allTenants()
            .filter { it.status != TenantStatus.CLOSED }
            .map { tenant ->
                WorkspaceBrief(
                    tenantId = tenant.tenantId,
                    tenantName = tenant.name,
                    employeeId = null,
                    employeeName = null,
                    unitName = null,
                    platformAdmin = true,
                    tenantStatus = tenant.status,
                )
            }
}
