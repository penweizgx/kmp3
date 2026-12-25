package com.kmpc.identityaccess.application.role

import com.kmpc.identityaccess.application.RoleCodeAlreadyExistsException
import com.kmpc.identityaccess.application.RoleNotFoundException
import com.kmpc.identityaccess.application.port.PermissionResourceRepository
import com.kmpc.identityaccess.application.port.RoleRepository
import com.kmpc.identityaccess.application.port.RoleTemplateRepository
import com.kmpc.identityaccess.application.port.TransactionRunner
import com.kmpc.identityaccess.domain.role.BindablePermissions
import com.kmpc.identityaccess.domain.role.ResourceTree
import com.kmpc.identityaccess.domain.role.Role
import com.kmpc.identityaccess.domain.role.TemplateGuard
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.domain.requireInvariant
import com.kmpc.platform.outbox.OutboxRecorder
import com.kmpc.platform.persistence.tenant.TenantContext

/**
 * 定义角色命令（C9 的 Define 分支；蓝图 TC2，**自建态**）。
 *
 * [builtin] 只有**内部预置路径**会传 `true`；默认 `false` 是刻意的：将来对外开放的角色 CRUD
 * 必须拿默认值，否则客户端就能自己造一个"内置角色"（内置角色不可退役，等于不可撤销的权限）。
 */
data class DefineRoleCmd(
    /** 角色名称。 */
    val name: String,
    /** 角色 code（租户内唯一）。 */
    val code: String,
    /** 绑定的**本地**权限码（必须全部在**资源目录**内、至少一个、且不得是平台层，见 [BindablePermissions]）。 */
    val localResourceCodes: Set<String>,
    /**
     * 是否内置角色（内置角色本体不可退役、不可改 code，见 `Role.retire` 的守卫）。
     *
     * 内置是一个**安全属性**而不是展示字段：它保护的是"租户里最后一个能把权限发出去的角色"。
     * 2026-09-18 实测发现它漏传了——内置租户管理员被落库成 `builtin = false`，
     * 于是租户管理员可以退役自己的角色，把自己（以及所有人）锁在门外。
     *
     * ⚠️ **2026-10-03 起它不再等于"不可改权限"**：能否把权限码存到租户本地由
     * [customizable] 决定（`builtin` 只保护"角色本体"）。租户管理员必须可定制，
     * 否则"目录新增权限码到不了存量租户"的病仍然无解；防自锁改由模板的 `retainedCodes` 守卫承担。
     */
    val builtin: Boolean = false,
    /**
     * 是否允许手工授予（2026-09-22 新增，默认 `true`）。
     *
     * 只有**内部预置路径**会传 `false`（三类内置教师角色：它们通过"加入班级"获得）。
     * 默认 `true` 是刻意的：对外开放的角色 CRUD 必须拿默认值，
     * 否则客户端就能自己造一个"不可授予"的角色，然后谁也授不了它。
     */
    val isAssignable: Boolean = true,
    /**
     * 能否被定制（把权限码存到租户本地），默认 `true`。
     *
     * 自建角色本来就属于租户自己，它没有"模板声明"可跟随 ⇒ 改码就是改码，
     * 因此默认 `true`。只有内部预置路径（内置教师角色）会传 `false`，
     * 而它们今天走的是**采用模板**的路径（[AdoptRoleTemplateHandler]），
     * 这个参数是为"将来确实需要自建一个不可定制角色"的场景保留的。
     */
    val customizable: Boolean = true,
)

/** 定义角色结果。 */
data class DefineRoleResult(val roleId: Long, val code: String)

/**
 * 命令处理器 C9-1：定义**自建**角色（E10 / TC2）。
 *
 * ## 缺租户上下文拒绝
 *
 * `t_role` 是租户表：本处理器不接收 `tenantId` 参数，而是**要求调用方已经建立租户上下文**
 * （请求级由 `JwtAuthenticationFilter` 从访问令牌的 `tid` 声明建立）。
 * 缺上下文时平台的 [TenantContext.require] 立刻抛 `TenantContextMissingException`——
 * 这是刻意的：把"该写进哪个租户"变成上下文的事实，而不是可以被人为传错的一个参数
 * （传错的后果是跨租户写入）。
 *
 * ## 唯一性
 *
 * 处理器预检查（「角色code已存在」，蓝图 C9 的错误文案）+ `t_role` 上的
 * `(tenant_id, code)` 唯一索引兜底（并发下预检查会同时通过）。
 * 索引冲突由仓储适配器转成 [RoleCodeAlreadyExistsException]，与预检查同一语义。
 */
