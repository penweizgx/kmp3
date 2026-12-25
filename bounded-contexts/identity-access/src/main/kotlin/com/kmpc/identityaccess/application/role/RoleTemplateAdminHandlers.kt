package com.kmpc.identityaccess.application.role

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.identityaccess.application.RoleCodeAlreadyExistsException
import com.kmpc.identityaccess.application.RoleTemplateCodeAlreadyExistsException
import com.kmpc.identityaccess.application.RoleTemplateNotFoundException
import com.kmpc.identityaccess.application.port.PermissionResourceRepository
import com.kmpc.identityaccess.application.port.RoleTemplateRepository
import com.kmpc.identityaccess.application.port.TransactionRunner
import com.kmpc.identityaccess.domain.role.RoleTemplate
import com.kmpc.identityaccess.domain.role.RoleTemplateChangeField
import com.kmpc.identityaccess.domain.role.RoleTemplateCodeSet
import com.kmpc.identityaccess.domain.role.RoleTemplateDefinedEvt
import com.kmpc.identityaccess.domain.role.RoleTemplateRetiredEvt
import com.kmpc.identityaccess.domain.role.RoleTemplateRevivedEvt
import com.kmpc.identityaccess.domain.role.RoleTemplateRevisedEvt
import com.kmpc.identityaccess.domain.role.TemplateSource
import com.kmpc.platform.domain.requireInvariant
import com.kmpc.platform.outbox.OutboxRecorder
import java.time.Clock

/*
 * ── 总控侧角色模板 CRUD（PC1~PC4，2026-11-04）────────────────────────────────────
 *
 * 这四个处理器补齐了 `RoleTemplateEvents.kt` 文件头与 `IdentityAccessAutoConfiguration`
 * 常量区一直标注的"PE1~PE4 已登记类型、还没有发出者"的缺口：**事件的发出者是应用层处理器**
 * （`RoleTemplate` 是普通领域类，不继承 `BaseAggregateRoot`、不自己记事件）。
 *
 * ## 授权不在这里
 *
 * 平台身份判定（`PlatformOperatorDirectoryPort`）在 api 层完成（见 `PlatformRoleTemplateController`
 * 的 KDoc 与 `PlatformOperatorGuard`）：应用层只承担"命令能不能执行"，不承担"谁有资格发命令"。
 * 这样同一组处理器将来被定时任务/迁移 runner 复用时，不会被 HTTP 身份概念污染。
 *
 * ## 事务与事件
 *
 * 四者都是"先聚合守卫、再保存、再记发件箱"（与 `RetireRoleHandler` 同形）：
 * 事件记录的 `aggregateId` 是 `templateCode`（模板的身份就是自然键），`tenantId` 恒 `null`
 * （模板是平台级事实），`resourceCodes` 携带**声明**而不是解析结果。
 */

/** PC1 定义角色模板命令（`domain-commands.md` §2 PC1）。 */
data class DefineRoleTemplateCmd(
    /** 模板标识（`tpl.*` 点分小写路径）。 */
    val templateCode: String,
    /** 采用时写进租户角色的 `code`（跨层引用键）。 */
    val roleCode: String,
    /** 模板名（≤100）。 */
    val name: String,
    /** 适用说明（≤500，可空）。 */
    val description: String? = null,
    /** 归属层：`TENANT` 面向租户；`PLATFORM` 只给平台管理员用（本轮不建平台角色，但契约允许）。 */
    val tier: PermissionTier,
    /** 是否允许被租户采用（与 `tier` 的组合由聚合守卫）。 */
    val tenantUsable: Boolean,
    /** 采用后租户能否定制。 */
    val tenantCustomizable: Boolean,
    /** 采用后能否手工授予。 */
    val isAssignable: Boolean,
    /** 显式码集合（允许为空：`TM-3` 还没配权限的出厂定义）。 */
    val resourceCodes: List<String> = emptyList(),
    /** 自锁守卫清单（必须是 `resourceCodes` 的子集，由聚合守卫）。 */
    val retainedCodes: List<String> = emptyList(),
)

/**
 * PC1 处理器：定义一份总控维护的角色模板。
 *
 * `source` 固定 `MANUAL`、码集合形态固定 `EXPLICIT`：本轮**不收** `codeSetKind`——
 * `ALL_TENANT_CODES` 形态只允许出厂声明（`T-INV-11`），而后台没有任何路径该造出它。
 *
 * 唯一性由本处理器预检查（聚合只守格式与不变量）：
 * 模板标识不得与任何既有模板（**含退役**）重复；`roleCode` 也不得被任何模板占用——
 * 后者是"跨层引用键"的全局唯一性，退役模板仍可能被存量租户角色引用，所以不能只看在架的。
 */
class DefineRoleTemplateHandler(
    private val templates: RoleTemplateRepository,
    private val outbox: OutboxRecorder,
    private val transactions: TransactionRunner,
    private val permissionResources: PermissionResourceRepository,
) {

    fun handle(command: DefineRoleTemplateCmd) {
        validateDisplayFields(command.name, command.description)
        val templateCode = command.templateCode.trim()
        val roleCode = command.roleCode.trim()

        transactions.inTransaction {
            if (templates.findByCode(templateCode) != null) {
                throw RoleTemplateCodeAlreadyExistsException(templateCode)
            }
            if (templates.findByRoleCode(roleCode) != null) {
                throw RoleCodeAlreadyExistsException(roleCode)
            }

            val template = RoleTemplate.define(
                templateCode = templateCode,
                roleCode = roleCode,
                name = command.name,
                description = command.description,
                tier = command.tier,
                tenantUsable = command.tenantUsable,
                tenantCustomizable = command.tenantCustomizable,
                isAssignable = command.isAssignable,
                source = TemplateSource.MANUAL,
                codeSet = RoleTemplateCodeSet.Explicit(command.resourceCodes.toSet()),
                retainedCodes = command.retainedCodes,
                bindable = currentResourceTree(permissionResources).bindable(),
            )
            templates.save(template)
            outbox.record(listOf(template.toDefinedEvent()))
        }
    }
}

/** PC2 修订角色模板命令（`domain-commands.md` §2 PC2）。 */
data class ReviseRoleTemplateCmd(
    /** 目标模板标识。 */
    val templateCode: String,
    /** 修订后的模板名（≤100）。 */
    val name: String,
    /** 修订后的适用说明（≤500，可空）。 */
    val description: String? = null,
    /** 修订后的"是否可被租户采用"。 */
    val tenantUsable: Boolean,
    /** 修订后的"采用后能否定制"（只影响新采用）。 */
    val tenantCustomizable: Boolean,
    /** 修订后的"能否手工授予"。 */
    val isAssignable: Boolean,
    /** `null` = 不改码集合；非空 = 全量替换显式码。 */
    val resourceCodes: List<String>? = null,
    /** `null` = 不改保留码；非空 = 全量替换。 */
    val retainedCodes: List<String>? = null,
)

/**
 * PC2 处理器：修订模板（展示字段 / 交付面开关 / 显式码集合 / 保留码）。
 *
 * ## 为什么整条命令只发一条 PE2
 *
 * 一次修订可能同时改开关与码集合。发多条事件会让读模型对同一行更新多次（乱序时互相覆盖），
 * 所以这里把三次聚合调用的 `changedFields` **取并集**后只记一条 `RoleTemplateRevisedEvt`。
 *
 * ## 为什么先做"真的变了吗"的预判
 *
 * `RoleTemplate.revise` / `changeResourceCodes` / `changeRetainedCodes` 在"没变化"时抛
 * `T-INV-7`，这是刻意的（不静默成功）。但客户端在**只改码集合**时仍会带着当前展示字段
 * 一起提交，于是"展示字段未变"不能当成错误——必须先判断，再决定要不要调用。
 * 预判只在"确认无变化"时跳过调用；"看起来变了但聚合说没变"仍由聚合报错（不掩盖非法数据）。
 */
class ReviseRoleTemplateHandler(
    private val templates: RoleTemplateRepository,
    private val outbox: OutboxRecorder,
    private val transactions: TransactionRunner,
    private val permissionResources: PermissionResourceRepository,
) {

    fun handle(command: ReviseRoleTemplateCmd) {
        validateDisplayFields(command.name, command.description)

        transactions.inTransaction {
            val template = templates.findByCode(command.templateCode.trim())
                ?: throw RoleTemplateNotFoundException(command.templateCode)
            val bindable = currentResourceTree(permissionResources).bindable()
            val changedFields = linkedSetOf<String>()

            if (displayFieldsChanged(template, command)) {
                changedFields += template.revise(
                    name = command.name,
                    description = command.description,
                    tenantUsable = command.tenantUsable,
                    tenantCustomizable = command.tenantCustomizable,
                    isAssignable = command.isAssignable,
                )
            }
            if (command.resourceCodes != null && resourceCodesChanged(template, command.resourceCodes)) {
                changedFields += template.changeResourceCodes(command.resourceCodes, bindable)
            }
            if (command.retainedCodes != null && retainedCodesChanged(template, command.retainedCodes)) {
                changedFields += template.changeRetainedCodes(command.retainedCodes, bindable)
            }

            requireInvariant(changedFields.isNotEmpty(), "模板未发生任何变化（T-INV-7）")

            templates.save(template)
            outbox.record(listOf(template.toRevisedEvent(changedFields)))
        }
    }
}

/** PC3 退役角色模板命令：只带 `templateCode`。 */
data class RetireRoleTemplateCmd(
    /** 目标模板标识。 */
    val templateCode: String,
)

/**
 * PC3 处理器：退役模板（`ACTIVE → RETIRED`）。
 *
 * 退役**不撤权**：既有租户角色的引用继续按它解析（`TM-5`），只是不再允许**新的采用**。
 * 时刻由注入的 `Clock` 给出（与 `AuthController` 同一口径：测试可给受控时钟），
 * 聚合不读墙钟——`retiredAt` 由事件承载、由持久化侧打点。
 */
class RetireRoleTemplateHandler(
    private val templates: RoleTemplateRepository,
    private val outbox: OutboxRecorder,
    private val transactions: TransactionRunner,
    private val clock: Clock,
) {

    fun handle(command: RetireRoleTemplateCmd) {
        transactions.inTransaction {
            val template = templates.findByCode(command.templateCode.trim())
                ?: throw RoleTemplateNotFoundException(command.templateCode)
            val retiredAt = clock.instant()

            template.retire(retiredAt)
            templates.save(template)
            outbox.record(
                listOf(
                    RoleTemplateRetiredEvt(
                        aggregateId = template.templateCode,
                        templateCode = template.templateCode,
                        roleCode = template.roleCode,
                        retiredAt = retiredAt,
                    ),
                ),
            )
        }
    }
}

/** PC4 重启角色模板命令：只带 `templateCode`。 */
data class ReviveRoleTemplateCmd(
    /** 目标模板标识。 */
    val templateCode: String,
)

/** PC4 处理器：重启模板（`RETIRED → ACTIVE`）。 */
class ReviveRoleTemplateHandler(
    private val templates: RoleTemplateRepository,
    private val outbox: OutboxRecorder,
    private val transactions: TransactionRunner,
) {

    fun handle(command: ReviveRoleTemplateCmd) {
        transactions.inTransaction {
            val template = templates.findByCode(command.templateCode.trim())
                ?: throw RoleTemplateNotFoundException(command.templateCode)

            template.revive()
            templates.save(template)
            outbox.record(
                listOf(
                    RoleTemplateRevivedEvt(
                        aggregateId = template.templateCode,
                        templateCode = template.templateCode,
                        roleCode = template.roleCode,
                    ),
                ),
            )
        }
    }
}

/** 展示字段长度上限（与 `docs/API.md` 的 PC1/PC2 契约一致）。 */
private const val MAX_TEMPLATE_NAME_LENGTH = 100
private const val MAX_TEMPLATE_DESCRIPTION_LENGTH = 500

/**
 * 展示字段的应用层校验（长度上限是**契约**约束，不是领域不变量）。
 *
 * 放在应用层而不是聚合：这类上限随界面/契约变化（哪天要放宽到 200 不该改领域），
 * 而聚合守的是"名字不能为空"（`T-INV-2` 一类）。
 */
private fun validateDisplayFields(name: String, description: String?) {
    if (name.trim().length > MAX_TEMPLATE_NAME_LENGTH) {
        throw BizException(
            ErrorCode.PARAM_INVALID,
            "模板名称不能超过 $MAX_TEMPLATE_NAME_LENGTH 个字符",
        )
    }
    if ((description?.trim()?.length ?: 0) > MAX_TEMPLATE_DESCRIPTION_LENGTH) {
        throw BizException(
            ErrorCode.PARAM_INVALID,
            "模板说明不能超过 $MAX_TEMPLATE_DESCRIPTION_LENGTH 个字符",
        )
    }
}

/** 展示字段是否与模板当前值不同（trim 口径与 `RoleTemplate.revise` 一致）。 */
private fun displayFieldsChanged(template: RoleTemplate, command: ReviseRoleTemplateCmd): Boolean =
    template.name != command.name.trim() ||
        template.description != command.description?.trim()?.takeIf { it.isNotEmpty() } ||
        template.tenantUsable != command.tenantUsable ||
        template.tenantCustomizable != command.tenantCustomizable ||
        template.isAssignable != command.isAssignable

/**
 * 码集合是否真的变了。
 *
 * 非 `EXPLICIT` 形态一律返回 `true`：把拒绝权交给聚合（它会给出 `T-INV-11` 的明确文案），
 * 而不是在这里猜"规则式全集算不算没变"。
 */
private fun resourceCodesChanged(template: RoleTemplate, codes: List<String>): Boolean {
    val current = template.codeSet as? RoleTemplateCodeSet.Explicit ?: return true
    return normalizeCodes(codes) != current.codes
}

/** 保留码是否真的变了（比较口径同 `RoleTemplate.changeRetainedCodes` 的 trim/去空）。 */
private fun retainedCodesChanged(template: RoleTemplate, codes: List<String>): Boolean =
    normalizeCodes(codes) != template.retainedCodes

/** 与领域侧一致的"提交值"归一：trim、去空、排序（只为比较，不做合法性校验）。 */
private fun normalizeCodes(codes: Collection<String>): Set<String> =
    codes.map { it.trim() }.filter { it.isNotEmpty() }.toSortedSet()

/** PE1：模板已定义（携带**声明**的码，`ALL_TENANT_CODES` 形态恒为空集）。 */
private fun RoleTemplate.toDefinedEvent(): RoleTemplateDefinedEvt = RoleTemplateDefinedEvt(
    aggregateId = templateCode,
    templateCode = templateCode,
    roleCode = roleCode,
    name = name,
    description = description,
    tier = tier,
    tenantUsable = tenantUsable,
    tenantCustomizable = tenantCustomizable,
    isAssignable = isAssignable,
    source = source,
    codeSetKind = codeSetKind,
    resourceCodes = codeSet.declaredCodes,
    retainedCodes = retainedCodes,
)

/** PE2：模板已修订（全量字段 + 本次真正变化的字段并集）。 */
private fun RoleTemplate.toRevisedEvent(changedFields: Set<String>): RoleTemplateRevisedEvt =
    RoleTemplateRevisedEvt(
        aggregateId = templateCode,
        templateCode = templateCode,
        roleCode = roleCode,
        name = name,
        description = description,
        tier = tier,
        tenantUsable = tenantUsable,
        tenantCustomizable = tenantCustomizable,
        isAssignable = isAssignable,
        source = source,
        codeSetKind = codeSetKind,
        resourceCodes = codeSet.declaredCodes,
        retainedCodes = retainedCodes,
        changedFields = changedFields.map { changeFieldOf(it) }.toSet(),
    )

/**
 * 领域侧的字段名（`RoleTemplate.FIELD_*`，camelCase 字符串）→ 事件枚举。
 *
 * 逐字映射而不是 `valueOf`：领域常量是"数据库/读侧共用的字段名"，
 * 事件枚举是"跨进程序列化的事实"，两者不应靠命名巧合耦合。
 */
private fun changeFieldOf(field: String): RoleTemplateChangeField = when (field) {
    RoleTemplate.FIELD_NAME -> RoleTemplateChangeField.NAME
    RoleTemplate.FIELD_DESCRIPTION -> RoleTemplateChangeField.DESCRIPTION
    RoleTemplate.FIELD_TENANT_USABLE -> RoleTemplateChangeField.TENANT_USABLE
    RoleTemplate.FIELD_TENANT_CUSTOMIZABLE -> RoleTemplateChangeField.TENANT_CUSTOMIZABLE
    RoleTemplate.FIELD_IS_ASSIGNABLE -> RoleTemplateChangeField.IS_ASSIGNABLE
    RoleTemplate.FIELD_RESOURCE_CODES -> RoleTemplateChangeField.RESOURCE_CODES
    RoleTemplate.FIELD_RETAINED_CODES -> RoleTemplateChangeField.RETAINED_CODES
    else -> throw IllegalArgumentException("未知的模板变更字段：$field")
}
