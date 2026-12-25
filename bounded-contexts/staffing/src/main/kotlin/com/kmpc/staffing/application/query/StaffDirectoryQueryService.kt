package com.kmpc.staffing.application.query

import com.kmpc.contracts.port.EmployeeRef
import com.kmpc.contracts.port.StaffDirectoryPort
import com.kmpc.contracts.port.StructureQueryPort
import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.contracts.port.WorkspaceBrief
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.staffing.domain.port.EmployeeAccountLinkRepository
import com.kmpc.staffing.domain.port.EmployeeRepository
import com.kmpc.staffing.domain.port.TenantContextScope

/**
 * `StaffDirectoryPort` 的真实实现（供应方 = staffing）。
 *
 * ## 它回答的三个问题（identity 的登录与每请求鉴权要用）
 *
 * 1. [findWorkspaces]：**这个账号能进哪些租户**——登录响应里列出，单个直接进、多个由用户选择。
 * 2. [employeeOf]：**这个账号在这个租户里是谁、持有哪些角色**——每请求鉴权用它，
 *    因此它只认**有效关联 + 在职员工**（离职员工进不去，这正是"撤权立刻生效"的一半）。
 * 3. [hasActiveGrants] / [countActiveGrants]：某角色 code 是否还有在职员工持有
 *    （identity 的角色退役前置）。
 *
 * ## 为什么"工作空间"必须来自关联表而不是租户表
 *
 * 账号与租户之间**没有**直接关系：唯一的关系是"这个账号关联了那个租户里的某个员工"。
 * 按 `p_tenant` 列出全部 ACTIVE 租户是错的——那会让任何注册过的账号看到所有租户。
 * 因此工作空间清单 = 该账号的**有效员工关联**，一个不多一个不少。
 *
 * ## 租户上下文的处理（本类最容易写错的地方）
 *
 * 关联表是平台表（不需要租户上下文），而员工与组织节点在租户分表里（**需要**）。
 * 因此 [findWorkspaces] 对每条关联显式进入该租户上下文再读员工/单位名——
 * 不这么做会在第一个租户上抛 `TenantContextMissingException`（快速失败，不会静默读错表）。
 */
