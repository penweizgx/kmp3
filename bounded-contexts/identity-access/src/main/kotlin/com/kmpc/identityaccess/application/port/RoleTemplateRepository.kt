package com.kmpc.identityaccess.application.port

import com.kmpc.identityaccess.domain.role.RoleTemplate

/**
 * 角色模板仓储端口（`p_role_template` + 两张集合表，**平台级**表：不需要租户上下文）。
 *
 * ## 与 `RoleRepository` 的关键差别
 *
 * 它读的是平台表：`p_` 前缀的表**不会被租户 SQL 改写器加后缀**，因此
 * "在租户请求里读模板"是安全的（一次点查/批查即可覆盖全部引用态角色，
 * 见 `domain-aggregates.md` §9.3 的第 ③ 步）。这也正是"模板与租户角色必须是两个聚合"
 * 的原因：改模板只需在这张表上写一次，而不是在 N 个租户上下文里各写一遍。
 *
 * ## 读写的口径
 *
 * - 读**不过滤 `status`**：退役模板仍要被既有引用解析（TM-5：退役只关闭**新的采用**），
 *   因此过滤退役行是调用方的事，不是仓储的事；
 * - 不提供 `delete`：模板行永不物理删除（T-INV-10），退役即 `status = RETIRED`。
 */
interface RoleTemplateRepository {

    /** 按模板标识点查（解析路径与命令定位都用主键）；不存在返回 null。 */
    fun findByCode(templateCode: String): RoleTemplate?

    /**
     * 按模板标识**批量**查。
     *
     * 解析路径每请求都要拿"M 个引用态角色的模板"：逐个点查会变成 N+1，
     * 一次 `IN` 批查（`WHERE template_code IN (…)`）是设计里明确的那一次平台表查询。
     */
    fun findByCodes(templateCodes: Collection<String>): List<RoleTemplate>

    /**
     * 按角色 code 反查模板（`uk_p_role_template_role_code`）。
     *
     * 用途：① 存量内置角色的迁移（MC1：`builtin ∧ template_code IS NULL` 的角色按 `code`
     * 找模板）；② 采用时的冲突判定（这个 roleCode 是否已被别的模板占用，含退役行）。
     */
    fun findByRoleCode(roleCode: String): RoleTemplate?

    /** 全部模板（含退役行），按 `templateCode` 排序；读模型与运维排障用。 */
    fun findAll(): List<RoleTemplate>

    /** 保存聚合（新增或更新）；返回落库后的状态快照。 */
    fun save(template: RoleTemplate): RoleTemplate
}
