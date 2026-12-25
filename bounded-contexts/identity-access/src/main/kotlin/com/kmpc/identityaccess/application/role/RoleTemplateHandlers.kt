package com.kmpc.identityaccess.application.role

import com.kmpc.identityaccess.application.RoleCodeAlreadyExistsException
import com.kmpc.identityaccess.application.RoleNotFoundException
import com.kmpc.identityaccess.application.RoleTemplateNotFoundException
import com.kmpc.identityaccess.application.port.RoleRepository
import com.kmpc.identityaccess.application.port.RoleTemplateRepository
import com.kmpc.identityaccess.application.port.TransactionRunner
import com.kmpc.identityaccess.domain.role.Role
import com.kmpc.identityaccess.domain.role.RoleTemplate
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.domain.requireInvariant
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.platform.persistence.tenant.TenantContext

/*
 * ── 采用模板（TC1）与恢复模板默认（PC5 的租户侧）─────────────────────────────────
 *
 * 这两个命令是"引用态"的全部入口与全部出口：
 *   TC1  自建态 ──采用──▶ 引用态
 *   TC3  引用态 ──定制──▶ 定制态      （在 `ChangeRoleResourcesHandler`）
 *   PC5  定制态 ──恢复──▶ 引用态      （本文件）
 * 因此"引用态"的读侧（解析）能与写侧的守卫严格对称：解析只信模板，写入只走这两条命令。
 */

/**
 * 采用角色模板命令（蓝图 TC1 / UC-T-01）。
 *
 * ## 幂等语义（AD-2，入驻订阅方会被发件箱重复投递）
 *
 * 本租户已有**同一个模板**建出的角色 ⇒ 直接返回它，不新建、不发事件。
 * 已有**别的来源**的同名 code（自建角色、或另一个模板建的角色）⇒ **拒绝**（AD-3）：
 * `code` 是跨上下文自然键（staffing 的员工角色集合引用它），两个角色共用一个 code
 * 会让"这个员工持有哪些权限"没有唯一答案。
 */
data class AdoptRoleTemplateCmd(
    /** 模板标识（`tpl.*`）。 */
    val templateCode: String,
)

/**
 * 采用结果。
 *
 * @param roleId 角色 id（幂等命中时是既有角色的 id）
 * @param code 角色 code（＝模板 `roleCode`；调用方不得硬编码字面量）
 * @param adopted 本次是否**新建**了角色（`false` = 幂等命中）
 */
data class AdoptRoleTemplateResult(val roleId: Long, val code: String, val adopted: Boolean)

/**
 * 命令处理器 TC1：采用总控角色模板（建**引用态**角色）。
 *
 * ## 分支顺序（蓝图 §6.2）
 *
 * ① 模板必须存在（[RoleTemplateNotFoundException]）；② 模板必须 `ACTIVE` + `tenantUsable`
 * （聚合守卫：采用是**新引用**，退役只保护既有引用）；③ 本租户同 `roleCode` 的角色：
 * 不存在 ⇒ 新建；存在且同模板 ⇒ 幂等返回；存在且异来源 ⇒ 拒绝。
 *
 * ## 建出来的角色**不含任何权限码**
 *
 * 本地码为空集、`customized = false`、`templateCode = 模板标识`（聚合保证）。
 * 有效权限码在每次请求解析时**现取模板当前的码集合**——这正是"新增权限码零数据作业
 * 到达存量租户"的机制（A1）。
 */
class AdoptRoleTemplateHandler(
    private val roles: RoleRepository,
    private val templates: RoleTemplateRepository,
    private val ids: IdGenerator,
    private val outbox: OutboxRecorder,
    private val transactions: TransactionRunner,
) {

    fun handle(command: AdoptRoleTemplateCmd): AdoptRoleTemplateResult {
        TenantContext.require()
        requireInvariant(command.templateCode.isNotBlank(), "角色模板标识不能为空")
        val template = templates.findByCode(command.templateCode)
            ?: throw RoleTemplateNotFoundException(command.templateCode)
        return adopt(template)
    }

    internal fun adopt(template: RoleTemplate): AdoptRoleTemplateResult {
        val tenantId = TenantContext.require()
        return transactions.inTransaction {
            val existing = roles.findByCode(template.roleCode)
            if (existing != null) {
                if (existing.templateCode == template.templateCode) {
                    // AD-2 幂等：同一模板重复采用（入驻事件重复投递是常态）只返回既有角色
                    return@inTransaction AdoptRoleTemplateResult(
                        roleId = existing.id,
                        code = existing.code,
                        adopted = false,
                    )
                }
                // AD-3 冲突：同名 code 已被别的来源占用。**不静默复用**——那会让
                // "这个员工持有的 code 到底指向哪个角色"没有唯一答案
                throw RoleCodeAlreadyExistsException(
                    "${template.roleCode}（本租户已有同名角色，来源：" +
                        "${existing.templateCode ?: "自建"}；不能用一个 code 指向两个角色）",
                )
            }

            val role = Role.adoptFromTemplate(
                roleId = ids.nextId(),
                tenantId = tenantId,
                template = template,
            )
            roles.save(role)
            outbox.record(role.pullPendingEvents())

            AdoptRoleTemplateResult(roleId = role.id, code = role.code, adopted = true)
        }
    }
}

/**
 * 恢复为模板默认命令（蓝图 PC5 的**租户侧**；总控侧同构命令属 Phase 4.4）。
 *
 * 只携带 `roleId`：模板由角色的 `templateCode` 推出（蓝图 §七 的定位能力校验：
 * 不需要额外入参）。
 */
data class RestoreTenantRoleToTemplateCmd(
    /** 目标角色 id。 */
    val roleId: Long,
)

/**
 * 命令处理器 PC5（租户侧）：**定制态 ⇒ 引用态**。
 *
 * ## fail-closed 的两处
 *
 * 1. 角色必须是**定制态**（自建角色没有"默认"可回、已是引用态则"未发生变化"）——由聚合判定；
 * 2. 角色引用的模板**必须存在**：模板行没了却把角色"恢复"成引用态，等于让它的有效权限
 *    变成一个永远解析不出来的空集（解析器的 fail-closed 分支）。宁可在这里拒绝。
 */
class RestoreTenantRoleToTemplateHandler(
    private val roles: RoleRepository,
    private val templates: RoleTemplateRepository,
    private val outbox: OutboxRecorder,
    private val transactions: TransactionRunner,
) {

    fun handle(command: RestoreTenantRoleToTemplateCmd) {
        TenantContext.require()
        requireInvariant(command.roleId > 0, "角色 id 必须是正数编号")
        val current = roles.findById(command.roleId) ?: throw RoleNotFoundException(command.roleId.toString())
        val templateCode = current.templateCode
        if (templateCode != null && templates.findByCode(templateCode) == null) {
            throw RoleTemplateNotFoundException("$templateCode（角色 ${current.code} 引用的模板不存在，无法恢复为模板默认）")
        }

        transactions.inTransaction {
            val role = roles.findById(command.roleId)
                ?: throw RoleNotFoundException(command.roleId.toString())
            requireInvariant(role.templateCode == templateCode, "角色引用的模板已变化，请重新加载")

            role.restoreToTemplate()
            roles.save(role)
            outbox.record(role.pullPendingEvents())
        }
    }
}
