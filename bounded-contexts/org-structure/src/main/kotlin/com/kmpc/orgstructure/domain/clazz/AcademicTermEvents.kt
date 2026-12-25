package com.kmpc.orgstructure.domain.clazz

import com.kmpc.platform.domain.DomainEvent
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * 学期聚合的上下文内领域事件（上下文内部，暂不跨上下文发布）。
 *
 * 这些事件先保留在 org-structure 模块内；只有被 enrollment/staffing/attendance 等
 * 上下文订阅后，才搬迁到 `:bounded-contexts:_contracts` 并注册到 Outbox 类型目录。
 * 事件字段必须足够喂养读模型，避免投影执行后再反查聚合补字段。
 */

/**
 * OE1：学期已定义（升级型 / 自由型）。
 *
 * `year` 与 `ordinalInYear` 都是**最终值**（不是提交值，也不是待算值）：
 * `year` = 人工提交值或系统推定值，`ordinalInYear` = 系统按 `(fromDate, toDate, termId)` 排定的位次。
 * 读模型与回查因此**不需要重算**——回放与排查时直接看到当年归属。
 * `yearWarning` 不进事件：它是读侧启发式，不落库、不发事件、不影响派生（C12）。
 */
data class AcademicTermDefinedEvt(
    val termId: Long,
    val tenantId: Long,
    val campusId: Long?,
    val termType: AcademicTermType,
    val name: String,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    /** 学年标识的最终值（人工填或推定所得）；自由型为 `null`。 */
    val year: Int?,
    /** 系统排定的学年内序号（1..N）；自由型为 `null`。 */
    val ordinalInYear: Int?,
    val schemeVersion: Int,
    val definedAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = termId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

/**
 * OE2：学期已修订。
 *
 * `yearBefore` / `yearAfter` 让读侧无需重算即可刷新派生年级；
 * `changedFields` 含**被重排的兄弟学期**之外的自身变化字段（`name` / `year` / `fromDate` / `toDate` /
 * `ordinalInYear`）；`reinterpretedHistory` 记录本次是否走了 C13 的「重解释历史」确认路径。
 * 调整后所有引用该学期的班级，其在读期与派生年级都在**读侧**自动变化，不产生任何班级侧写入。
 */
data class AcademicTermRevisedEvt(
    val termId: Long,
    val tenantId: Long,
    val changedFields: Set<String>,
    val beforeName: String,
    val afterName: String,
    val yearBefore: Int?,
    val yearAfter: Int?,
    /** 修订后由系统重新排定的学年内序号；自由型为 `null`。 */
    val ordinalInYear: Int?,
    val beforeFromDate: LocalDate,
    val beforeToDate: LocalDate,
    val afterFromDate: LocalDate,
    val afterToDate: LocalDate,
    /** 本次是否带 `confirmReinterpretHistory` 改动了已被班级引用的 `year` / 边界（C13）。 */
    val reinterpretedHistory: Boolean,
    /** 改动时引用该学期的班级数量（提示文案里的 N）。 */
    val referencedByClazzCount: Int,
    val reason: String,
    val changedAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = termId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent
