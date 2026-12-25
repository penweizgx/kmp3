package com.kmpc.enrollment.domain.guardian

import com.kmpc.platform.domain.DomainEvent
import java.time.Instant
import java.util.UUID

/**
 * 家长联系人的领域事件（EE8~EE10，`GUARDIAN-PLAN.md` §5.1）。
 *
 * ## 纪律（与 `StudentEvents.kt` / `MembershipEvents.kt` 逐条相同）
 *
 * - 命名：**过去式 + `Evt` 后缀**，表示"已经发生的事实"；
 * - `simpleName` **必须全局唯一**：发件箱编解码（`JacksonOutboxEventCodec`）按 simpleName
 *   登记落库的类型名，重名会把一类事件反序列化成另一类（本文件三个名字都带 `GuardianContact` 前缀）；
 * - `aggregateId` = **联系人** id（本聚合的根是联系人，不是学生）；
 * - 事件都带 `tenantId`：平台级发件箱里消费方只拿到负载，不带就得反查；
 * - `null` 是**事实**（"这位家长没登记姓名"），不是"待补"——**禁止**用空串/哨兵值表达缺失；
 * - 只**追加**事件、不重排既有 EE1~EE7（落库的类型名与历史数据绑定）。
 *
 * ## 为什么没有 `sourceCommandId` / `reason`
 *
 * `sourceCommandId`：与归属不同，联系人一次命令只写一条事实，"哪个请求产生了这个聚合"
 * 已由 `t_enrollment_command.aggregate_id` 记全，再加一列是冗余（`GUARDIAN-PLAN.md` §5.1）。
 * `reason`：联系人是高频小改（改个号码），强制填原因只会制造噪音；变更内容由 EE9 的
 * `changedFields` + 命令幂等记录承担（同上，D12）。
 */
data class GuardianContactAddedEvt(
    val contactId: Long,
    val studentId: Long,
    val tenantId: Long,
    val name: String? = null,
    val phone: String,
    val relation: String? = null,
    val addedAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = contactId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

/**
 * 联系人被更正（EE9）。
 *
 * ## 为什么带**全量值** + `changedFields`，而不是只带差量
 *
 * 与 EE7（`StudentRevisedEvt`）同一理由：`name` / `relation` 可空，**只看取值分不清
 * "本次没改"与"本次清空"**（两者都是 `null`），而读侧的投影必须能分辨；`phone` 同理
 * （"没改电话"与"电话本来就该是这个"对投影是同一件事，对审计不是）。
 *
 * `changedFields` 是 `name` / `phone` / `relation` 的**非空子集**（至少一项，R9）。
 * 它必须随回执落进 `t_enrollment_command.event_types`，否则幂等重放拿到的回执与首次不同。
 */
data class GuardianContactRevisedEvt(
    val contactId: Long,
    val studentId: Long,
    val tenantId: Long,
    val name: String? = null,
    val phone: String,
    val relation: String? = null,
    val changedFields: List<String>,
    val revisedAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = contactId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

/**
 * 联系人被删除（EE10，**终态**）。
 *
 * 删除是逻辑删除（`opt_deleted = 行 id`），本事件是"这条联系人不再是该学生的联系人"的
 * 业务事实；物理行仍在，审计与修复脚本用原生 SQL 仍读得到（`@SQLRestriction` 只作用于 JPA 路径）。
 *
 * 带 `phone` 是**刻意**的：按电话反查的读模型要清理索引时不必反查这张行
 * （事件只带"发生过什么"，不带"去哪查更多"）。
 */
data class GuardianContactRemovedEvt(
    val contactId: Long,
    val studentId: Long,
    val tenantId: Long,
    val phone: String,
    val removedAt: Instant,
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String? = contactId.toString(),
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent
