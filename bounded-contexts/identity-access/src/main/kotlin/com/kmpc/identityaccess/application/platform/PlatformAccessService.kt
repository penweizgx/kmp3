package com.kmpc.identityaccess.application.platform

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.identityaccess.application.port.PlatformOperatorRepository
import com.kmpc.identityaccess.domain.role.ResourceTree

/**
 * 平台管理员身份与权限的唯一解析入口（`PlatformOperatorDirectoryPort` 数据源）。
 * 每请求直查 `p_platform_operator`（不缓存），权限码直接取内存资源树对应层全集以避免存量快照漂移。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
class PlatformAccessService(
    private val operators: PlatformOperatorRepository,
    private val resourceTree: ResourceTree,
) {

    /**
     * 该账号是否是**生效的**平台管理员。
     *
     * 每请求调用一次（`JwtAuthenticationFilter`），登录/刷新时各一次。
     * 未知的 `role_code` 由 `PlatformOperator.isPlatformAdmin` 判为 false（fail-closed）。
     */
    fun isOperator(accountId: Long): Boolean =
        operators.findEnabledByAccountId(accountId).any { it.isPlatformAdmin }

    /**
     * 该账号是否持有指定的**平台能力/角色标识**（`PlatformOperatorDirectoryPort` 的语义）。
     *
     * 判定规则有两条，都与 `PlatformRoleCodes` 的取舍一致：
     *
     * 1. **精确匹配**：某条生效授权的 `role_code` 就是这个标识
     *    （将来要最小权限时，直接授予 `platform:role-template:manage` 这样的能力码即可，
     *    不必新建角色）；
     * 2. **伞形匹配**：`platform-admin` 是"**全部平台能力**"的角色，
     *    因此持有它时对**任何**平台能力标识都为真。
     *
     * ## 为什么伞形匹配不做"标识必须在资源目录里"的白名单校验
     *
     * 今天平台层码只覆盖入驻与租户清单（6 条），而总控迁移端点问的是
     * `platform:role-template:manage`——它**尚未登记**为资源节点（V4 的 SD-3 明确记着这件事）。
     * 若要求"必须已登记"，平台管理员会在这个端点上被判成"没有能力"，
     * 而那恰恰是 Phase 4.4 要打开的入口。
     *
     * 反过来（伞形匹配任意标识都为真）的安全性由**调用方的稀有性**保证：今天的调用点只有
     * `PlatformRoleMigrationController`，传的是常量；且能持有 `platform-admin` 的账号
     * 本来就已经拥有全部平台能力——不会因为一个拼错的标识而多得到什么。
     * 将来若出现"传错标识 ⇒ 意外放行"的真实风险，正确的修法是先把那个标识登记成资源节点，
     * 再在这里加白名单校验，而不是反过来。
     */
    fun hasPlatformRole(accountId: Long, roleCode: String): Boolean =
        operators.findEnabledByAccountId(accountId).any { grant ->
            // 伞形角色（platform-admin）= 全部平台能力；否则要求精确匹配。
            grant.isPlatformAdmin || grant.roleCode == roleCode
        }

    /**
     * 平台管理员**进入某个租户后**拥有的权限码：租户层全集。
     *
     * 与内置租户管理员角色的推导**同一条规则**（`ResourceTree.permissionCodesOfTier`），
     * 因此"平台管理员在租户里与租户管理员等价"是一条被代码结构守住的不变量，
     * 而不是两处各写一遍、会悄悄漂移的约定。
     */
    fun tenantScopeAuthorities(): Set<String> =
        resourceTree.permissionCodesOfTier(PermissionTier.TENANT)

    /**
     * 平台管理员**没有租户上下文时**拥有的权限码：平台层全集。
     *
     * 为什么需要这一支：平台级端点（租户清单、入驻编排）天然**没有** `X-Tenant-Id`——
     * 发起"开通租户"时那个租户还不存在。而 `@PreAuthorize("hasAuthority('platform:…')")`
     * 只看 `AccountPrincipal.authorities`，若这一支为空，平台管理员会**被自己的平台端点拒之门外**。
     *
     * 反过来说：普通账号在无租户上下文时 authorities 恒为空集，因此这些端点对他们是 403。
     */
    fun platformScopeAuthorities(): Set<String> =
        resourceTree.permissionCodesOfTier(PermissionTier.PLATFORM)
}
