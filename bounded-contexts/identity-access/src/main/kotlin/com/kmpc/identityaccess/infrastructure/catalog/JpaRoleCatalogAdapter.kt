package com.kmpc.identityaccess.infrastructure.catalog

import com.kmpc.contracts.port.RoleCatalogPort
import com.kmpc.identityaccess.application.port.RoleRepository
import com.kmpc.identityaccess.domain.role.RoleStatus

/**
 * `RoleCatalogPort` 的真实实现（供应方 = identity-access）。
 *
 * 薄适配器：把"这些 code 里哪些存在 / 哪些不可手工授予"翻译成角色仓储的查询，
 * 不含任何业务判定。角色目录与权限码归本上下文所有（`t_role` + `t_role_resource`），
 * 因此这两个答案只能由本上下文给出。
 *
 * 必须在**租户上下文**内调用（`t_role` 是租户分表）：缺上下文时平台的 SQL 改写会
 * 抛 `TenantContextMissingException`——期望行为，静默按模版表读会变成跨租户读。
 *
 * ## 退役角色不算"存在"（2026-10-03，UC-Q-06 的边界补充）
 *
 * `RETIRED` 的角色**不产生任何权限**（解析路径的第一条分支就是跳过它）。
 * 若仍按"存在"回答，授予守卫会放行一个永远不产生权限的角色——
 * 表现为"被授了角色却什么也做不了"，正是本端口 KDoc 要拦的失败模式。
 * 因此下面两个查询都只认 `ACTIVE` 行：退役的角色在授予语义上等于"不存在"。
 */
class JpaRoleCatalogAdapter(
    private val roles: RoleRepository,
) : RoleCatalogPort {

    override fun existingRoleCodes(roleCodes: Collection<String>): Set<String> {
        if (roleCodes.isEmpty()) return emptySet()
        return roles.findAllByCodes(roleCodes)
            .filter { it.status == RoleStatus.ACTIVE }
            .map { it.code }
            .toSet()
    }

    /**
     * 这些 code 里**不可手工授予**的那些。
     *
     * 只认 `isAssignable = false` 的角色（三类内置教师角色）：它们由任教关系派生，
     * 手工授予会出现"有角色但没有任教段"的人（见 `Role.isAssignable` 的 KDoc）。
     * 教师角色即便引用了模板、处于引用态，`isAssignable` 仍是 `false`——本判定与三态无关。
     *
     * 查不到的角色**不在这里报错**：调用方（staffing 的授权命令）会先查存在性，
     * 拿到的错误是"角色 code 不存在"（30007）而不是"不可授予"（30013）——
     * 后者对"拼错了一个 code"这种输入错误是误导。退役角色同理（已被存在性判定挡在门外）。
     */
    override fun nonAssignableRoleCodes(roleCodes: Collection<String>): Set<String> {
        if (roleCodes.isEmpty()) return emptySet()
        return roles.findAllByCodes(roleCodes)
            .filter { it.status == RoleStatus.ACTIVE }
            .filterNot { it.isAssignable }
            .map { it.code }
            .toSet()
    }
}
