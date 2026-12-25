package com.kmpc.contracts.port

import com.kmpc.contracts.vo.TenantStatus

/**
 * 租户状态视图端口（供 identity-access 判"能否进入工作空间"，platform-tenant 供应）。
 *
 * 供应方实现：platform-tenant 的 `infrastructure` 包（读 `p_tenant`）。
 * **Phase 0.7.2 交付真实实现**——identity 的登录/进入工作空间流程拒绝
 * `ONBOARDING`/`SUSPENDED`/`CLOSED` 租户，而停用必须即时生效（AD-6 吊销集）。
 *
 * 为什么是端口而不是事件投影：登录是同步路径，读投影的延迟会产生
 * "已停用租户仍能登录"的窗口；此处用同步查询换取正确性。
 */
interface TenantViewPort {

    /** 租户当前状态；租户不存在时返回 null（调用方按"无此租户"拒绝）。 */
    fun statusOf(tenantId: Long): TenantStatus?

    /**
     * 租户名称；租户不存在时返回 null。
     *
     * 消费方 staffing 的用法：登录后列工作空间（`StaffDirectoryPort.findWorkspaces`）
     * 要显示"这是哪个租户"。**不能**用组织侧的总部名代替：总部默认取租户名，
     * 但租户名可以在入驻后改（`Tenant.rename`），两者会漂移——
     * 展示给用户看的租户名必须以租户记录为准。
     */
    fun nameOf(tenantId: Long): String?

    /**
     * 批量取租户快照（`id -> (名字 + 状态)`），空入参返回空映射且不发查询，不存在的 id 不出现。
     * 避免工作空间清单 N+1 且不复用 [allTenants] 的原因见 `docs/backend/design-notes/contracts.md` §1.9。
     */
    fun briefsOf(tenantIds: Collection<Long>): Map<Long, TenantBrief>

    /**
     * **全部租户**（按租户 id 升序，稳定顺序；**含非 ACTIVE 的租户**）。
     *
     * ## 谁在用（2026-10 平台管理员）
     *
     * 只有**平台管理员**的登录工作空间清单走这里：他的可进入范围是"平台上的全部租户"，
     * 而不是"与某个员工关联的租户"，因此需要一条"列出全部租户"的入口。
     *
     * ## 为什么不在供应方就按状态过滤
     *
     * "哪些状态的租户可以进"是**准入策略**（identity 的职责，见 `TenantAccessService`），
     * 而本端口回答的是"平台上有哪些租户"这个事实。把策略写进查询，会让
     * "为什么这个租户没出现在清单里"变成必须读供应方代码才能回答的问题，
     * 而失败模式很隐蔽：运维在库里把一个租户改成 SUSPENDED，它就静默消失了。
     */
    fun allTenants(): List<TenantBrief>
}

/** 租户清单里的一行（[TenantViewPort.allTenants] 与 [TenantViewPort.briefsOf] 的返回元素）。 */
data class TenantBrief(
    val tenantId: Long,
    /** 租户名（与 [TenantViewPort.nameOf] 同源，取自 `p_tenant`）。 */
    val name: String,
    /** 租户当前状态；**不过滤**，由调用方按准入策略决定怎么用。 */
    val status: TenantStatus,
)
