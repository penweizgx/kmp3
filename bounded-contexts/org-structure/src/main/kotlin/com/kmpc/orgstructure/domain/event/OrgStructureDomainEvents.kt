package com.kmpc.orgstructure.domain.event

import com.kmpc.contracts.vo.DayType
import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.orgstructure.domain.orgnode.CampusConfigValue
import com.kmpc.platform.domain.DomainEvent
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/*
 * org-structure 的**上下文内部**领域事件（E1、E2、E3、E7）。
 *
 * 为什么不放 `_contracts`：契约模块只承载**跨边界**的东西（REFACTORING_PLAN §2.2 补充）。
 * 这四个事件目前没有其他上下文订阅（`ClazzOpened/Modified/ClosedEvt` 与
 * `CalendarDayOverridden/RestoredEvt` 才是跨边界的，它们在 `_contracts` 里）。
 * 一旦 Phase 4.1 有下游（例如 identity 订阅组织变更刷新可见范围），
 * 搬迁动作是"移到 `_contracts` 并登记进 `OrgStructureEventTypeRegistrar`"——
 * 事件类型名保持不变，历史发件箱记录仍可解码。
 *
 * 它们仍是**租户事件**（不实现 `PlatformEvent`）：写入 `t_outbox_event_<tenantId>`，
 * 因此发布时必须存在租户上下文（缺失即快速失败，见 ADR-0003）。
 */

/**
 * E1 `CampusOpenedEvt` —— 校区建立（`OrgNodeType.CAMPUS`）。
 *
 * **没有 `parentId`**（2026-09 口径）：校区是与总部同级的顶层单位，
 * 它挂在哪个节点下这件事已经不存在了。事件里的 `nodeId` 自带租户前缀
 * （`租户 id + 单位序号`），归属信息不丢。
 *
 * **`stage`（V4.4 §8.1-OC3 扩展携带）**：校区学段，决定该校区班级可用的年级域。
 * 建校区时必填（领域守卫），因此这里的 `null` 只可能来自**历史事件**（本列引入之前的事件记录）
 * 的兼容解码，不由新建路径产生。
 */
data class CampusOpenedEvt(
    val nodeId: Long,
    val tenantId: Long,
    val name: String,
    /** 地址 JSON 文本；null = 未填。 */
    val address: String? = null,
    /** 校区学段。 */
    val stage: SchoolStage? = null,
    val openedAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = nodeId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

/**
 * OC4 `CampusStageRevisedEvt` —— 校区学段修改（端点 T13）。
 *
 * **前后值都要带上**：学段是"该校区班级年级域的答案"，下游（读侧派生、将来的组织投影）
 * 必须能在不反查聚合的情况下知道"从什么改成了什么"——只带新值的话，
 * "这次改动是否解释了历史年级"就无法回答。
 *
 * `reason` 是**操作留痕**（学段变更会重解释年级域），可为空；
 * `previousStage` 可为空：存量校区（本列引入前建的行）的学段确实是"未设置"。
 */
data class CampusStageRevisedEvt(
    val nodeId: Long,
    val tenantId: Long,
    /** 变更前的学段；null = 原本未设置（存量校区）。 */
    val previousStage: SchoolStage? = null,
    val newStage: SchoolStage,
    val reason: String? = null,
    val revisedAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = nodeId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

/**
 * 校区扩展配置修改事件。
 *
 * 只携带本次真正变化的键；值为 null 表示该键被清空。无变化时聚合不会注册本事件。
 */
data class CampusConfigRevisedEvt(
    val nodeId: Long,
    val tenantId: Long,
    val changed: Map<String, CampusConfigValue?>,
    val reason: String? = null,
    val revisedAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = nodeId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

/** E2 `DepartmentCreatedEvt` —— 部门建立（`OrgNodeType.DEPARTMENT`）。 */
data class DepartmentCreatedEvt(
    val nodeId: Long,
    val tenantId: Long,
    val parentId: Long,
    val name: String,
    val address: String? = null,
    val createdAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = nodeId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

/**
 * E3 `OrgNodeRenamedEvt` —— 节点信息变更（名称与地址合并为一次"信息变更"）。
 *
 * 蓝图把它记作"改名不改层级"的不变量载体：`type` 与 `parentId` 都带在事件里，
 * 是为了让下游（RM1 全路径投影）能在不反查聚合的情况下重算子链。
 */
data class OrgNodeRenamedEvt(
    val nodeId: Long,
    val tenantId: Long,
    val type: OrgNodeType,
    val parentId: Long? = null,
    val name: String,
    val address: String? = null,
    val changedAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = nodeId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

/**
 * E7 `GlobalCalendarImportedEvt` —— 全局节假日模板按年整体替换（R6，仅平台运营执行）。
 *
 * `calendarId` 取 `"<tenantId>-<year>"`（见 [com.kmpc.orgstructure.domain.calendar.Calendar]）：
 * 全局模板没有 `campusId` 维度，身份就是"哪一年"。
 */
data class GlobalCalendarImportedEvt(
    val calendarId: Long,
    val tenantId: Long,
    val year: Int,
    val days: List<GlobalCalendarDay>,
    val importedAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = calendarId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

/**
 * 全局模板行的事件快照。
 *
 * 不复用 `_contracts` 的 `CalendarDay`：那个类型是**跨边界读模型**快照（含派生后的
 * 合成结果语义），而这里是"模板里写了哪几行"的写入事实。两者一旦合并，
 * 下游就无法区分"某天被显式标为 HOLIDAY"与"某天因无行而被推断"。
 * 类型取值限定 `HOLIDAY` / `ADJUSTED_WORKDAY`（R6）。
 */
data class GlobalCalendarDay(
    val date: LocalDate,
    val type: DayType,
    val remark: String? = null,
)
