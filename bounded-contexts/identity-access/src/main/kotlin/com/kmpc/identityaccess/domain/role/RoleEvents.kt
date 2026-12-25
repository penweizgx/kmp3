package com.kmpc.identityaccess.domain.role

import com.kmpc.platform.domain.DomainEvent
import java.time.Instant
import java.util.UUID

/*
 * ── 租户角色事件 TE1~TE6（identity-access，聚合 `Role`，`aggregateId = roleId`）──────
 *
 * 与 `domain-events.md` §2 逐条对应；**TE6（`RoleMigratedToTemplateEvt`）自 2026-10-04（S3）
 * 起已落地**（MC1 迁移）。模板侧事件 PE1~PE4 见 `RoleTemplateEvents.kt`。
 *
 * ⚠️ **TE6 与 TE1~TE5 有一处结构性差别**：它的发出者是**命令处理器**而不是聚合
 * （`domain-commands.md` §1.3；聚合的 `migrateToTemplate` 不发事件）——因为一次 MC1
 * 会改多个角色，事件由处理器按角色统一记录，且聚合要保持"只守不变量、不依赖事件基础设施"。
 * 其余纪律（下面三条）对它同样成立。
 *
 * ## 三条贯穿全部租户角色事件的纪律
 *
 * 1. **本地码改名 `localResourceCodes`**（原 `resourceCodes`）：语义收窄为"租户本地的码"，
 *    引用态下为空集。沿用旧名的后果是读库的人以为"这个角色没有权限"——ADR-0008 把这一点
 *    列为必须写清的代价；
 * 2. **`resourceOrigin` / `customized` / `templateCode` 进事件**：它们是
 *    `(templateCode, customized)` 的派生值与原始值，**不是权限快照**，读侧（RM4）必须能
 *    不查库就说出"这个角色从哪来"；
 * 3. **"引用态解析出来的有效权限码集合"绝不进任何事件**（TE3 的反例见 `domain-events.md` §2.4）：
 *    那等于把"会过期的目录/模板快照"重新写进事件流，正是本模型要消灭的根因。
 */

/**
 * TE1 `RoleDefinedEvt`：角色定义（采用总控模板 / 采用后已定制 / 租户自建，三种来源共用）。
 *
 * **消费方**：RM4（租户角色目录投影）、`p_role_template_usage`（仅当 `templateCode ≠ null`）、
 * staffing 的角色存在性查询（读库，不读事件）。
 *
 * ## 与 2026-10-03 之前版本的差别（两处重命名与扩充）
 *
 * - `resourceCodes` → [localResourceCodes]（语义收窄，见文件头第 1 条）；
 * - 新增 [templateCode] / [resourceOrigin] / [customized] / [customizable]。
 *
 * ## `tenantId = null` 的旧语义已废弃
 *
 * 原 KDoc 写"`tenantId` 为 null 表示**内置角色**（平台侧复制到各租户的模板角色）"。
 * 本模型起**内置角色也一定属于某个租户**（`tenantId` 必填），"内置"由 [builtin] 表达：
 * 一个 `tenantId = null` 的角色在表级隔离下无处存放（租户表要按租户路由），
 * 把它留在事件里只会让消费方写出一个永远不成立的分支。字段类型仍是 `Long?`
 * （不强行改签名），但**本模型产生的数据一律非空**。
 */
data class RoleDefinedEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    /** 归属租户；本模型产生的数据一律非空（`null` 只可能来自 2026-10-03 之前的历史行）。 */
    val tenantId: Long? = null,
    /** 角色名称（采用时＝模板 `name` 的拷贝；此后是角色自己的）。 */
    val name: String = "",
    /** 角色 code（＝模板的 `roleCode`，或自建的 code）；**跨上下文自然键**。 */
    val code: String = "",
    /** 是否内置（内置**本体**不可退役、不可改 code；**不等于**不可定制）。 */
    val builtin: Boolean = false,
    /** 是否允许手工授予（三类教师角色为 `false`）。 */
    val isAssignable: Boolean = true,
    /** 能否把权限码存到租户本地（采用时取自模板 `tenantCustomizable`）。 */
    val customizable: Boolean = true,
    /** 引用的模板标识；`null` = 自建态。 */
    val templateCode: String? = null,
    /** 权限码来源态（`(templateCode, customized)` 的派生值）。 */
    val resourceOrigin: RoleResourceOrigin = RoleResourceOrigin.LOCAL,
    /**
     * **本地**权限码清单（引用态恒为空集）。
     *
     * 引用态的**有效**权限码是模板码集合的函数，**不在本事件里**（见文件头第 3 条）。
     */
    val localResourceCodes: Set<String> = emptySet(),
) : DomainEvent

/**
 * TE2 `RoleResourcesChangedEvt`：角色权限码变更（**全量替换后的本地清单**）。
 *
 * 引用态调用 TC3 会**转定制态**，因此本事件同时承载"状态迁移"这一事实：
 * [customized] 由 `false` 变 `true`、[resourceOrigin] 由 `TEMPLATE_REF` 变
 * `TEMPLATE_CUSTOMIZED`。读侧据此才能区分"改了个自建角色的码"与"把一个角色从模板上摘下来了"。
 */
