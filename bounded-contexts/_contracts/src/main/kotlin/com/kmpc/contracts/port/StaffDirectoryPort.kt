package com.kmpc.contracts.port

import com.kmpc.contracts.vo.TenantStatus

/*
 * ── 员工目录端口（identity ↔ staffing，context-map C8，staffing 供应） ──────
 *
 * 2026-09-18 起**不再是 mock**：staffing 交付后由 `StaffDirectoryQueryService` 真实实现，
 * 身份侧对它的依赖是**硬依赖**（没有它就无法回答"这个账号能进哪些租户、在租户里是谁"），
 * 因此组合根缺实现时**启动即失败**，而不是退化成"任何账号都进不去"。
 */

/**
 * 员工目录端口（identity-access ↔ staffing 的 ACL 端口，context-map C8，staffing 供应）。
 *
 * 消费方 identity-access 的强依赖（**登录与每请求鉴权的关键一环**）：
 * - [findWorkspaces]：登录成功后列出可进入的工作空间（登录响应里给客户端选）；
 * - [employeeOf]：**每个租户范围请求**用它回答两件事——"这个账号在这个租户里是谁"（员工）
 *   与"他持有哪些角色"（角色 code，权限码由 identity 的角色目录解析）。
 *
 * ## 为什么"是谁"没有歧义，因此没有候选清单
 *
 * 产品口径：**同一账号在同一租户下最多只有一条有效员工关系**（历史已注销关系保留但不算数）。
 * 因此 `(accountId, tenantId)` 直接决定唯一员工，不需要"歧义时让用户选择"这一步——
 * 早期设计里的 `resolveSubject(...): List<SubjectRef>` 正是为那个不存在的歧义准备的，已删除。
 *
 * ## 返回角色 code 而不是权限码
 *
 * 权限码目录属 identity（[RoleCatalogPort] 的反方向）：staffing 只回答"他持有哪些角色"，
 * 由 identity 把角色 code 展开成权限码。这样 staffing 不必知道权限码集合，
 * 也不会出现"两个上下文各存一份权限码"的漂移。
 */
interface StaffDirectoryPort {

    /**
     * 账号可进入的工作空间清单（登录后选择用）。
     *
     * 只列**租户状态为 ACTIVE** 的工作空间；顺序稳定（按租户 id 升序），便于前端与测试断言。
     */
    fun findWorkspaces(accountId: Long): List<WorkspaceBrief>

    /**
     * 账号在某租户下的员工关系（有效关联 + 在职员工）；没有则返回 `null`。
     *
     * **返回 null 是正常状态**（该账号进不了这个租户），不是错误：调用方（identity 的
     * 租户范围鉴权）据此拒绝请求。刻意不抛异常——"账号没有这个租户的访问权"是每请求路径上
     * 的高频判定，用异常表达会让日志里全是"错误"，真错误反而被淹没。
     *
     * 供应方**必须只认有效关联**：已注销的关联（离职、换人）不得返回，
     * 否则离职员工仍能凭历史关联进入租户。
     */
    fun employeeOf(accountId: Long, tenantId: Long): EmployeeRef?

    /** 用已完成准入的员工 id 在当前租户内重验员工状态。 */
    fun recheckEmployee(accountId: Long, tenantId: Long, employeeId: Long): EmployeeRef? =
        employeeOf(accountId, tenantId)?.takeIf { it.employeeId == employeeId }

    /**
     * 这些角色下是否有**生效授予**（角色退役前置）。
     *
     * 参数是角色 **code** 而不是角色 id：角色 id 是租户分表内的局部主键（雪花 id），
     * 跨上下文传 id 只会逼供应方做一次"id → code"的解析查询；而 code 本来就是
     * 跨上下文引用角色的自然键（蓝图不变量：code 在 `(tenantId, code)` 内唯一）。
     */
    fun hasActiveGrants(roleCodes: Collection<String>): Boolean

