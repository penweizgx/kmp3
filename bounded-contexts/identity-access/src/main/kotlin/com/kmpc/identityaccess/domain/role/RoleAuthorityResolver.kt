package com.kmpc.identityaccess.domain.role

import org.slf4j.LoggerFactory

/**
 * 权限码解析结果（单个角色）。
 *
 * @param codes 该角色本次贡献的权限码（引用态＝模板当前码集合；定制/自建态＝本地码；退役＝空集）
 * @param source 这些码**从哪来**。它同时是读模型（RM4 的 `effectiveCodeSource`）需要的标注：
 *   "界面显示有权限、实际 403"这类不一致的根因往往就是来源标注与解析分支用了两套判据，
 *   因此两者共用本枚举。
 */
data class RoleAuthority(val codes: Set<String>, val source: RoleAuthoritySource)

/** 单个角色有效权限码的来源（与 [RoleAuthorityResolver.resolveOne] 的分支一一对应）。 */
enum class RoleAuthoritySource {
    /** 本地码：自建态与定制态共用（两者的区别由 `role.resourceOrigin` 表达，不在这里重复）。 */
    LOCAL,

    /** 引用态的模板**显式**码集合（`p_role_template_resource`）。 */
    TEMPLATE_DECLARED,

    /** 引用态的**规则式全集**：当次解析时资源目录里全部 `tier = TENANT` 的码。 */
    TEMPLATE_ALL_TENANT_CODES,

    /** 引用态但**模板行缺失**：空集（fail-closed），已在日志里 WARN。 */
    EMPTY_TEMPLATE_MISSING,

    /**
     * 角色已退役：不参与解析（R-INV-12），空集。
     *
     * 蓝图 §四 的分支表把退役写成"跳过"（因此没有输出），本枚举是它**在 RM4 展示侧的投影**：
     * 租户在角色目录里要能看到"这个角色退役了，所以它现在不产生任何权限"，
     * 而不是看到一份"有效权限为空"的不明所以的行。
     */
    RETIRED,
}

/**
 * 无状态权限解析策略：按序判定 退役 → 自建/未迁移 → 定制 → 引用态（模板缺失 fail-closed）。
 * 不缓存、不做目录过滤、退役模板仍可解析，`tenantPermissionCodes` 须来自内存 `ResourceTree`。
 * 详见 `docs/backend/design-notes/identity-access.md` 与 `docs/backend/ddd-modeling-v4/identity/domain-aggregates.md`。
 */
object RoleAuthorityResolver {

    private val log = LoggerFactory.getLogger(RoleAuthorityResolver::class.java)

    /**
     * 解析：多个角色 → 一个**去重且有序**的权限码集合。
     *
     * @param roles 员工持有的角色（可包含退役角色：它们在分支 1 被跳过）
     * @param templates 模板标识 → 模板；**只需要装引用态角色用到的那些**（见 [referencedTemplateCodes]）
     * @param tenantPermissionCodes 当次请求"目录里全部 `tier = TENANT` 的码"（内存目录现取，0 次 DB）
     */
    fun resolve(
        roles: List<Role>,
        templates: Map<String, RoleTemplate>,
        tenantPermissionCodes: Set<String>,
    ): Set<String> {
        val authorities = sortedSetOf<String>()
        roles.forEach { role ->
            authorities += resolveOne(role, templates[role.templateCode], tenantPermissionCodes).codes
        }
        return authorities
    }

    /**
     * 解析单个角色（供读模型 RM4 标注 `effectiveCodeSource` 用）。
     *
     * @param template 该角色引用的模板；**自建态传 null**。引用态传 null 表示"模板行缺失"，
     *   走 fail-closed 分支——两种 null 不会混淆：是否走模板分支由 `role.templateCode` 决定。
     */
    fun resolveOne(
        role: Role,
        template: RoleTemplate?,
        tenantPermissionCodes: Set<String>,
    ): RoleAuthority {
        // ① 退役角色不参与解析（R-INV-12）：退役是真正生效的动作，不是标记
        if (role.status == RoleStatus.RETIRED) {
            return RoleAuthority(emptySet(), RoleAuthoritySource.RETIRED)
        }

        // ② 自建态（含未迁移的旧内置角色，MG-1：继续按本地码解析＝今天的行为）
        if (role.templateCode == null) {
            return RoleAuthority(role.localResourceCodes, RoleAuthoritySource.LOCAL)
        }

        // ③ 定制态：本地码就是有效码
        if (role.customized) {
            return RoleAuthority(role.localResourceCodes, RoleAuthoritySource.LOCAL)
        }

        // ④ 引用态：现取模板当前码集合（本地码**不参与**，即使行里还留着 MC1 的旧码）
        if (template == null) {
            log.warn(
                "引用态角色 {} 的模板 {} 读取不到（模板行缺失）：本次解析对它返回空集（fail-closed）。" +
                    "刻意不回退读本地遗留码——那是 MC1 迁移保留的回滚依据，可能是一份过期快照。" +
                    "排查：确认 p_role_template 里该模板是否存在、启动登记是否失败。",
                role.code,
                role.templateCode,
            )
            return RoleAuthority(emptySet(), RoleAuthoritySource.EMPTY_TEMPLATE_MISSING)
        }

        // 码集合的取值与"MC1 迁移判定"共用同一处表达（`RoleTemplate.currentCodes`）：
        // 解析出的权限与迁移时用来比对的模板码必须是同一个答案，否则迁移会静默改权。
        val source = when (template.codeSet) {
            is RoleTemplateCodeSet.Explicit -> RoleAuthoritySource.TEMPLATE_DECLARED
            RoleTemplateCodeSet.AllTenantCodes -> RoleAuthoritySource.TEMPLATE_ALL_TENANT_CODES
        }
        return RoleAuthority(template.currentCodes(tenantPermissionCodes), source)
    }

    /**
     * 这些角色**需要读哪几个模板行**（第 ③ 步的「读哪些」判定）。
     *
     * 它与 [resolveOne] 的分支 1/3/4 **必须同源**：只有"参与解析的引用态角色"才需要模板行，
     * 定制态/自建态/退役角色一个都不需要。写成独立一处是为了让调用方一次 `IN` 批查就够
     * （蓝图 §9.3 第 ③ 步：「一次覆盖全部引用态角色、不得 N+1」），
     * 也避免"多读了几个模板"与"少读了一个模板"（后者会静默变成空集 + WARN）。
     */
    fun referencedTemplateCodes(roles: List<Role>): Set<String> =
        roles.filter { it.status == RoleStatus.ACTIVE && it.isTemplateReferenced }
            .mapNotNull { it.templateCode }
            .toSortedSet()
}
