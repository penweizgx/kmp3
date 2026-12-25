package com.kmpc.platform.outbox.jpa

import com.kmpc.platform.outbox.DispatchReport
import com.kmpc.platform.outbox.EventPublisher
import com.kmpc.platform.outbox.OutboxDispatchProperties
import com.kmpc.platform.outbox.OutboxDispatcher
import com.kmpc.platform.outbox.OutboxEventCodec
import com.kmpc.platform.outbox.OutboxTenantRegistry
import com.kmpc.platform.outbox.OutboxEventStatus
import com.kmpc.platform.outbox.PendingOutboxEvent
import com.kmpc.platform.outbox.TransactionBoundary
import com.kmpc.platform.persistence.tenant.TenantContext
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * 默认投递器实现：平台通道 + 每个活跃租户各一条通道。
 *
 * **事务边界（关键设计）**：一轮投递对每条记录拆成三个独立步骤，绝不把"投递"包在一个大事务里：
 * 1. **抢占事务**：查询候选 → 同聚合保序过滤 → 条件更新抢占（`PENDING`/僵尸 `SENDING` → `SENDING`）→ 提交；
 * 2. **事务外投递**：调用 [EventPublisher]（下游消费者自己开事务）；
 * 3. **结算事务**：成功置 `SENT`，失败置退避后的 `PENDING` 或死信 `FAILED`。
 *
 * 之所以必须拆开：若把投递放在抢占事务里，消费者抛出的异常会把该事务标记为 rollback-only，
 * 于是连"记录一次失败、安排重试"都写不进去（提交时抛 `UnexpectedRollbackException`），
 * 事件会永远停在 `SENDING` 直到僵尸回收——重试计数与错误信息全部丢失。
 *
 * **崩溃语义**：步骤 2 与 3 之间进程崩溃时记录停在 `SENDING`，由下一轮的僵尸抢占回收
 * （`locked_at` 早于 [OutboxDispatchProperties.staleClaimTimeout]），因此是 at-least-once 投递，
 * 重复由消费方去重表收敛（见 `IdempotentEventConsumer`）。
 */
