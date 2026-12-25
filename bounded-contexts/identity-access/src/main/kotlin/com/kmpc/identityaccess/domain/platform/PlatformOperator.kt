package com.kmpc.identityaccess.domain.platform

import java.time.Instant

/**
 * 内置**平台角色**的 code 目录（跨上下文引用的自然键）。
 *
 * ## 与租户角色的关系（这是理解平台管理员的关键）
 *
 * 权限码分两层（`PermissionTier`）：
 * - **租户层**由**员工角色**解析（`t_role` / `t_role_resource`，租户分表）——
 *   这条路径的前提是"账号在本租户有员工关系"，而平台管理员恰恰没有；
 * - **平台层**由**平台角色**解析——它的授权不在任何租户里，因此不能存在 `t_role` 里
 *   （那是租户分表，写它需要租户上下文，而我们连租户都还没有）。
 *
 * 于是平台角色落成一张**平台表** `p_platform_operator`，本对象是它的角色 code 白名单。
 *
 * ## 为什么 code 是常量而不是数据库里的字典
 *
 * 与内置租户角色 `tenant-admin` 同理：code 会被写进库（`p_platform_operator.role_code`）、
 * 会被运维写进 RUNBOOK 的 SQL，**改名等于一次跨上下文破坏**。今天只有一个平台角色，
 * 但列与白名单都留着——将来加"平台只读账号"之类时不必改表结构，
 * 而**未知 code 一律视为非管理员**（fail-closed，见 `PlatformOperator.isPlatformAdmin`）。
 */
object PlatformRoleCodes {

    /**
     * 平台管理员：可进入平台上**任意非 CLOSED 的租户**（在该租户内与租户管理员等价），
     * 并可调用平台级端点（租户清单、入驻编排）。
     */
    const val PLATFORM_ADMIN: String = "platform-admin"

    /** 允许出现在 `p_platform_operator.role_code` 里的全部取值。 */
    val ALL: Set<String> = setOf(PLATFORM_ADMIN)
}

/**
 * 平台授权（`p_platform_operator` 一行的领域快照）。
 *
 * ## 它是"授权事实"，不是"账号属性"
 *
 * 账号（`p_account`）只回答"你是谁"；"你是不是平台管理员"是**在账号之外**被授予的事实，
 * 因此单独成表。好处有两个：
 * 1. 撤销一次平台授权**不需要动账号**（账号还可以继续以普通员工身份登录）；
 * 2. 授权可以带审计信息（[grantedAt] / [grantedByAccountId] / [remark]），
 *    而"这个账号是被谁变成平台管理员的"在事故复盘时是第一个被问的问题。
 *
 * `enabled` 而不是直接删行：撤销后保留一行仍然解释得清"他曾经是，
 * 从某个时刻起不是了"——与租户里的"离职保留历史关联"同一口径。
 */
data class PlatformOperator(
    /** 被授权的账号 id（`p_account.id`）。 */
    val accountId: Long,
    /** 平台角色 code（见 [PlatformRoleCodes]）。 */
    val roleCode: String,
    /** 是否生效；`false` = 已撤销（保留行做审计）。 */
    val enabled: Boolean,
    /** 授权生效时间。 */
    val grantedAt: Instant,
    /** 授权人账号 id；RUNBOOK 手工插入时为 null（那时没有"操作人"这个事实）。 */
    val grantedByAccountId: Long? = null,
    /** 备注（运维写清"为什么给他开"，排障时比日志更靠得住）。 */
    val remark: String? = null,
) {

    /**
     * 是否是**生效的**平台管理员授权。
     *
     * 两个条件缺一不可：`enabled`（未被撤销）与 `roleCode` 在 [PlatformRoleCodes.ALL] 内。
     * 后者的取舍是刻意的：**未知的 role_code 一律当非管理员**（fail-closed）。
     * 若反过来（认不出就放行），一个拼错的 `platform-admim`、或将来某个被下线的平台角色，
     * 就会变成一条静默的越权入口；而 fail-closed 的失败模式是"平台管理员登录后没有平台菜单"，
     * 一眼可见、且不会造成数据泄漏。
     */
    val isPlatformAdmin: Boolean
        get() = enabled && roleCode in PlatformRoleCodes.ALL
}
