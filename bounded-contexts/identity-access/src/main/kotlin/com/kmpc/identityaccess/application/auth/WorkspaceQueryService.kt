package com.kmpc.identityaccess.application.auth

import com.kmpc.contracts.port.ParentDirectoryPort
import com.kmpc.contracts.port.StaffDirectoryPort
import com.kmpc.contracts.port.TenantIdentity
import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.contracts.port.WorkspaceBrief
import com.kmpc.contracts.vo.TenantStatus

/**
 * "账号可进入哪些租户"的唯一实现（登录、刷新、`/me` 共用）。
 * 平台管理员走全部非 `CLOSED` 租户（`employeeId` 留空，不与员工关系叠加），其余合并有效员工关系与有效家长关系。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
class WorkspaceQueryService(
    private val staffDirectory: StaffDirectoryPort,
    private val tenantView: TenantViewPort,
    private val parentDirectory: ParentDirectoryPort = ParentDirectoryPort.NOOP,
) {

    /**
     * 工作空间清单（兼容无手机号参数的既有调用方）。
     */
    fun workspacesOf(accountId: Long, platformAdmin: Boolean): List<WorkspaceBrief> =
        workspacesOf(accountId, null, platformAdmin)

    /**
     * 工作空间清单：合并员工/平台管理员工作空间与家长关联租户，并标注每个租户下的 `identities`。
     */
    fun workspacesOf(accountId: Long, phone: String?, platformAdmin: Boolean): List<WorkspaceBrief> {
        val base = if (platformAdmin) platformAdminWorkspaces() else staffDirectory.findWorkspaces(accountId)
        val parentTenantIds = if (phone.isNullOrBlank()) emptySet() else parentDirectory.findParentTenantIds(phone)
        if (parentTenantIds.isEmpty()) return base

        val byTenant = LinkedHashMap<Long, WorkspaceBrief>(base.size + parentTenantIds.size)
        base.forEach { ws ->
            val hasParent = ws.tenantId in parentTenantIds && ws.tenantStatus == TenantStatus.ACTIVE
            byTenant[ws.tenantId] = if (hasParent) {
                ws.copy(identities = listOf(TenantIdentity.STAFF, TenantIdentity.PARENT))
            } else {
                ws
            }
        }

        val parentOnlyIds = parentTenantIds.filterNot { it in byTenant }
        if (parentOnlyIds.isNotEmpty()) {
            val briefs = tenantView.briefsOf(parentOnlyIds)
            parentOnlyIds.forEach { tid ->
                val brief = briefs[tid]
                if (brief != null && brief.status == TenantStatus.ACTIVE) {
                    byTenant[tid] = WorkspaceBrief(
                        tenantId = tid,
                        tenantName = brief.name,
                        employeeId = null,
                        employeeName = null,
                        unitName = null,
                        platformAdmin = false,
                        tenantStatus = brief.status,
                        identities = listOf(TenantIdentity.PARENT),
                    )
                }
            }
        }
        return byTenant.values.sortedBy { it.tenantId }
    }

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
