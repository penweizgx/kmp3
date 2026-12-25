package com.kmpc.identityaccess.domain.role

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.platform.domain.requireInvariant

/**
 * 本次允许绑定的权限码集合（角色定义/变更时的**输入约束**）。
 *
 * ## 为什么它是一个值对象，而不是继续用静态的 `PermissionCatalog.requireKnown`
 *
 * 目录原先是一个 `object`（编译期常量），聚合可以直接读它。改成"各上下文声明 + 启动时合并"
 * 之后，目录成了**运行时事实**——而领域层不能依赖运行时基础设施（它要能脱离 Spring 单独测试，
 * ArchUnit 的 `domainMustNotDependOnFrameworks` 与分层规则都强制这一点）。
 *
 * 于是把约束**作为参数传进聚合**：聚合仍然守着"只能引用目录内的码、且非空"这条不变量，
 * 只是"目录长什么样"由调用方（application 层，从资源目录构造）给。
 * 这与 `Role.define` 本来就在接收 `resourceCodes` 是同一个形状——事实从外部来，规则留在内部。
 *
 * ## 为什么把 tier 校验也放在这里
 *
 * "租户角色不得绑定平台层权限码"是**角色侧的规则**，不是目录侧的规则：
 * 平台层的码本身完全合法（它们将来要给运营角色用），只是**不能给租户角色**。
 * 放在这里，`define` 与 `changeResources` 两条路径自动都受保护——分开写就会漏掉一条，
 * 而漏掉的那条正是提权入口。
 */
data class BindablePermissions(
    /** 允许绑定的权限码（`tier = TENANT` 的全部码）。 */
    private val tenantCodes: Set<String>,
    /** 明确**不允许**绑定的权限码（`tier = PLATFORM`）。用于给出点名到具体码的报错。 */
    private val platformCodes: Set<String>,
) {

    /**
     * 校验并归一化权限码集合。
     *
     * 三条守卫，顺序刻意固定（先"非空"、再"存在"、最后"层级"）：
     * 越靠前的错越基础，"这个码根本不在目录里"比"这个码层级不对"更值得先说。
     *
     * @throws com.kmpc.platform.domain.InvariantViolationException 任一守卫不满足
     */
    fun normalize(codes: Collection<String>): Set<String> {
        requireInvariant(codes.isNotEmpty(), "角色至少需要绑定一个权限码")
        val normalized = codes.map { it.trim() }.filter { it.isNotEmpty() }.toSortedSet()
        requireInvariant(normalized.isNotEmpty(), "角色至少需要绑定一个权限码")

        val unknown = normalized.filterNot { it in tenantCodes || it in platformCodes }
        requireInvariant(unknown.isEmpty(), "权限码不在目录内：$unknown")

        val crossTier = normalized.filter { it in platformCodes }
        requireInvariant(
            crossTier.isEmpty(),
            "这些权限码属于平台层，租户角色不能绑定：$crossTier",
        )
        return normalized
    }

    /** 权限码是否可绑定（供调用方预检查，避免用异常做流程控制）。 */
    fun canBind(code: String): Boolean = code in tenantCodes

    /**
     * 指定**层级**的权限码是否可绑定（2026-10-03 新增）。
     *
     * `RoleTemplate` 的显式码集合要"层级与模板的 `tier` 一致"（T-INV-4），而模板可能声明
     * `tier = PLATFORM`（总控角色模板，Phase 4.4）——那种模板的合法码恰恰是 [canBind] 会拒绝的
     * 平台层码。因此判定必须带上层级，而不是复用"租户层可绑定"这一条。
     */
    fun canBind(code: String, tier: PermissionTier): Boolean = code in codesOf(tier)

    /** 指定层级的全部权限码。 */
    fun codesOf(tier: PermissionTier): Set<String> = when (tier) {
        PermissionTier.TENANT -> tenantCodes
        PermissionTier.PLATFORM -> platformCodes
    }

    companion object {

        /**
         * 从资源树构造：租户层与平台层各取一份。
         *
         * 只认**有权限码的节点**（目录没有码），且同一码出现在多个节点上时按集合去重——
         * 今天一个码只挂一个节点（一个行为一个码），但去重让"将来某个码被两个按钮共用"
         * 不会变成一个错误。
         */
        fun fromResources(nodes: List<ResourceNode>): BindablePermissions {
            val withCode = nodes.filter { it.permissionCode != null }
            return BindablePermissions(
                tenantCodes = withCode.filter { it.tier == PermissionTier.TENANT }
                    .mapNotNull { it.permissionCode }.toSet(),
                platformCodes = withCode.filter { it.tier == PermissionTier.PLATFORM }
                    .mapNotNull { it.permissionCode }.toSet(),
            )
        }
    }
}