open class StaffDirectoryQueryService(
    private val links: EmployeeAccountLinkRepository,
    private val employees: EmployeeRepository,
    private val structure: StructureQueryPort,
    private val tenantView: TenantViewPort,
    private val tenantScope: TenantContextScope,
) : StaffDirectoryPort {

    /**
     * 账号可进入的 `ACTIVE` 工作空间清单（按租户 id 升序，显式填充 `tenantStatus = ACTIVE`）。
     * 采用批量装配：租户快照恒 1 次 + 按租户分组批量查节点（总往返下界 `2N + 2`）。详见 `docs/backend/design-notes/staffing.md`。
     */
    override fun findWorkspaces(accountId: Long): List<WorkspaceBrief> {
        val links = links.findActiveByAccount(accountId)
        if (links.isEmpty()) return emptyList()

        // ① 租户快照整批一次问：取代"每个关联各一次 statusOf + nameOf"（2N → 1）。
        //    只问被关联到的租户，而不是像平台管理员那样问全部租户：
        //    否则每次登录的开销会绑到平台租户总数上（见 TenantViewPort.briefsOf 的 KDoc）。
        val tenants = tenantView.briefsOf(links.map { it.tenantId })

        // ② 先按"能进"筛掉非 ACTIVE（或查无此租户）的关联，**按租户 id 升序排**，
        //    再**按租户分组**：分组是"批量"落地的地方——同一租户下的多条关联共用
        //    一次节点批量与一次租户上下文，因此组织端口的调用次数只随**租户数**增长，
        //    不再随**关联数**增长（`WorkspaceAssemblyQueryCountTest` 钉住这条不变式）。
        //    顺序与改造前逐字一致：改造前也是先过滤 status、再 sortedBy；
        //    `groupBy` 保序（LinkedHashMap）+ 组内保序 ⇒ 输出仍是"按租户 id 升序，
        //    同租户内保持仓储返回顺序"。
        return links
            .mapNotNull { link ->
                val tenant = tenants[link.tenantId] ?: return@mapNotNull null
                if (tenant.status != TenantStatus.ACTIVE) null else link
            }
            .sortedBy { it.tenantId }
            .groupBy { it.tenantId }
            .flatMap { (tenantId, tenantLinks) ->
                val tenant = tenants.getValue(tenantId)
                // 关联表是平台表（无需上下文），员工与组织节点在租户分表里（**需要**）。
                // 不这么做会在第一个租户上抛 TenantContextMissingException（快速失败，不会静默读错表）。
                tenantScope.runWith(tenantId) {
                    val resolved = tenantLinks.map { it to employees.findById(it.employeeId) }
                    // ③ 该租户下**全部**关联用到的单位名字一次问清（不是每条关联问一次）。
                    //    缺失语义与逐条点查逐字一致：映射里没有 ⇒ null。
                    val nodes = structure.nodeBriefs(resolved.mapNotNull { (_, employee) -> employee?.unitId })
                    resolved.map { (link, employee) ->
                        WorkspaceBrief(
                            tenantId = link.tenantId,
                            // 改造前这里是 `tenantView.nameOf(...) ?: link.tenantId.toString()`，
                            // 而那个回退**从来不会生效**：`nameOf` 返回 null 只在"租户不存在"时，
                            // 而这种关联在上面已经被筛掉了（`statusOf` 同样会返回 null）。
                            // 批量快照把两件事合成一次调用后，`TenantBrief.name` 是非空列
                            // （`p_tenant.name` NOT NULL），编译器也会告诉你这个 `?:` 是死代码。
                            tenantName = tenant.name,
                            // 员工一定存在：关联指向的员工不会被删除（离职是状态变更，不是删除）。
                            // 用空串兜底而不是抛异常，是为了让"数据坏了"表现为一条可见的异常工作空间，
                            // 而不是让整个登录请求 500（用户连别的租户都进不去）。
                            employeeId = employee?.id ?: link.employeeId,
                            employeeName = employee?.name ?: "",
                            unitName = employee?.let { nodes[it.unitId]?.name },
                            // 不是平台管理员的工作空间：这条路径的前提就是"有员工关系"。
                            platformAdmin = false,
                            tenantStatus = tenant.status,
                        )
                    }
                }
            }
    }

    /**
     * 账号在某租户下的员工关系（每请求鉴权用）。
     *
     * ## 三条判定，缺一不可
     *
     * 1. **有有效关联**（`active_flag = 1`）：已注销的历史关联不算数——
     *    否则离职/换人之后，旧账号仍能进入租户；
     * 2. **员工在职**：关联与员工状态是两处数据（注销会同时作废关联，这是双保险），
     *    只信关联等于把"注销流程漏了一步"变成越权入口；
     * 3. **返回角色 code**：调用方（identity）据此展开权限码。
     *
     * ## `roleCodes` 含**派生角色**（2026-09-22 v3 的关键点）
     *
     * 返回的是 `effectiveRoleCodes()` = 显式授予 ∪ 任教派生。原因很直接：本方法是权限解析的
     * **唯一输入**（`TenantAccessService` 拿它的 `roleCodes` 去查角色目录展开权限码），
     * 若不含派生角色，班主任/任课老师登录后**拿不到任何班级相关权限**——
     * 需求"通过加入班级获取角色"就落空了。
     *
     * 派生只算**开放**任教段（`Employee.derivedRoleCodes`）：带完班不再持有该角色，
     * 因此"解除任教 → 权限立刻失效"这条性质仍然成立（`TenantAccessService` 每请求现算、不缓存）。
     *
     * 返回 `null` 表示"进不了这个租户"，是**正常状态**而不是错误（见端口 KDoc）。
     */
    override fun employeeOf(accountId: Long, tenantId: Long): EmployeeRef? {
        val link = links.findActiveByAccountAndTenant(accountId, tenantId) ?: return null
        return recheckEmployee(accountId, tenantId, link.employeeId)
    }

    override fun recheckEmployee(accountId: Long, tenantId: Long, employeeId: Long): EmployeeRef? =
        tenantScope.runWith(tenantId) {
            val employee = employees.findById(employeeId) ?: return@runWith null
            if (employee.resigned) return@runWith null
            EmployeeRef(
                employeeId = employee.id,
                displayName = employee.name,
                unitId = employee.unitId,
                roleCodes = employee.effectiveRoleCodes(),
            )
        }

    /**
     * 这些角色 code 下是否还有**在职**员工持有（退役前置）。
     *
     * ⚠️ 只算**显式授予**，**不含**任教派生——这是与 [employeeOf] 的**刻意不对称**：
     * 本方法服务的是"角色能不能退役"，而三类教师角色是 `builtin = true`
     * （本来就不可退役，`Role.retire` 的守卫会先拦下），
     * 把派生角色算进来只会让"带班的老师"无谓地阻塞某个自定义角色的退役判定。
     */
    override fun hasActiveGrants(roleCodes: Collection<String>): Boolean {
        if (roleCodes.isEmpty()) return false
        return employees.countActiveByRoleCodes(roleCodes) > 0
    }

    /**
     * 持有某角色 code 的在职员工数（同样**只算显式授予**，理由见 [hasActiveGrants]）。
     */
    override fun countActiveGrants(roleCode: String): Long = employees.countActiveByRoleCode(roleCode)
}