data class RoleResourcesChangedEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    /** 归属租户。 */
    val tenantId: Long? = null,
    /** 角色 code（跨上下文自然键；读侧与 staffing 的授予事实对齐用）。 */
    val code: String = "",
    /** 替换后的全量**本地**权限码清单（不是增量）。 */
    val localResourceCodes: Set<String> = emptySet(),
    /** 变更后是否处于定制态（引用态调用本命令 ⇒ `true`）。 */
    val customized: Boolean = false,
    /** 变更后的来源态。 */
    val resourceOrigin: RoleResourceOrigin = RoleResourceOrigin.LOCAL,
    /** 引用的模板标识；`null` = 自建态。 */
    val templateCode: String? = null,
) : DomainEvent

/**
 * TE3 `RoleRestoredToTemplateEvt`：撤销本地覆盖，回到跟随模板（定制态 ⇒ 引用态）。
 *
 * **刻意只携带 `templateCode`**（不携带"恢复成哪些码"）：恢复后的有效码是**模板当前码集合**
 * 的函数，把那一刻的码集合写进事件等于在本事件里固化一份会过期的快照。
 * 需要看"现在有哪些码"的消费方应当走查询期现算（RM4）。
 */
data class RoleRestoredToTemplateEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    /** 归属租户。 */
    val tenantId: Long? = null,
    /** 角色 code。 */
    val code: String = "",
    /** 恢复后跟随的模板标识（非空：自建角色没有默认可回）。 */
    val templateCode: String? = null,
    /** 恢复时刻（＝[occurredAt]，作为业务时刻单独携带，便于读侧不依赖信封字段）。 */
    val restoredAt: Instant = Instant.now(),
) : DomainEvent

/**
 * TE4 `RoleRetiredEvt`：角色退役。
 *
 * 携带退役**前**的 [resourceOrigin]：重启（TE5）要把它原样带回，而"退役不改变来源"
 * 这条性质只有拿到了退役前的值才能自证。**不携带**生效授予数——它是 staffing 的事实，
 * 与本事件的那一刻绑定没有意义（授予数随时在变）。
 */
data class RoleRetiredEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    /** 归属租户。 */
    val tenantId: Long? = null,
    /** 角色 code。 */
    val code: String = "",
    /** 引用的模板标识；`null` = 自建态。 */
    val templateCode: String? = null,
    /** 退役前的来源态（重启时原样恢复）。 */
    val resourceOrigin: RoleResourceOrigin = RoleResourceOrigin.LOCAL,
    /** 退役时刻（＝[occurredAt]，业务时刻单独携带，理由同 TE3）。 */
    val retiredAt: Instant = Instant.now(),
) : DomainEvent

/**
 * TE5 `RoleRevivedEvt`：角色重启（**不恢复授予关系**——授予事实在 staffing，
 * 撤销的授予不会因为角色重启而回来）。
 */
data class RoleRevivedEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    /** 归属租户。 */
    val tenantId: Long? = null,
    /** 角色 code。 */
    val code: String = "",
    /** 引用的模板标识；`null` = 自建态。 */
    val templateCode: String? = null,
    /** 重启后的来源态（退役期间保持不变）。 */
    val resourceOrigin: RoleResourceOrigin = RoleResourceOrigin.LOCAL,
) : DomainEvent

/**
 * TE6 `RoleMigratedToTemplateEvt`：**存量角色已迁移到模板引用**（MC1 的结果，`domain-events.md` §2.7）。
 *
 * ## 它记的是"运维动作的结果"，不是"角色被重新定义"
 *
 * 因此**不重发** `RoleDefinedEvt`：角色没有被重新定义，重发会让读模型插入第二行，
 * 也会让"角色被创建"这一事实在两个时间点成立（`domain-events.md` §2.7 的理由）。
 * 读模型（RM4）据本事件刷新角色目录投影里的 `origin`。
 *
 * ## [keptLocalCodes] 是**证据字段**，不是权限快照
 *
 * 它 = **迁移前就存在、迁移后被保留在行里的本地码**（MG-3 的回滚依据）。
 * 引用态下这些码**不参与解析**，所以它**不是**"角色现在有哪些权限"——
 * "解析出来的有效码集合"照例不进任何事件（见文件头第 3 条；
 * 迁移不改变有效码集合这一点由 `RoleMigrationSafetyIT` 的双次解析断言守着，不靠事件）。
 *
 * ## 为什么 `resultingOrigin` 可能是 `TEMPLATE_CUSTOMIZED`（这个字段存在的理由）
 *
 * 迁移的安全前提是"不减少任何租户的权限"（MG-2）。本地码 ⊄ 模板码（例如租户手工补过码）
 * 时把它迁成引用态就等于**静默撤权** ⇒ 必须迁成定制态。读侧看到 `TEMPLATE_CUSTOMIZED`
 * 就知道"这个角色迁移后**没有**跟随模板"，而不是想当然地以为它跟着。
 */
data class RoleMigratedToTemplateEvt(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = null,
    override val occurredAt: Instant = Instant.now(),
    /** 归属租户（租户角色事件必填）。 */
    val tenantId: Long? = null,
    /** 角色 code（＝模板的 `roleCode`；迁移**不改变**它）。 */
    val code: String = "",
    /** 接上的模板标识。 */
    val templateCode: String = "",
    /** 迁移结果：`TEMPLATE_REF`（本地码 ⊆ 模板码）或 `TEMPLATE_CUSTOMIZED`（本地码 ⊄ 模板码）。 */
    val resultingOrigin: RoleResourceOrigin = RoleResourceOrigin.TEMPLATE_REF,
    /** 保留在行里的本地码（引用态下不参与解析，作为回滚依据）。 */
    val keptLocalCodes: Set<String> = emptySet(),
    /** 迁移时刻（业务时刻单独携带，理由同 TE3）。 */
    val migratedAt: Instant = Instant.now(),
) : DomainEvent

