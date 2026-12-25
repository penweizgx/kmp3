package com.kmpc.platform.outbox.jpa

import com.kmpc.platform.domain.DomainEvent
import com.kmpc.platform.outbox.EventDeduplicationStore
import com.kmpc.platform.outbox.OutboxChannel
import com.kmpc.platform.outbox.OutboxRouting
import jakarta.persistence.EntityManager
import java.time.Clock
import java.time.Instant

/**
 * 幂等去重存储：`(event_id, consumer)` 唯一。
 *
 * 预检查负责快路径跳过；`flush()` 让唯一约束**当场**生效，把并发窗口缩到最小。
 * 真出现并发穿透时，唯一约束异常会向上冒泡并回滚整个消费事务——投递器据此安排重试，
 * 下一轮预检查必然看到先行者写入的去重行，因此不会重复执行、也不会永久卡住。
 */
abstract class ConsumedEventStore<T : ConsumedEventEntity>(
    protected val entityManager: EntityManager,
    private val entityClass: Class<T>,
    /** 本存储对应的通道（与发件箱通道一致）。 */
    val channel: OutboxChannel,
) {

    protected abstract fun newEntity(): T

    private val entityName: String = entityClass.simpleName

    /**
     * 尝试标记已消费。
     *
     * 必须在事务内调用（`persist` + `flush` 需要活动事务）。
     *
     * @return true 表示首次消费，应继续业务处理；false 表示已消费过，应跳过
     */
    fun markConsumed(eventId: String, consumer: String, now: Instant): Boolean {
        val existing = entityManager.createQuery(
            "select count(c) from $entityName c where c.eventId = :eventId and c.consumer = :consumer",
            Long::class.java,
        )
            .setParameter("eventId", eventId)
            .setParameter("consumer", consumer)
            .singleResult

        if (existing > 0) return false

        val entity = newEntity()
        entity.eventId = eventId
        entity.consumer = consumer
        entity.consumedAt = now
        entityManager.persist(entity)
        entityManager.flush()
        return true
    }

    /** 某消费方已消费记录数（测试/诊断用）。 */
    fun countConsumed(consumer: String): Long = entityManager.createQuery(
        "select count(c) from $entityName c where c.consumer = :consumer",
        Long::class.java,
    )
        .setParameter("consumer", consumer)
        .singleResult
}

/** 租户去重存储：SQL 命中 `t_consumed_event`，需租户上下文。 */
class TenantConsumedEventStore(entityManager: EntityManager) : ConsumedEventStore<TenantConsumedEventEntity>(
    entityManager = entityManager,
    entityClass = TenantConsumedEventEntity::class.java,
    channel = OutboxChannel.TENANT,
) {
    override fun newEntity(): TenantConsumedEventEntity = TenantConsumedEventEntity()
}

/** 平台去重存储：SQL 命中 `p_consumed_event`，无租户后缀。 */
class PlatformConsumedEventStore(entityManager: EntityManager) : ConsumedEventStore<PlatformConsumedEventEntity>(
    entityManager = entityManager,
    entityClass = PlatformConsumedEventEntity::class.java,
    channel = OutboxChannel.PLATFORM,
) {
    override fun newEntity(): PlatformConsumedEventEntity = PlatformConsumedEventEntity()
}

/**
 * 按事件归属路由到对应去重表。
 *
 * 路由规则与发件箱写入完全一致（同一个 [OutboxRouting]），保证"事件写在哪个租户的发件箱，
 * 去重就记在哪个租户的去重表"。
 */
class OutboxEventDeduplicationStore(
    private val tenantStore: TenantConsumedEventStore,
    private val platformStore: PlatformConsumedEventStore,
    private val clock: Clock = Clock.systemUTC(),
) : EventDeduplicationStore {

    override fun markConsumed(event: DomainEvent, consumer: String): Boolean {
        val now = Instant.now(clock)
        val eventId = event.eventId.toString()
        return when (OutboxRouting.channelOf(event)) {
            OutboxChannel.PLATFORM -> platformStore.markConsumed(eventId, consumer, now)
            OutboxChannel.TENANT -> tenantStore.markConsumed(eventId, consumer, now)
        }
    }
}
