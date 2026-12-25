package com.kmpc.enrollment.domain.student

import com.kmpc.platform.domain.DomainEvent
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/*
 * enrollment 的**学生侧**领域事件（EE1、EE2、EE7）。
 *
 * ## 命名纪律（两个 hard constraint）
 *
 * ① **过去式 + `Evt` 后缀**（`DomainEvent` 的 KDoc）；
 * ② **不得与别的上下文重名**——`JacksonOutboxEventCodec` 按事件的 **simpleName** 登记落库类型名，
 *    两个同名类会互相顶掉（发件箱按名字序列化，冲突时表现为"某些事件反序列化到错误的类型"）。
 *    本文件已避开 org 的 `…Evt` 命名空间（无 `Student*`）。
 *
 * ## 为什么事件要带 tenantId
 *
 * 事件的消费方（投影、审计、将来的跨上下文联动）在平台级发件箱里只拿到事件负载，
 * 分表派生规则不写在事件里；带上租户号能让消费方**不反查聚合**就知道这条事实属于谁。
 * 与 org-structure 的领域事件同一口径。
 *
 * ## 事件里**没有**的东西
 *
 * 学籍号、班级信息、账号信息、**监护人**：EC1 的纪律是"建档不产生归属、不落班级、不触发账号开通"，
 * 事件负载跟着这条纪律走——把班级塞进建档事件等于在事件里发明一个不存在的归属。
 * 监护人同理：EE1/EE7 **不携带**监护人字段，家长联系人有自己的事件（EE8~EE10，`domain/guardian/GuardianEvents.kt`）。
 */

/**
 * EE1 `StudentRegisteredEvt` —— 学生建档（端点 48，EC1）。
 *
 * [birthDate] / [gender] 可为 `null`（未填）——**`null` 是事实，不是"待补"**：
 * 用哨兵值（比如 `1970-01-01`）会让"填了 1970-01-01 的学生"与"没填的学生"无法区分。
 */
data class StudentRegisteredEvt(
    val studentId: Long,
    val tenantId: Long,
    val name: String,
    /** 性别：自由文本（不校验枚举，v4 刻意不做性别字典）。 */
    val gender: String? = null,
    val birthDate: LocalDate? = null,
    /** 建档的操作时刻。 */
    val registeredAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = studentId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

/**
 * EE2 `StudentLeftEvt` —— 学生离校（端点 52，EC5）。
 *
 * ## 一次离校发 1 条 EE2 + N 条 EE5
 *
 * [leftDate] 同时是被关闭关系的 `validTo` **取值上界**（应用层取
 * `min(leftDate, 班级生效结束日)`），因此消费方拿到本事件就能算出"这个学生的归属最多活到哪天"。
 * 级联关闭的 N 条 `ClazzMembershipClosedEvt` 是**命令编排**的结果（同一事务、同一 `commandId`），
 * 不是本事件的"反应式听众"——本域一个事件监听器都不需要（`PLAN.md` §4.3）。
 *
 * ## `leftDate` 与 `leftAt` 是两个时刻
 *
 * [leftDate] 是**业务日**（离校生效的自然日，允许补录历史），[leftAt] 是**操作时刻**
 * （`EnrollmentCommandMeta.requestedAt`）。与 EC4 的 `validTo` / `closeDate` 同一口径：
 * 业务事实与操作事实各自留痕，不互相顶替。
 */
data class StudentLeftEvt(
    val studentId: Long,
    val tenantId: Long,
    /** 离校日（业务日）。 */
    val leftDate: LocalDate,
    /** 离校原因（自由文本，命令必填）。 */
    val reason: String,
    /** 操作时刻。 */
    val leftAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = studentId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

/**
 * EE7 `StudentRevisedEvt` —— 学生档案更正（端点 56，EC7，S5 交付）。
 *
 * ## 它为什么是"读模型刷新的必要补充"
 *
 * 其余六个 enrollment 事件**都不携带档案字段的新值**：`ClazzMembershipOpenedEvt` 只说
 * "谁进了哪个班"，姓名录错之后 RM4/RM5 会一直显示旧名。本事件带上**更正后的全量值**，
 * 读侧不需要按 [changedFields] 做增量拼装（`domain-events.md` EE7 备注 1）。
 *
 * ## [changedFields] 与"全量值"是两个不同的东西，都要带
 *
 * `gender` / `birthDate` 可空，**只看取值无法区分"未修改"与"清空"**（两者都在事件里是 `null`）；
 * [changedFields] 把"本次真正变了哪几项"显式写下来，取值是
 * `name` / `gender` / `birthDate` 的非空子集（见 `Student.FIELD_*`）。
 *
 * ## 它**不**承载的东西
 *
 * 不带 `status`（状态迁移是 [StudentLeftEvt] 的职责）、不带学籍号（一经建档不可改）、
 * 不带班级信息（档案更正**不触发任何级联**：归属只认 `studentId`，不认姓名）。
 */
data class StudentRevisedEvt(
    val studentId: Long,
    val tenantId: Long,
    /** 更正后的姓名（**全量值**，不是差分）。 */
    val name: String,
    /** 更正后的性别（可空）。 */
    val gender: String? = null,
    /** 更正后的出生日期（可空）。 */
    val birthDate: LocalDate? = null,
    /** 更正原因（自由文本，命令必填），供追溯与审计。 */
    val reason: String,
    /** 本次真正变化的字段名（`name` / `gender` / `birthDate` 的非空子集）。 */
    val changedFields: List<String>,
    /** 操作时刻。 */
    val revisedAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = studentId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent
