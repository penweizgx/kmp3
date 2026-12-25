package com.kmpc.identityaccess.domain.role

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.platform.domain.PlatformEvent
import java.time.Instant
import java.util.UUID

/*
 * 模板侧事件 PE1~PE4：由 PC1~PC4 应用层处理器在保存后发出，必须实现 `PlatformEvent` 以路由至平台发件箱。
 * `aggregateId = templateCode`、`tenantId = null`，且 `ALL_TENANT_CODES` 不携带解析后的码集合。
 * 详见 `docs/backend/design-notes/identity-access.md` 与 `docs/backend/ddd-modeling-v4/identity/domain-events.md`。
 */

/**
 * PE1 `RoleTemplateDefinedEvt`：角色模板已定义（出厂登记或总控创建）。
 *
 * **消费方**：RM2（总控模板管理视图）、RM3（租户可见模板）。
 */
data class RoleTemplateDefinedEvt(
    override val eventId: UUID = UUID.randomUUID(),
    /** 模板标识（`tpl.*`）：**聚合的身份就是它**，因此 `aggregateId` 也用它。 */
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    /** 恒为 `null`：模板是平台级事实。 */
    val tenantId: Long? = null,
    /** 模板标识（补充字段：`aggregateId` 是可空信封字段，消费方不应依赖它非空）。 */
    val templateCode: String = "",
    /** 采用时写进租户角色的 `code`；**跨层引用键**。 */
    val roleCode: String = "",
    /** 模板名（采用时拷贝为角色名，AD-4）。 */
    val name: String = "",
    /** 适用说明（展示字段）。 */
    val description: String? = null,
    /** 归属层。 */
    val tier: PermissionTier = PermissionTier.TENANT,
    /** 是否对租户可见/可采用。 */
    val tenantUsable: Boolean = false,
    /** 采用时写入角色 `customizable`（§4.4 的安全面）。 */
    val tenantCustomizable: Boolean = false,
    /** 采用时写入角色 `isAssignable`。 */
    val isAssignable: Boolean = true,
    /** 来源（`BUILTIN` 出厂声明 / `MANUAL` 总控创建）。 */
    val source: TemplateSource = TemplateSource.BUILTIN,
    /** 码集合的**形态**（跨进程序列化事实；领域内是密封类型 [RoleTemplateCodeSet]）。 */
    val codeSetKind: RoleTemplateCodeSetKind = RoleTemplateCodeSetKind.EXPLICIT,
    /**
     * **显式声明的**码（`EXPLICIT` 形态）；`ALL_TENANT_CODES` 形态**恒为空集**。
     *
     * 空集在这里的两种含义由 [codeSetKind] 区分（这也是它必须与码一起进事件的原因）：
     * `EXPLICIT` + 空集 ＝ "还没配权限的出厂定义"（TM-3 允许）；
     * `ALL_TENANT_CODES` + 空集 ＝ "规则式全集，无码可声明"。
     */
    val resourceCodes: Set<String> = emptySet(),
    /** 自锁守卫清单（RC-9）：定制该模板建出的角色时不得移除的码。 */
    val retainedCodes: Set<String> = emptySet(),
) : PlatformEvent

/**
 * PE2 `RoleTemplateRevisedEvt`：模板已修订（改展示字段/交付面开关/码集合/保留码）。
 *
 * `revise` 与 `changeResourceCodes`/`changeRetainedCodes` **共用本事件的一条**：
 * 一次 PC2 可能同时改开关与码集合，发两条会让读模型对同一行更新两次（乱序时可能互相覆盖）。
 * 事件携带**全量**字段 + [changedFields]，消费方一句覆盖即可。
 */
data class RoleTemplateRevisedEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    /** 恒为 `null`（平台级事实）。 */
    val tenantId: Long? = null,
    /** 模板标识。 */
    val templateCode: String = "",
    /** 采用时写进租户角色的 `code`。 */
    val roleCode: String = "",
    /** 修订后的模板名。 */
    val name: String = "",
    /** 修订后的适用说明。 */
    val description: String? = null,
    /** 归属层（不可变，事件里带上是为了让消费方一次覆盖整行）。 */
    val tier: PermissionTier = PermissionTier.TENANT,
    /** 修订后的"是否可被租户采用"。 */
    val tenantUsable: Boolean = false,
    /** 修订后的"采用后能否被租户定制"。**只影响新采用**，不回改已采用的租户角色（AD-4）。 */
    val tenantCustomizable: Boolean = false,
    /** 修订后的"是否允许手工授予"。 */
    val isAssignable: Boolean = true,
    /** 来源（不可变）。 */
    val source: TemplateSource = TemplateSource.BUILTIN,
    /** 码集合形态（不可变：改形态＝换一个模板，T-INV-6）。 */
    val codeSetKind: RoleTemplateCodeSetKind = RoleTemplateCodeSetKind.EXPLICIT,
    /** 修订后的显式码（`ALL_TENANT_CODES` 形态恒为空集）。 */
    val resourceCodes: Set<String> = emptySet(),
    /** 修订后的保留码。 */
    val retainedCodes: Set<String> = emptySet(),
    /** 本次实际改了哪些字段（读侧据此决定要不要重算派生展示，例如 `tenantUsable` 变化）。 */
    val changedFields: Set<RoleTemplateChangeField> = emptySet(),
) : PlatformEvent

/** PE2 的"改了哪些字段"（枚举而不是字符串：消费方要能 `when` 穷尽，拼错的字符串只会静默失配）。 */
enum class RoleTemplateChangeField {
    /** 模板名（展示字段）。 */
    NAME,

    /** 适用说明（展示字段）。 */
    DESCRIPTION,

    /** 是否可被租户采用。 */
    TENANT_USABLE,

    /** 采用后能否被租户定制（只影响新采用）。 */
    TENANT_CUSTOMIZABLE,

    /** 是否允许手工授予。 */
    IS_ASSIGNABLE,

    /** 显式码集合。 */
    RESOURCE_CODES,

    /** 保留码（自锁守卫）。 */
    RETAINED_CODES,
}

/**
 * PE3 `RoleTemplateRetiredEvt`：模板已退役。
 *
 * **不关闭既有引用**（TM-5：退役只禁止新的采用），因此本事件**不携带任何影响面统计**：
 * 影响面属于 RM1（本轮不提供），而"退役时有多少租户在用"这个数字在事件里
 * 只是一份立刻会过期的快照。
 */
data class RoleTemplateRetiredEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    /** 恒为 `null`（平台级事实）。 */
    val tenantId: Long? = null,
    /** 模板标识。 */
    val templateCode: String = "",
    /** 采用时写进租户角色的 `code`。 */
    val roleCode: String = "",
    /** 退役时刻（＝[occurredAt]，业务时刻单独携带）。 */
    val retiredAt: Instant = Instant.now(),
) : PlatformEvent

/** PE4 `RoleTemplateRevivedEvt`：模板已重启（重新允许被新采用）。 */
data class RoleTemplateRevivedEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    /** 恒为 `null`（平台级事实）。 */
    val tenantId: Long? = null,
    /** 模板标识。 */
    val templateCode: String = "",
    /** 采用时写进租户角色的 `code`。 */
    val roleCode: String = "",
) : PlatformEvent
