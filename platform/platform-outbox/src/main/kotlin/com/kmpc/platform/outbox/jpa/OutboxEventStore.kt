package com.kmpc.platform.outbox.jpa

import com.kmpc.platform.domain.DomainEvent
import com.kmpc.platform.outbox.EncodedOutboxEvent
import com.kmpc.platform.outbox.OutboxChannel
import com.kmpc.platform.outbox.OutboxEventStatus
import com.kmpc.platform.outbox.PendingOutboxEvent
import jakarta.persistence.EntityManager
import java.time.Duration
import java.time.Instant

/**
 * 发件箱存储：抢占、投递结算与同聚合保序查询。
 *
 * **为什么不用 Spring Data Repository**：两条通道的实体类型不同但逻辑完全一致，
 * 直接用 [EntityManager] + 泛型基类即可一份实现覆盖两通道，且抢占语句需要
 * "条件更新 + 影响行数判定"，用 JPQL bulk update 表达最直接、也最容易在两类数据库上验证。
 *
 * **SQL 一律写逻辑表名**：租户通道的语句命中 `t_outbox_event`，由 `platform-persistence`
 * 的 StatementInspector 改写为 `t_outbox_event_<tenantId>`；本模块不做任何表名拼接。
 */
abstract class OutboxEventStore<T : OutboxEventEntity>(
    protected val entityManager: EntityManager,
    private val entityClass: Class<T>,
    /** 本存储对应的发件箱通道。 */
    val channel: OutboxChannel,
) {

    protected abstract fun newEntity(): T

    private val entityName: String = entityClass.simpleName

    /**
     * 写入一条待投递记录（与业务聚合同事务，由调用方事务保证）。
     *
     * 记录初始状态为 [OutboxEventStatus.PENDING]，`next_retry_at` 置为当前时间即可被立即投递。
     */
    fun insert(event: DomainEvent, encoded: EncodedOutboxEvent, now: Instant) {
        val entity = newEntity()
        entity.eventId = event.eventId.toString()
        entity.eventType = encoded.eventType
        entity.aggregateId = event.aggregateId
        entity.payload = encoded.payload
        entity.occurredAt = event.occurredAt
        entity.status = OutboxEventStatus.PENDING
        entity.retryCount = 0
        entity.nextRetryAt = now
        entity.createdAt = now
        entityManager.persist(entity)
    }

    /**
     * 查询可抢占的候选记录。
     *
     * 候选 = ①到期的 `PENDING`；②**僵尸抢占**——停留在 `SENDING` 且 `locked_at` 早于
     * [staleBefore]（抢占者崩溃后无人结算）。②是"投递必达"的关键兜底。
     * 排序按事件发生时间，保证同聚合事件按发生顺序被捞取。
     */
    fun findClaimable(now: Instant, staleBefore: Instant, limit: Int): List<PendingOutboxEvent> {
        val rows = entityManager.createQuery(
            "select e from $entityName e " +
                "where (e.status = :pending and e.nextRetryAt <= :now) " +
                "   or (e.status = :sending and e.lockedAt < :staleBefore) " +
                "order by e.occurredAt asc, e.eventId asc",
            entityClass,
        )
            .setParameter("pending", OutboxEventStatus.PENDING)
            .setParameter("sending", OutboxEventStatus.SENDING)
            .setParameter("now", now)
            .setParameter("staleBefore", staleBefore)
            .setMaxResults(limit)
            .resultList

        return rows.map { it.toPending() }
    }

    /**
     * 原子抢占一条记录。
     *
     * 条件更新（`status` 与到期时间同时作为条件）+ 影响行数判定，保证多实例并发投递时
     * 同一条记录只会被一个实例抢到；不依赖 `SELECT ... FOR UPDATE SKIP LOCKED`，因此
     * H2 与 MySQL 行为一致。
     *
     * @return true 表示抢占成功
     */
    fun claim(eventId: String, lockToken: String, now: Instant, staleBefore: Instant): Boolean {
        val updated = entityManager.createQuery(
            "update $entityName e " +
                "set e.status = :sending, e.lockedBy = :token, e.lockedAt = :now " +
                "where e.eventId = :eventId " +
                "  and ((e.status = :pending and e.nextRetryAt <= :now) " +
                "    or (e.status = :sending and e.lockedAt < :staleBefore))",
        )
            .setParameter("sending", OutboxEventStatus.SENDING)
            .setParameter("token", lockToken)
            .setParameter("now", now)
            .setParameter("eventId", eventId)
            .setParameter("pending", OutboxEventStatus.PENDING)
            .setParameter("staleBefore", staleBefore)
            .executeUpdate()

        return updated == 1
    }

    /**
     * 同聚合并发保护：判断是否存在"更早且仍未结算"的记录。
     *
     * 未结算 = `PENDING` 或 `SENDING`。`FAILED` 视为终态**不阻塞**后续事件——
     * 否则一条死信会把整条聚合事件流卡死；死信重放后的重复由消费方去重表兜住。
     */
    fun hasUnsettledPredecessor(aggregateId: String, occurredAt: Instant, eventId: String): Boolean {
        val count = entityManager.createQuery(
            "select count(e) from $entityName e " +
                "where e.aggregateId = :aggregateId " +
                "  and e.status in (:pending, :sending) " +
                "  and (e.occurredAt < :occurredAt or (e.occurredAt = :occurredAt and e.eventId < :eventId))",
            Long::class.java,
        )
            .setParameter("aggregateId", aggregateId)
            .setParameter("pending", OutboxEventStatus.PENDING)
            .setParameter("sending", OutboxEventStatus.SENDING)
            .setParameter("occurredAt", occurredAt)
            .setParameter("eventId", eventId)
            .singleResult

        return count > 0
    }

    /** 标记投递成功。 */
    fun markSent(eventId: String, now: Instant) {
        val entity = entityManager.find(entityClass, eventId) ?: return
        entity.status = OutboxEventStatus.SENT
        entity.sentAt = now
        entity.lockedBy = null
        entity.lockedAt = null
        onSettledAsSent(eventId)
    }

    /**
     * 投递成功后的通道专属收尾钩子（同事务）。
     *
     * 租户通道用它删除 `p_outbox_tenant_hint` 提示行；平台通道无需处理。
     */
    protected open fun onSettledAsSent(eventId: String) {}

    /**
     * 记录一次投递失败。
     *
     * 未达上限 → 回到 `PENDING` 并按 [nextRetryDelay] 退避；达到 [maxRetries] → 置 `FAILED`（死信）。
     *
     * @return 结算后的状态，便于投递报告区分"重试"与"死信"
     */
    fun markAttemptFailed(
        eventId: String,
        error: String,
        maxRetries: Int,
        now: Instant,
        nextRetryDelay: Duration,
    ): OutboxEventStatus {
        val entity = entityManager.find(entityClass, eventId)
            ?: throw OutboxRecordMissingException(eventId)

        val attempt = entity.retryCount + 1
        entity.retryCount = attempt
        entity.lastError = error.take(OutboxEventEntity.MAX_ERROR_LENGTH)
        entity.lockedBy = null
        entity.lockedAt = null

        return if (attempt >= maxRetries) {
            entity.status = OutboxEventStatus.FAILED
            OutboxEventStatus.FAILED
        } else {
            entity.status = OutboxEventStatus.PENDING
            entity.nextRetryAt = now.plus(nextRetryDelay)
            OutboxEventStatus.PENDING
        }
    }

    /**
     * 重放死信：`FAILED` → `PENDING` 并重置重试计数。
     *
     * 供运维/管理端在修复下游问题后使用；重复投递由消费方去重表保证不会重复执行。
     *
     * @return true 表示确实有一条 `FAILED` 记录被重新入队
     */
    fun requeue(eventId: String, now: Instant): Boolean {
        val updated = entityManager.createQuery(
            "update $entityName e " +
                "set e.status = :pending, e.retryCount = 0, e.nextRetryAt = :now, e.lastError = null " +
                "where e.eventId = :eventId and e.status = :failed",
        )
            .setParameter("pending", OutboxEventStatus.PENDING)
            .setParameter("now", now)
            .setParameter("eventId", eventId)
            .setParameter("failed", OutboxEventStatus.FAILED)
            .executeUpdate()

        return updated == 1
    }

    /** 统计未结算记录数（`PENDING` + `SENDING`），供空租户索引回收使用。 */
    fun countUnsettled(): Long = entityManager.createQuery(
        "select count(e) from $entityName e where e.status in (:pending, :sending)",
        Long::class.java,
    )
        .setParameter("pending", OutboxEventStatus.PENDING)
        .setParameter("sending", OutboxEventStatus.SENDING)
        .singleResult

    /**
     * 清空持久化上下文。
     *
     * 抢占流程"先查询候选、再执行 bulk update"时，查询会把实体载入托管状态；
     * bulk update 绕过持久化上下文，托管实体随即变成陈旧副本。抢占事务是短事务、
     * 不与业务逻辑共享上下文，因此直接清空最安全（杜绝陈旧副本被脏检查写回）。
     */
    fun clearPersistenceContext() {
        entityManager.clear()
    }

    /**
     * 立即把待写 SQL 刷到数据库。
     *
     * 发件箱写入**不能等提交时再 flush**：租户路由依赖 `TenantContext`，而调用方
     * （应用服务/用例）通常用 `TenantContext.runWith { ... }` 包住业务逻辑，
     * 块退出即恢复上下文；若 INSERT 被推迟到事务提交，改写时已无租户上下文，
     * 会以 `TenantContextMissingException` 在**提交阶段**失败（现象是业务逻辑"看起来成功"却提交报错）。
     * 写入即刷出，让"改写所依赖的上下文"与"调用点上下文"严格一致，
     * 同时把约束冲突提前暴露在业务逻辑内。
     */
    fun isJoinedToTransaction(): Boolean = entityManager.isJoinedToTransaction

    fun flush() {
        entityManager.flush()
    }

    private fun OutboxEventEntity.toPending(): PendingOutboxEvent = PendingOutboxEvent(
        eventId = eventId,
        channel = channel,
        eventType = eventType,
        aggregateId = aggregateId.toString(),
        payload = payload,
        occurredAt = occurredAt,
        retryCount = retryCount,
    )
}

