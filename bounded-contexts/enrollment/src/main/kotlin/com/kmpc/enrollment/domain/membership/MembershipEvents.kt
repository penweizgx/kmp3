package com.kmpc.enrollment.domain.membership

import com.kmpc.platform.domain.DomainEvent
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/*
 * enrollment 的**归属侧**领域事件（EE3、EE4、EE5）。
 *
 * 命名纪律同 [com.kmpc.enrollment.domain.student.StudentRegisteredEvt]：
 * 过去式 + `Evt` 后缀，且 simpleName 必须全局唯一（发件箱编解码按 simpleName 登记落库类型名）。
 *
 * 本文件按切片**顺序追加**，**不重排**已有类（落库类型名是数据，不是代码风格）：
 * S2 交付 EE3（打开）、S3 交付 EE4（调班）与 EE5（闭合）、S4 追加 EE6（到期收口）。
 */

/**
 * EE3 `ClazzMembershipOpenedEvt` —— 归属打开（端点 49，EC2）。
 *
 * 口径来自 `docs/ddd-modeling-v4/clazz/domain-events.md` §3：本事件**不携带** `validTo`
 * （新建的归属一律是开放的，`validTo` 为空这件事由"没有字段"表达，而不是由 `null` 字段表达），
 * 也**不携带** `campusId` / 班级展示名这类快照——那是读侧按需派生的事实，
 * 塞进事件等于把"事件发生时班级叫什么"冻成契约。
 *
 * [gradeOverride] 是**展示用的覆盖值**，不参与任何守卫：它原样落库、原样进事件，
 * 供读模型（RM4/RM5）决定怎么展示这个学生的年级。
 */
data class ClazzMembershipOpenedEvt(
    val membershipId: Long,
    val studentId: Long,
    val tenantId: Long,
    val clazzId: Long,
    val membershipType: MembershipType,
    val validFrom: LocalDate,
    /** 展示用的年级覆盖值，`null` = 没覆盖（不是"待补"）。 */
    val gradeOverride: String? = null,
    /** 幂等键（`t_enrollment_command.id` 的字符串形式）：把"哪个请求产生了这条事实"留在数据里。 */
    val sourceCommandId: String,
    /** 打开的操作时刻。 */
    val openedAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = membershipId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

/**
 * EE4 `ClazzMembershipTransferredEvt` —— 调班（端点 50，EC3）。
 *
 * ## 一条事件承载**两端**的完整定位
 *
 * 调班在同一次事务里写两条事实（源关系闭合 + 目标关系打开），但**只发一条事件**：
 * 事件同时带 `fromMembershipId`/`fromClazzId` 与 `toMembershipId`/`toClazzId`，
 * 读模型（RM4/RM5）不必回查就能同时更新两边的投影——否则投影中间会出现
 * "既不在源班也不在目标班"的窗口（`domain-events.md` §3 EE4 备注）。
 *
 * 源关系那一侧的闭合**不单独**发 [ClazzMembershipClosedEvt]：追溯单条关系的生命周期时
 * 以本事件为唯一定位口径（设计 EC3 校验 ⑨）。
 *
 * 聚合根是**目标关系**（[aggregateId] = [toMembershipId]），因为这条关系才是"新产生的事实"。
 */
data class ClazzMembershipTransferredEvt(
    val fromMembershipId: Long,
    val toMembershipId: Long,
    val studentId: Long,
    /** 租户号随事件下发（理由同 EE1）：消费方在平台级发件箱里只拿到负载，带租户号可免反查。 */
    val tenantId: Long,
    val fromClazzId: Long,
    val toClazzId: Long,
    /** 调班生效日：目标关系的 `validFrom`，源关系的 `validTo` = 它的前一天。 */
    val effectiveFrom: LocalDate,
    val reason: String,
    /** 幂等键：与源关系、目标关系携带的是同一个命令 id。 */
    val sourceCommandId: String,
    /** 调班的操作时刻。 */
    val transferredAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = toMembershipId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

/**
 * EE5 `ClazzMembershipClosedEvt` —— 归属闭合（端点 51 / EC4 直接触发；EC5 离校时级联触发）。
 *
 * ## 业务日与操作日是**两个**日期
 *
 * [validTo] 是**业务结束日**（闭区间端点，允许补录历史：可以早于今天），
 * [closeDate] 是**操作日**（谁在哪天做了这件事）。二者刻意分开且都入事件：
 * 前端与审计需要的是"学生在这天离开这个班"（[validTo]）与"这条记录是哪天被结束的"（[closeDate]）。
 *
 * ## 关系行从不物理删除
 *
 * 闭合只是把 `valid_to` 从 `null` 写成某个日期，且**不可再改**（不变量 ⑥）。
 * 离校级联触发时 [reason] 必须标明离校来源（设计 EE5 备注），S4 的 EC5 照此填。
 */
data class ClazzMembershipClosedEvt(
    val membershipId: Long,
    val studentId: Long,
    /** 租户号随事件下发（理由同 EE1）。 */
    val tenantId: Long,
    val clazzId: Long,
    /** 业务结束日（闭区间），可早于 [closeDate]（补录历史）。 */
    val validTo: LocalDate,
    val reason: String,
    /** 操作日：发出本命令的那一天。 */
    val closeDate: LocalDate,
    /** 闭合的操作时刻（系统时刻，与业务日 [closeDate] 区分）。 */
    val closedAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = membershipId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

/**
 * EE6 `ClazzMembershipExpiredEvt` —— 到期自动收口（端点 55，EC6）。
 *
 * ## 为什么要和 EE5 分开
 *
 * 两者都让 `validTo` 从"空"变成"某一天"，但**原因是两回事**：EE5 是有人把学生移出了这个班
 * （有 `reason`、有操作日），EE6 是**读侧派生规则的事实补齐**——班级的结束学期早就过去了，
 * 而这条归属一直写着"开放"。读模型（RM5 名册、RM6 到期候选）必须能区分这两者：
 * 前者是业务动作，后者是数据收敛。用同一个事件类型等于把两种事实压成一种。
 *
 * ## [expiredAt] 就是班级的生效结束日
 *
 * 收口不发明新日期：`expiredAt` = 班级 `endTermId` 对应的学期 `toDate`（业务日）。
 * 系统时刻（这批收口是哪台机器、哪一刻跑的）由事件的 `occurredAt` 承担。
 *
 * ## 收口**不结班**
 *
 * EC6 只补归属的事实；班级是否结班仍要人显式发起 OC7（那时结班守卫才能给出正确的答案）。
 */
data class ClazzMembershipExpiredEvt(
    val membershipId: Long,
    val studentId: Long,
    /** 租户号随事件下发（理由同 EE1）。 */
    val tenantId: Long,
    val clazzId: Long,
    /** 班级的生效结束日（业务日；= 结束学期的 `toDate`）。 */
    val expiredAt: LocalDate,
    /** 收口的操作时刻（系统时刻）。 */
    val expiredAtInstant: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String = membershipId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent
