package com.kmpc.identityaccess.application.query

import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.contracts.vo.ResourceType
import com.kmpc.identityaccess.application.port.ResourceRepository

/**
 * 资源树查询服务。
 *
 * ## 两件事共用一份数据，但剪枝规则完全不同
 *
 * | 用途 | 剪枝 | 为什么 |
 * |---|---|---|
 * | **前端菜单树**（[menuTreeFor]） | 按权限码剪枝 + 按 `visible` 过滤 + 空目录移除 | 用户只该看到他**能用的**功能 |
 * | **角色配置树**（[allTenantResources]） | **不剪枝**（只按 tier 过滤） | 配角色的人需要看到**全部**可选权限，否则勾不出还没授出去的码 |
 *
 * 两者共用"读出来 → 拼成树"的逻辑，但剪枝必须分开：把剪枝塞进"建树"里，
 * 角色配置界面就会跟着操作者自己的权限码一起缩水——那会让"我能不能把某个权限授给别人"
 * 取决于我自己有没有那个权限，而正确的口径是"取决于我有没有 `identity:role:manage`"。
 *
 * ## 为什么每次现算、不缓存
 *
 * 树是几十到几百行的小表，一次全表读 + 内存建树远小于一个请求本来要做的业务查询。
 * 缓存会引入"改了菜单要重启/等过期"的行为，而收益接近于零。有证据说它慢再加。
 */
class ResourceQueryService(
    private val resources: ResourceRepository,
) {

    /**
     * 当前用户在**当前租户**下的菜单树（含按钮）。
     *
     * @param authorities 本次请求的权限码（来自员工角色，见 `TenantAccessService`）
     */
    fun menuTreeFor(authorities: Set<String>): List<ResourceNode> =
        buildTree(resources.findAll(tenantOnly = true), authorities)

    /** 全部**租户层**资源节点（角色配置界面用；**不按权限剪枝**）。 */
    fun allTenantResources(): List<ResourceNode> = buildTree(resources.findAll(tenantOnly = true), null)

    /** 全部资源节点（含平台层；平台运营后台用）。 */
    fun allResources(): List<ResourceNode> = buildTree(resources.findAll(tenantOnly = false), null)

    /**
     * 建树 +（可选）剪枝。
     *
     * ## 剪枝规则（一遍自底向上）
     *
     * 1. `visible = false` 的菜单**整棵子树不返回**——它是平台级下线开关（"这个功能还没上线"），
     *    不是权限问题，因此优先级最高；
     * 2. 菜单：`permissionCode == null`（登录即可见，如首页）或 ∈ `authorities` 才保留；
     * 3. 按钮：随父菜单存活，且 `permissionCode ∈ authorities`；
     * 4. 目录：**子树被剪空则自身也不返回**——否则菜单里会出现点不开的空目录。
     *
     * ## 安全纪律（必须知道）
     *
     * **菜单树不是安全边界。** 这里的剪枝只是 UI 收敛——被隐藏的菜单仍可通过 URL 直接访问。
     * 真正的边界永远是接口上的 `@PreAuthorize`。任何"前端藏了按钮所以安全"的想法都是错的。
     *
     * @param authorities null = **不剪枝**（角色配置树走这条）
     */
    private fun buildTree(nodes: List<ResourceNode>, authorities: Set<String>?): List<ResourceNode> {
        val byParent = nodes.groupBy { it.parentCode }

        fun build(node: ResourceNode): ResourceNode? {
            if (authorities != null && !keepsItself(node, authorities)) return null

            val children = byParent[node.code].orEmpty()
                .sortedWith(compareBy({ it.sort }, { it.code }))
                .mapNotNull { build(it) }

            // 目录子树被剪空 ⇒ 目录本身也不返回（菜单里不该出现点不开的空目录）。
            // 只对目录做这条：菜单没有子节点是正常的（它可能一个按钮都没配）。
            if (authorities != null && node.type == ResourceType.DIRECTORY && children.isEmpty()) return null

            return node.copy(children = children)
        }

        return nodes.filter { it.parentCode == null }
            .sortedWith(compareBy({ it.sort }, { it.code }))
            .mapNotNull { build(it) }
    }

    /** 单个节点自身是否通过剪枝（不含"目录子树为空"那条，那要看完子节点才知道）。 */
    private fun keepsItself(node: ResourceNode, authorities: Set<String>): Boolean = when (node.type) {
        // 目录先放行，是否保留由子树决定
        ResourceType.DIRECTORY -> true
        // 菜单：下线开关优先，再看权限码（null = 登录即可见）
        ResourceType.MENU -> node.visible && (node.permissionCode == null || node.permissionCode in authorities)
        // 按钮：必须有码且在权限集内（`ResourceTreeRules` 已保证按钮一定有码）
        ResourceType.BUTTON -> node.permissionCode in authorities
    }
}