/**
 * 租户发件箱存储：SQL 命中 `t_outbox_event`，由租户拦截器追加租户后缀。
 *
 * 额外承担提示表维护：投递成功后删除 `p_outbox_tenant_hint` 中对应提示行，
 * 使租户枚举规模随未投递事件收敛，而不是随历史事件无限增长。
 */
class TenantOutboxEventStore(
    entityManager: EntityManager,
    private val hints: OutboxTenantHintIndex? = null,
) : OutboxEventStore<TenantOutboxEventEntity>(
    entityManager = entityManager,
    entityClass = TenantOutboxEventEntity::class.java,
    channel = OutboxChannel.TENANT,
) {
    override fun newEntity(): TenantOutboxEventEntity = TenantOutboxEventEntity()

    override fun onSettledAsSent(eventId: String) {
        hints?.removeHint(eventId)
    }
}

/** 平台发件箱存储：SQL 命中 `p_outbox_event`，无租户后缀。 */
class PlatformOutboxEventStore(entityManager: EntityManager) : OutboxEventStore<PlatformOutboxEventEntity>(
    entityManager = entityManager,
    entityClass = PlatformOutboxEventEntity::class.java,
    channel = OutboxChannel.PLATFORM,
) {
    override fun newEntity(): PlatformOutboxEventEntity = PlatformOutboxEventEntity()
}

/** 结算时记录已不存在（通常意味着被人工清理）。 */
class OutboxRecordMissingException(eventId: String) :
    IllegalStateException("发件箱记录不存在，无法结算: $eventId")
