package com.kmpc.contracts.security

import com.kmpc.contracts.port.TenantIdentity

/**
 * 已认证主体的只读投影，放入 Spring Security 的 `SecurityContext`（不实现 `Principal`/`UserDetails`）。
 * 可空租户字段语义及 [platformAdmin] 维度说明见 `docs/backend/design-notes/contracts.md` §3.1。
 */
data class AccountPrincipal(
    /** 账号 id（`p_account` 主键）。 */
    val accountId: Long,
    /** 本次请求指定的租户；未指定时为 null。 */
    val tenantId: Long?,
    /** 本次请求在该租户下的员工 id；未指定租户或纯家长身份时为 null。 */
    val employeeId: Long?,
    /** 本次请求在该租户下的员工姓名（展示/审计用）；未指定租户或纯家长身份时为 null。 */
    val employeeName: String?,
    /** 该账号在该租户下的权限码集合（每请求现算；纯家长身份为空集）。 */
    val authorities: Set<String>,
    /** 令牌 id（用于审计与排障；不进任何业务判断）。 */
    val tokenId: String,
    /** 该账号是否是平台管理员（每请求现算，见类 KDoc）。 */
    val platformAdmin: Boolean = false,
    /** 本次准入读取的公共模板码。租户事务内重查本地角色时使用。 */
    val templatePermissions: Map<String, Set<String>>? = null,
    /** 账号手机号（家长端归属校验用；未解析时为 null）。 */
    val phone: String? = null,
    /** 当前租户下的有效身份集合（STAFF / PARENT）；未指定租户时为空集。 */
    val identities: Set<TenantIdentity> = emptySet(),
) {
    /** 是否绑定了工作空间。 */
    fun isTenantScoped(): Boolean = tenantId != null

    /** 当前租户下是否具备家长身份。 */
    fun hasParentIdentity(): Boolean = TenantIdentity.PARENT in identities

    override fun toString(): String =
        "AccountPrincipal(accountId=$accountId, tenantId=$tenantId, employeeId=$employeeId, " +
            "platformAdmin=$platformAdmin, identities=$identities, authorities=${authorities.size})"
}
