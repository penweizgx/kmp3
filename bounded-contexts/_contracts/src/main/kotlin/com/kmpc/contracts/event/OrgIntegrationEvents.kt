package com.kmpc.contracts.event

import com.kmpc.contracts.vo.CalendarDay
import com.kmpc.contracts.vo.ClazzStatus
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.platform.domain.DomainEvent
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/*
 * org-structure 的**跨上下文**集成事件（发布语言）。
 *
 * 只放被其他上下文订阅的事件：
 * - E4/E5/E6 班级事件 → staffing（任教截断与可见范围）、enrollment（分入班校验/毕业提案）、attendance（点名范围）；
 * - E8/E9 日历覆盖事件 → attendance（点名骨架重算）。
 *
 * 仅本上下文消费的事件（E1 `CampusOpenedEvt`、E2 `DepartmentCreatedEvt`、
 * E3 `OrgNodeRenamedEvt`、E7 `GlobalCalendarImportedEvt`）留在 org-structure 的 `domain` 包内，
 * 不进契约模块——契约模块只承载"跨边界"的东西（§2.2 补充）。
 *
 * 这些是**租户事件**（不实现 `PlatformEvent`）：写入 `t_outbox_event_<tenantId>`，
 * 发布时必须存在租户上下文（缺失即快速失败，见 ADR-0003）。
 */

/*
 * ── 班级事件（E4~E6 + 重开）：2026-10-01 按 V4 单层班级模型重塑 ──────────────
 *
 * 这**四个**事件既是跨上下文集成事件（enrollment/staffing/attendance 在 P3 消费），
 * 也是 org-structure 自己的班级领域事件——V4 起"同一批事件"（不留第二份同名内部事件：
 * 发件箱编解码器按 `simpleName` 登记，同名两类会互相顶掉）。
 *
 * 与 v2 形状的差异（全部是 V4 已退役的东西）：
 * - **删除 `fromDate` / `endDate`**：班级不再自带日期，时间容器是学期（`startTermId`/`endTermId`）；
 * - **删除 `headTeacherId` / `teacherIds`**：班主任与任教归 staffing 的任教段，不由班级事件承载；
 * - 补 `clazzType`（决定要不要派生年级）与 `status`（`ACTIVE`/`CLOSED`，**不看日期**）；
 * - E5 **改名** `ClazzModifiedEvt` → [ClazzRevisedEvt]（v4 没有"modified"这个概念，与命令 OC6 同名同义）；
 * - 新增 [ClazzReopenedEvt]（OE8；重开是误结班的**唯一**更正入口，下游必须能感知）。
 *
 * 留下一份 v2 形状的集成事件，等于让契约继续说"班级有起止日期"——而下游会照着它写代码。
 */

/**
 * E4 `ClazzOpenedEvt` —— 班级开班（供 enrollment/staffing/attendance 消费）。
 *
 * `startGradeLevel` 与 `gradeLevel` **互斥**（升级制给前者、非升级制给后者，可都为空）；
 * `endTermId` 为 `null` = 长期存在（升级制常态），**不是**"未定日期"。
 */
data class ClazzOpenedEvt(
    val clazzId: Long,
    val tenantId: Long,
    val campusId: Long,
    val clazzType: ClazzType,
    val name: String,
    /** 起始学期：所有类型必填，同时是升级制的年级锚点。 */
    val startTermId: Long,
    /** 升级制的起始年级（`GradeLevel.code`）；非升级制恒为 `null`。 */
    val startGradeLevel: String? = null,
    /** 非升级制的静态年级标签；升级制恒为 `null`（年级由派生决定）。 */
    val gradeLevel: String? = null,
    /** 结束学期；`null` = 长期存在。 */
    val endTermId: Long? = null,
    val capacity: Int? = null,
    /** 建班即为 `ACTIVE`（`PLANNED` 态 V4 已取消，"未开始"由读侧派生）。 */
    val status: ClazzStatus,
    val openedAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = clazzId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

/**
 * E5 `ClazzRevisedEvt` —— 班级信息变更（命令 OC6）。
 *
 * 只带**变更后的当前值** + `changedFields`（`name`/`gradeLevel`/`endTermId`/`capacity`）：
 * 消费方要的是"现在长什么样"，历史由发件箱的顺序承担。
 * `campusId`/`clazzType`/`startGradeLevel`/`startTermId` **不在事件里**——它们不可改（§4.3 不变量 8）。
 */
data class ClazzRevisedEvt(
    val clazzId: Long,
    val tenantId: Long,
    val campusId: Long,
    val changedFields: Set<String>,
    val name: String,
    val gradeLevel: String? = null,
    val endTermId: Long? = null,
    val capacity: Int? = null,
    val status: ClazzStatus,
    val reason: String,
    val changedAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = clazzId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

/**
 * E6 `ClazzClosedEvt` —— 班级结班。
 *
 * 关键消费方（context-map C3/C4）：
 * - staffing：**截断在途任教**（唯一监听命令）；
 * - enrollment：**生成整班毕业提案**（人工确认后才执行）。
 *
 * `closedDate` 是**业务日期，只进事件**：班级表没有日期列（C4），它不写回聚合字段。
 * 结班时可选地落一个 `endTermId`（如"集训结束"）。
 */
data class ClazzClosedEvt(
    val clazzId: Long,
    val tenantId: Long,
    val campusId: Long,
    val closedDate: LocalDate,
    val endTermId: Long? = null,
    val reason: String,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = clazzId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

/**
 * OE8 `ClazzReopenedEvt` —— 误结班重开（命令 OC8），`CLOSED` → `ACTIVE`。
 *
 * **无补偿写入**：重开不改 `endTermId`、不恢复任何学生归属（归属的更正走 enrollment）；
 * 它只把状态改回可招生，并把这次更正作为事实广播出去。
 */
data class ClazzReopenedEvt(
    val clazzId: Long,
    val tenantId: Long,
    val campusId: Long,
    val reason: String,
    val reopenedAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = clazzId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

/** E8 `CalendarDayOverriddenEvt` —— 校区日历覆盖（消费方：attendance 重算点名骨架）。 */
data class CalendarDayOverriddenEvt(
    val calendarId: Long,
    val tenantId: Long,
    val campusId: Long,
    val days: List<CalendarDay>,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = calendarId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

/** E9 `CalendarDayRestoredEvt` —— 撤销某日的校区覆盖。 */
data class CalendarDayRestoredEvt(
    val calendarId: Long,
    val tenantId: Long,
    val campusId: Long,
    val date: LocalDate,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = calendarId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent
