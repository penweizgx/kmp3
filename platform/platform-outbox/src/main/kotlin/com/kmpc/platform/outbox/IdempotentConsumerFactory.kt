package com.kmpc.platform.outbox

import com.kmpc.platform.outbox.codec.JacksonOutboxEventCodec

/**
 * 事件类型注册贡献点。
 *
 * 各限界上下文实现本接口并暴露为 Bean，`OutboxAutoConfiguration` 会在装配编解码器时
 * 依次调用，把"本上下文会写进 Outbox 的事件类型"集中登记。
 */
fun interface OutboxEventTypeRegistrar {

    /** 向编解码器注册本上下文的事件类型。 */
    fun register(codec: JacksonOutboxEventCodec)
}

/**
 * 幂等消费者工厂。
 *
 * 业务上下文在自己的监听适配器里用 `factory.wrap("billing-账单投影", delegate)` 包一层，
 * 即获得事件 ID 级幂等，无需关心去重表与事务边界。
 */
class IdempotentConsumerFactory(
    private val deduplication: EventDeduplicationStore,
    private val transactions: TransactionBoundary,
    private val tenantDeduplication: EventDeduplicationStore = deduplication,
    private val tenantTransactions: TransactionBoundary = transactions,
    private val platformDeduplication: EventDeduplicationStore = deduplication,
    private val explicitScopeRequired: Boolean = false,
) {

    fun wrap(consumerName: String, delegate: EventConsumer): IdempotentEventConsumer {
        check(!explicitScopeRequired) { "数据库隔离模式必须显式选择消费事务归属" }
        return wrap(consumerName, delegate, deduplication, transactions)
    }

    fun wrapPlatform(consumerName: String, delegate: EventConsumer): IdempotentEventConsumer =
        wrap(consumerName, delegate, platformDeduplication, transactions)

    fun wrapTenant(consumerName: String, delegate: EventConsumer): IdempotentEventConsumer =
        wrap(consumerName, delegate, tenantDeduplication, tenantTransactions)

    private fun wrap(
        consumerName: String,
        delegate: EventConsumer,
        store: EventDeduplicationStore,
        boundary: TransactionBoundary,
    ): IdempotentEventConsumer {
        require(consumerName.isNotBlank()) { "消费方名称不能为空" }
        return IdempotentEventConsumer(consumerName, delegate, store, boundary)
    }
}
