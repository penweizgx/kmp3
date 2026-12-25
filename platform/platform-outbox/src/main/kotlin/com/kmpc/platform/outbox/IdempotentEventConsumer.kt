package com.kmpc.platform.outbox

import com.kmpc.platform.domain.DomainEvent

/**
 * 事件消费方契约。
 *
 * 消费方实现业务处理，**不需要**自己写去重逻辑：用 [IdempotentEventConsumer] 包一层即可获得
 * 事件 ID 级幂等（AD-3 的"订阅方幂等消费"）。
 */
fun interface EventConsumer {

    /** 处理一个事件；抛异常表示处理失败，投递器将安排重试。 */
    fun consume(event: DomainEvent)
}

/**
 * 去重标记端口：把 `(eventId, consumer)` 记为已消费。
 *
 * 实现必须**与消费者业务写在同一事务**，否则会出现"业务已写、去重行丢失"或反之的不一致。
 */
fun interface EventDeduplicationStore {

    /**
     * 尝试标记已消费。
     *
     * @return true 表示本次是首次消费，应继续执行业务处理；false 表示已消费过，应跳过
     */
    fun markConsumed(event: DomainEvent, consumer: String): Boolean
}

/**
 * 幂等消费包装器：先落去重标记，再执行业务处理，两者同事务。
 *
 * 语义说明（at-least-once → effectively-once）：
 * - 正常路径：去重表预检查命中 → 跳过业务处理（重复投递被吞掉）；
 * - 竞态路径：两个实例同时预检查通过 → 唯一约束兜底，后者抛异常回滚整个消费事务，
 *   投递器把该事件置为待重试 → 下一轮预检查必然看到先行者写入的去重行 → 跳过。
 *   因此"重复投递"既不会重复执行业务，也不会永久卡住事件。
 */
class IdempotentEventConsumer(
    private val consumerName: String,
    private val delegate: EventConsumer,
    private val deduplication: EventDeduplicationStore,
    private val transactions: TransactionBoundary,
) : EventConsumer {

    /** 消费方名称，作为去重键的一部分；同一业务语义必须始终使用同一名称。 */
    fun consumerName(): String = consumerName

    override fun consume(event: DomainEvent) {
        transactions.inTransaction {
            if (!deduplication.markConsumed(event, consumerName)) {
                return@inTransaction
            }
            delegate.consume(event)
        }
    }
}