    /** 某角色的生效授予数（角色 `retire()` 守卫）。参数同 [hasActiveGrants]：角色 code。 */
    fun countActiveGrants(roleCode: String): Long
}

/**
 * 可进入的工作空间快照。
 *
 * 带上"在里面的员工是谁"（[employeeId] / [employeeName]）与所属单位名（[unitName]）：
 * 登录响应要能让客户端显示"以谁的身份进入哪个租户"，而这两条信息只有供应方知道。
 * 单位名是**读侧装配**的展示字段（不落库，随组织改名而变）。
 *
 * ## 员工身份为什么是可空的（2026-10 平台管理员）
 *
 * [employeeId] / [employeeName] 为 null 只表示一件事：**这条工作空间不是员工关系**，
 * 而是平台管理员的租户范围（见 [platformAdmin]）。两种情况刻意不共用一套字段：
 *
 * - 员工关系路径（`StaffDirectoryQueryService.findWorkspaces`）**保证非空**——
 *   关联指向的员工不会被删除（离职是状态变更，不是删除）。
 * - 平台管理员路径**恒为空**：他在租户里可能根本没有员工档案，而"给一个不存在的员工
 *   id 填 0 或假值"会让错误事实顺着审计字段流出去（比留空危险得多）。
 *
 * [tenantStatus] 为 null 的历史口径已被取代（现在两条路径都填）：
 * 它是**准入事实**而不是展示字段，客户端要据此说明"这个租户正在入驻中/已停用"。
 */
data class WorkspaceBrief(
    val tenantId: Long,
    val tenantName: String,
    /**
     * 该账号在本租户下对应的**在职员工** id；平台管理员且无员工档案时为 null。
     *
     * ⚠️ 登录路径**不做**逐租户的员工解析（那是 N 次租户分表读）：平台管理员的工作空间
     * 只给出租户，真实员工身份在他真正进入某个租户时按请求解析（见 `TenantAccessService`）。
     */
    val employeeId: Long? = null,
    /** 员工姓名（展示用）；平台管理员且无员工档案时为 null。 */
    val employeeName: String? = null,
    /** 员工所属单位名（总部或校区；展示用）。 */
    val unitName: String? = null,
    /**
     * 这条工作空间是否来自**平台管理员**身份（而不是员工关系）。
     *
     * 客户端据此显示"平台管理员"而不是"（空姓名）"，并知道"进入后拥有的权限
     * 与租户管理员等价"。
     */
    val platformAdmin: Boolean = false,
    /**
     * 租户当前状态（准入事实，见 [com.kmpc.contracts.vo.TenantStatus]）。
     *
     * 员工关系路径恒为 `ACTIVE`（非 ACTIVE 的租户根本不会被列出来）；
     * 平台管理员路径会带出 ONBOARDING/SUSPENDED——它们**可以进入**，
     * 但客户端应当把它显示出来（`CLOSED` 不出现：进不去）。
     */
    val tenantStatus: TenantStatus? = null,
    /** 账号在该租户下拥有的身份集合（STAFF / PARENT）。 */
    val identities: List<TenantIdentity> = listOf(TenantIdentity.STAFF),
)

/**
 * 账号在某租户下的员工关系快照（每请求鉴权用）。
 *
 * 只有**在职**员工才会被返回；`roleCodes` 是该员工当前持有的角色 code（可能为空集：
 * 刚入职尚未授权是正常状态，此时他能进这个租户、但没有任何功能权限）。
 */
data class EmployeeRef(
    /** 员工 id（`租户 id + 5 位员工序号`）。 */
    val employeeId: Long,
    /** 员工姓名（展示/审计用）。 */
    val displayName: String,
    /** 员工所属单位 id（总部或校区）。 */
    val unitId: Long,
    /** 员工当前持有的角色 code 集合。 */
    val roleCodes: Set<String>,
)