class DefineRoleHandler(
    private val roles: RoleRepository,
    private val ids: IdGenerator,
    private val outbox: OutboxRecorder,
    private val transactions: TransactionRunner,
    private val permissionResources: PermissionResourceRepository,
) {

    fun handle(command: DefineRoleCmd): DefineRoleResult {
        val tenantId = TenantContext.require()
        val bindable = currentResourceTree(permissionResources).bindable()

        return transactions.inTransaction {
            if (roles.findByCode(command.code) != null) {
                throw RoleCodeAlreadyExistsException(command.code)
            }

            val role = Role.define(
                roleId = ids.nextId(),
                tenantId = tenantId,
                name = command.name,
                code = command.code,
                localResourceCodes = command.localResourceCodes,
                bindable = bindable,
                builtin = command.builtin,
                isAssignable = command.isAssignable,
                customizable = command.customizable,
            )
            roles.save(role)
            outbox.record(role.pullPendingEvents())

            DefineRoleResult(roleId = role.id, code = role.code)
        }
    }
}

/**
 * 变更角色权限命令（C9 的 ChangeResources 分支 / 蓝图 TC3，**全量替换本地码**）。
 *
 * ## 引用态调用它＝"定制"（这是一次状态迁移，不只是改码）
 *
 * 角色处于引用态时，它的有效权限码来自模板；把它改成"用本地码"就是**脱离模板**。
 * 因此必须由调用方显式确认（[confirmDetachFromTemplate]），否则一次普通的"改权限"
 * 会顺手把角色从模板上摘下来，而租户当时未必意识到"以后模板变了我也不跟着变了"。
 */
data class ChangeRoleResourcesCmd(
    /** 目标角色 id。 */
    val roleId: Long,
    /** 替换后的全量**本地**权限码清单。 */
    val localResourceCodes: Set<String>,
    /**
     * 显式确认"这次改动会让角色从引用态转为定制态（不再跟随模板）"。
     *
     * 默认 `false`：引用态角色不带它就**拒绝**（fail-closed）。定制态/自建态角色不需要它
     * （对它们而言这次调用不是状态迁移）。
     */
    val confirmDetachFromTemplate: Boolean = false,
)

/**
 * 命令处理器 C9-2：变更角色权限（E11 / TC3）。
 *
 * ## 它比"改一个集合"多做两件事
 *
 * 1. **取模板事实**：角色带模板引用时（引用态或定制态）要读模板行拿 `retainedCodes`
 *    （自锁守卫的输入）；读不到 ⇒ 交给聚合 fail-closed 拒绝（[TemplateGuard.Missing]）。
 *    自建态不读模板——它没有模板可读，硬读会变成一次无意义的查询。
 * 2. **转定制态**：引用态调用后 `customized` 由 `false` 变 `true`，此后模板变化**不再影响**它。
 */
class ChangeRoleResourcesHandler(
    private val roles: RoleRepository,
    private val templates: RoleTemplateRepository,
    private val outbox: OutboxRecorder,
    private val transactions: TransactionRunner,
    private val permissionResources: PermissionResourceRepository,
) {

    fun handle(command: ChangeRoleResourcesCmd) {
        // 同 DefineRoleHandler：租户来自上下文，不来自参数（缺上下文即快速失败）
        TenantContext.require()
        requireInvariant(command.roleId > 0, "角色 id 必须是正数编号")
        val templateCode = (roles.findById(command.roleId)
            ?: throw RoleNotFoundException(command.roleId.toString())).templateCode
        val guard = templateGuardOf(templateCode)
        val bindable = currentResourceTree(permissionResources).bindable()

        transactions.inTransaction {
            val role = roles.findById(command.roleId)
                ?: throw RoleNotFoundException(command.roleId.toString())
            requireInvariant(role.templateCode == templateCode, "角色引用的模板已变化，请重新加载")

            role.changeResources(
                codes = command.localResourceCodes,
                bindable = bindable,
                confirmDetachFromTemplate = command.confirmDetachFromTemplate,
                template = guard,
            )
            roles.save(role)
            outbox.record(role.pullPendingEvents())
        }
    }

    /**
     * 角色的模板侧事实。
     *
     * 三分支与解析器的 `templateCode == null` 判定**同源**：自建态不读模板（[TemplateGuard.NotReferenced]），
     * 带引用的角色读不到模板就是 [TemplateGuard.Missing]——聚合据此拒绝定制（fail-closed）。
     */
    private fun templateGuardOf(templateCode: String?): TemplateGuard {
        if (templateCode == null) return TemplateGuard.NotReferenced
        val template = templates.findByCode(templateCode) ?: return TemplateGuard.Missing
        return TemplateGuard.Known(template.retainedCodes)
    }
}

/**
 * 每次角色写入时从 `p_resource` 重建可绑定权限树。
 *
 * 启动静态树只服务于目录登记；权限资源 CRUD 新增的 MANUAL 节点必须立即可用于
 * 角色绑定，否则前端看到“资源树里已有权限码”，角色保存却报“码不存在”。
 *
 * ⚠️ 这是**命令侧**的口径（能绑什么码由 `p_resource` 决定）。
 * **解析侧**（[com.kmpc.identityaccess.domain.role.RoleAuthorityResolver]）不读任何表：
 * 它拿的是内存 `ResourceTree`（0 次 DB）——两处口径的差别见蓝图 §10 G1。
 */
internal fun currentResourceTree(permissionResources: PermissionResourceRepository): ResourceTree =
    ResourceTree(permissionResources.findAll().map { it.node })
