package com.kmpc.contracts.vo

/**
 * 租户生命周期状态（platform-tenant 聚合不变量，见 platform-tenant/domain-aggregates.md §二）。
 *
 * 迁移规则：`ONBOARDING → ACTIVE → ⇄SUSPENDED → CLOSED`。
 * 放在契约模块而不是 platform-tenant 内部：订阅方（identity / org / staffing）需要按状态
 * 决定是否放行写操作，且 `TenantViewPort.statusOf` 要跨上下文返回它。
 */
enum class TenantStatus {
    /** 入驻中：分表尚未建好或步骤未收齐。 */
    ONBOARDING,

    /** 已激活：可正常读写。 */
    ACTIVE,

    /** 已停用：拒绝写操作与登录，数据保留。 */
    SUSPENDED,

    /** 已注销：终止态。 */
    CLOSED,
}
