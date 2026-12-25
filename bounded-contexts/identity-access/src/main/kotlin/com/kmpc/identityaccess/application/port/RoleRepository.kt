package com.kmpc.identityaccess.application.port

import com.kmpc.identityaccess.domain.role.Role

/**
 * 角色仓储端口（`t_role` + `t_role_resource`，**租户级**表：调用必须在租户上下文内）。
 *
 * 与账号仓储的关键差别：本仓储的每次读写都会被平台租户改写器加上 `<tenantId>` 后缀，
 * 缺少租户上下文时 `TenantContextMissingException` 快速失败——这是刻意的，
 * 绝不允许"没有上下文就当平台表读"，那等于跨租户读。
 */
interface RoleRepository {

    /** 按角色 id 查（当前租户上下文内）。 */
    fun findById(roleId: Long): Role?

    /** 按角色 code 查（当前租户上下文内）；不存在返回 null。 */
    fun findByCode(code: String): Role?

    /** 按 code 集合批量查（登录时把授予事实里的角色 code 解析成权限码）。 */
    fun findAllByCodes(codes: Collection<String>): List<Role>

    /**
     * 本租户全部角色（读模型 RM4：租户角色目录；一个租户的角色数量预计 < 50，不需要分页）。
     *
     * 与 [findAllByCodes] 的分工：那个的输入是"员工持有的 code"（授予事实驱动的点查），
     * 这个回答"本租户有哪些角色"（界面驱动的一次全量）。
     */
    fun findAll(): List<Role>

    /**
     * 本租户内引用了这些模板的角色（读模型 RM3 的"采用情况"列）。
     *
     * **一次查询覆盖全部模板**（`WHERE template_code IN (…)`）：逐个模板点查会变成 N+1，
     * 而模板清单本身也就几条，批查的代价与一次点查同量级。
     */
    fun findAllByTemplateCodes(templateCodes: Collection<String>): List<Role>

    /** 保存聚合（新增或更新）。 */
    fun save(role: Role)
}