class DefaultOutboxDispatcher(
    private val platformStore: PlatformOutboxEventStore,
    private val tenantStore: TenantOutboxEventStore,
    private val hints: OutboxTenantHintIndex?,
    private val codec: OutboxEventCodec,
    private val publisher: EventPublisher,
    private val transactions: TransactionBoundary,
    private val properties: OutboxDispatchProperties,
    private val clock: Clock = Clock.systemUTC(),
    private val lockToken: String = "dispatcher-" + UUID.randomUUID(),
    private val tenantTransactions: TransactionBoundary = transactions,
    private val tenantRegistry: OutboxTenantRegistry? = null,
) : OutboxDispatcher {

    private val log = LoggerFactory.getLogger(javaClass)

    private var lastTenantId = 0L

    override fun dispatchPending(): DispatchReport {
        var report = TenantContext.runWithoutRouting { dispatchLane(platformStore, null, transactions) }

        for (tenantId in nextTenants()) {
            try {
                report += TenantContext.runWith(tenantId) { dispatchLane(tenantStore, tenantId, tenantTransactions) }
            } catch (failure: Exception) {
                log.warn("租户发件箱访问失败，租户={}", tenantId, failure)
            }
        }

        if (!report.isIdle()) {
            log.debug(
                "Outbox 投递完成：抢占 {}、成功 {}、重试 {}、死信 {}、保序跳过 {}、租户通道 {}",
                report.claimed, report.sent, report.retried, report.failed,
                report.skippedForOrdering, report.tenantLanes,
            )
        }
        return report
    }

    @Synchronized
    private fun nextTenants(): List<Long> {
        val registry = tenantRegistry
        if (registry == null) {
            val tenants = mutableListOf<Long>()
            TenantContext.runWithoutRouting {
                transactions.inTransaction { tenants += checkNotNull(hints).findActiveTenants(properties.maxTenantsPerRound) }
            }
            return tenants
        }
        val limit = properties.maxTenantsPerRound
        val next = registry.findReadyAfter(lastTenantId, limit)
        val page = if (next.isEmpty() && lastTenantId != 0L) registry.findReadyAfter(0L, limit) else next
        lastTenantId = page.lastOrNull() ?: 0L
        return page
    }

    private fun dispatchLane(
        store: OutboxEventStore<*>,
        tenantId: Long?,
        boundary: TransactionBoundary,
    ): DispatchReport {
        val now = Instant.now(clock)
        val staleBefore = now.minus(properties.staleClaimTimeout)

        val claimed = mutableListOf<PendingOutboxEvent>()
        var skippedForOrdering = 0

        // ── 步骤 1：抢占（短事务，提交后记录进入 SENDING） ──────────────────────
        boundary.inTransaction {
            val candidates = store.findClaimable(now, staleBefore, properties.batchSize)
            val seenAggregates = mutableSetOf<String>()
            val ordered = candidates.filter { event -> keepInOrder(store, event, seenAggregates) }
            skippedForOrdering = candidates.size - ordered.size

            // bulk update 绕过持久化上下文，先清空以免陈旧托管实体被脏检查写回
            store.clearPersistenceContext()
            for (event in ordered) {
                if (store.claim(event.eventId, lockToken, now, staleBefore)) {
                    claimed += event
                }
            }
        }

        // ── 步骤 2/3：事务外投递，逐条独立事务结算 ─────────────────────────────
        var sent = 0
        var retried = 0
        var failed = 0

        for (event in claimed) {
            val failure = tryPublish(event)

            boundary.inTransaction {
                if (failure == null) {
                    store.markSent(event.eventId, Instant.now(clock))
                    sent++
                } else {
                    val status = store.markAttemptFailed(
                        eventId = event.eventId,
                        error = failure,
                        maxRetries = properties.maxRetries,
                        now = Instant.now(clock),
                        nextRetryDelay = backoffDelay(event.retryCount + 1),
                    )
                    if (status == OutboxEventStatus.FAILED) failed++ else retried++
                }
            }
        }

        return DispatchReport(
            claimed = claimed.size,
            sent = sent,
            retried = retried,
            failed = failed,
            skippedForOrdering = skippedForOrdering,
            tenantLanes = if (tenantId == null) 0 else 1,
        )
    }

    /**
     * 同聚合保序过滤。
     *
     * 同一聚合的事件必须按发生顺序投递，否则下游投影会看到"先改后建"这类乱序事实。
     * 两条规则：①本轮已选中该聚合的更早事件 → 跳过更晚的；②库中存在更早且未结算的事件 → 跳过。
     *
     * @param seenAggregates 本轮（单条通道内）已选中聚合的集合，由调用方按轮创建
     */
    private fun keepInOrder(
        store: OutboxEventStore<*>,
        event: PendingOutboxEvent,
        seenAggregates: MutableSet<String>,
    ): Boolean {
        val aggregateId = event.aggregateId ?: return true
        if (!seenAggregates.add(aggregateId)) return false
        return !store.hasUnsettledPredecessor(aggregateId, event.occurredAt, event.eventId)
    }

    /** 投递一条记录；成功返回 null，失败返回可落库的失败摘要。 */
    private fun tryPublish(event: PendingOutboxEvent): String? =
        try {
            publisher.publish(codec.decode(event.eventType, event.payload))
            null
        } catch (exception: Exception) {
            log.warn(
                "事件投递失败：eventId={} type={} tenant={} 原因={}",
                event.eventId, event.eventType, TenantContext.current() ?: "-", exception.message,
            )
            "投递失败：${exception::class.simpleName}: ${exception.message}"
        }

    /** 指数退避：第 n 次失败等待 `base * 2^(n-1)`，上限 [OutboxDispatchProperties.maxBackoff]。 */
    private fun backoffDelay(attempt: Int): Duration {
        var delay = properties.baseBackoff
        repeat((attempt - 1).coerceAtLeast(0)) {
            delay = if (delay >= properties.maxBackoff) properties.maxBackoff else delay.multipliedBy(2L)
        }
        return if (delay > properties.maxBackoff) properties.maxBackoff else delay
    }
}
