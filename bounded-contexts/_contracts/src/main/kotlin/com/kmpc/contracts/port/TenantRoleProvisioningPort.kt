package com.kmpc.contracts.port

/*
 * ── 租户内置角色的开通端口（staffing → identity，identity 供应） ─────────────
 *
 * 方向与 [RoleCatalogPort] 相同（都是"staffing 问 identity 关于角色的事"），但性质不同：
 * 那个是**只读查询**，这个是**开通动作**。分开的理由是调用时机与失败语义完全不同——
 * 只读查询在每次建档时都要问一遍，开通只在入驻时发生一次。
 */

/**
 * 租户内置角色开通端口（staffing 入驻订阅方消费，identity-access 供应），确保幂等开通并返回角色 code。
 * 自举顺序与供应方契约见 `docs/backend/design-notes/contracts.md` §1.8 与 ADR-0008。
 */
interface TenantRoleProvisioningPort {

    /**
     * 确保某租户的内置管理员角色存在，返回其角色 code。
     *
     * 调用方**必须**已经建立该租户的租户上下文（角色是租户表 `t_role_<tenantId>` 的数据）。
     */
    fun ensureTenantAdminRole(tenantId: Long): String

    /**
     * 确保某租户的**三类内置教师角色**存在，返回它们的角色 code（2026-09-22 新增）。
     *
     * ## 为什么与管理员角色分开成两个方法
     *
     * 调用时机不同：
     * - 管理员角色在**入驻时**开通（每个租户都需要，是自举入口）；
     * - 教师角色在**首次分配任教时**开通（懒开通）——存量租户不会重新入驻，
     *   只靠入驻路径会让它们永远拿不到教师角色（表现为"班主任登录后零权限"）。
     *
     * 合成一个"开通全部内置角色"的方法，要么让入驻路径白建三个用不上的角色，
     * 要么让懒开通路径每次都要多查一遍管理员角色。
     *
     * ## 供应方的契约（与 [ensureTenantAdminRole] 一致，另加两条）
     *
     * - **幂等**：三个角色各自"已存在即返回"，可安全重复调用；
     * - **`builtin = true` 且 `is_assignable = false`**：前者保护角色本身不被修改/退役，
     *   后者挡住"手工授予"（需求 6：只能通过加入班级获得）。漏传 `is_assignable`
     *   的后果是管理员可以用 `/roles/grant` 直接授出班主任角色，从而绕过任教关系；
     * - **权限码取最小集**：教师的能力来自**任教派生**，不是来自这个角色的资源码。
     *
     * 调用方**必须**已经建立该租户的租户上下文。
     */
    fun ensureTeacherRoles(tenantId: Long): TeacherRoleCodes

    /** 在租户事务开始前读取公共模板，返回在租户事务内执行的开通动作。 */
    fun prepareTeacherRoles(tenantId: Long): () -> TeacherRoleCodes = { ensureTeacherRoles(tenantId) }
}

/**
 * 三类内置教师角色的 code（由供应方返回，调用方不得硬编码字面量）。
 *
 * 为什么返回三个具名 code 而不是 `Map<TeachingType, String>`：这个类型在 `_contracts` 里，
 * 而 `TeachingType` 也在 `_contracts`（`vo` 包），用 Map 并不会引入额外依赖。
 * 但具名属性让调用点的意图更直白（`codes.headTeacher` vs `codes[HEAD_TEACHER]`），
 * 且新增第四类教师时是**编译期**的破坏（要加属性），而不是运行期的 map key 缺失。
 */
data class TeacherRoleCodes(
    /** 班主任老师。 */
    val headTeacher: String,
    /** 普通老师。 */
    val teacher: String,
    /** 生活老师。 */
    val lifeTeacher: String,
) {
    /** 三个 code 的集合（校验"这些 code 属于内置教师角色"时用）。 */
    val all: Set<String> get() = setOf(headTeacher, teacher, lifeTeacher)
}
