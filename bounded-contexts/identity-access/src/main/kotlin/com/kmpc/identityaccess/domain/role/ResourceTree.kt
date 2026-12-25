package com.kmpc.identityaccess.domain.role

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.contracts.vo.ResourceNode

/**
 * 合并后的资源树（与各上下文的 `ResourceCatalogPort` 区分类型以避免 Spring Bean 歧义）。
 * 构造即经 [ResourceTreeRules] 校验，并提供 [bindable] 派生集合。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
class ResourceTree(nodes: List<ResourceNode>) {

    /** 全部节点（已校验、按 code 排序）。 */
    val nodes: List<ResourceNode> = ResourceTreeRules.validate(nodes)

    /** 全部权限码（跨全部层级，用于"这个码存在吗"这类判定）。 */
    val permissionCodes: Set<String> = this.nodes.mapNotNull { it.permissionCode }.toSet()

    /** 角色可绑定的权限码集合（租户层可绑、平台层不可绑）。 */
    fun bindable(): BindablePermissions = BindablePermissions.fromResources(nodes)

    /** 按节点标识查节点；不存在返回 null。 */
    fun node(code: String): ResourceNode? = nodes.firstOrNull { it.code == code }

    /**
     * 某一层的**全部权限码**（`tier` 过滤）。
     *
     * ## 谁在用（两处，必须同一条规则）
     *
     * 1. 内置**租户管理员**角色开通时取 `TENANT` 层全集（`TenantAdminRoleProvisioner`）；
     * 2. **平台管理员**的权限解析——在租户里取 `TENANT` 层全集（与租户管理员等价），
     *    无租户上下文时取 `PLATFORM` 层全集（见 `PlatformOperatorService`）。
     *
     * ## 为什么抽到这里而不是各自现写一遍过滤
     *
     * "平台管理员在租户里与租户管理员等价"是一条**需要被守住的不变量**：两处各写一遍
     * `filter { it.tier == TENANT }.mapNotNull { it.permissionCode }`，只要有一处漏了
     * `mapNotNull`（很多节点没有权限码）或写错 tier，表现就是"平台管理员比租户管理员
     * 少几个菜单"，而且**没有任何报错**——只能靠人去比对两份清单。
     * 同一条规则只有一个实现，这种漂移就不存在。
     */
    fun permissionCodesOfTier(tier: PermissionTier): Set<String> =
        nodes.filter { it.tier == tier }.mapNotNull { it.permissionCode }.toSet()
}
