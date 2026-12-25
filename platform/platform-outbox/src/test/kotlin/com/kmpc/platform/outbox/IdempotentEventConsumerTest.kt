package com.kmpc.platform.outbox

import com.kmpc.platform.domain.DomainEvent
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.persistence.tenant.TenantContextMissingException
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 幂等消费测试（AD-3「订阅方幂等消费，事件 ID 去重表」）。
 *
 * 三个关键性质：
 * 1. 重复投递不重复执行业务（去重表预检查）；
 * 2. **消费失败回滚时去重行一并回滚**——否则失败的事件会被永久吞掉；
 * 3. 去重与业务写在同一事务，租户/平台事件各记各自去重表。
 */
class IdempotentEventConsumerTest : OutboxTestBase() {

    @Autowired
    private lateinit var scopedFactory: IdempotentConsumerFactory

    @Test
    fun `平台事件在写入租户的消费方按各租户独立去重`() {
        val event = TenantRegisteredEvt()
        val delegate = CountingConsumer()
        val consumer = scopedFactory.wrapTenant("测试消费方-跨库", delegate)
        for (tenantId in listOf(OutboxTestSchema.TENANT_A, OutboxTestSchema.TENANT_B)) {
            TenantContext.runWith(tenantId) {
                consumer.consume(event)
                consumer.consume(event)
            }
        }

        assertEquals(listOf<Long?>(OutboxTestSchema.TENANT_A, OutboxTestSchema.TENANT_B), delegate.tenantWhileHandling)
        assertEquals(1, rowCount(OutboxTestSchema.CONSUMED_A))
        assertEquals(1, rowCount(OutboxTestSchema.CONSUMED_B))
        assertEquals(0, modulePlatformConsumedCount())
    }

    /** 计数消费方：记录处理过的事件与处理时的租户上下文，可注入失败。 */
    private class CountingConsumer : EventConsumer {

        val handled = mutableListOf<String>()
        val tenantWhileHandling = mutableListOf<Long?>()
        var failure: Exception? = null

        override fun consume(event: DomainEvent) {
            failure?.let { throw it }
            handled += event.eventId.toString()
            tenantWhileHandling += TenantContext.current()
        }
    }

    private fun factory(): IdempotentConsumerFactory = IdempotentConsumerFactory(deduplication, transactions)

    @Test
    fun `同一事件重复投递只执行一次业务处理`() {
        val event = OrderPlacedEvt(aggregateId = "order-1")
        val consumer = CountingConsumer()
        val wrapped = factory().wrap("测试消费方", consumer)

        TenantContext.runWith(OutboxTestSchema.TENANT_A) {
            wrapped.consume(event)
            wrapped.consume(event)
            wrapped.consume(event)
        }

        assertEquals(1, consumer.handled.size, "重复投递必须被去重表拦住")
        assertEquals(1, rowCount("${OutboxTestSchema.CONSUMED_A}"))
        assertTrue(
            consumer.tenantWhileHandling.all { it == OutboxTestSchema.TENANT_A },
            "消费租户事件时必须处于该租户上下文：${consumer.tenantWhileHandling}",
        )
    }

    @Test
    fun `消费失败回滚后去重行一并回滚可重新消费`() {
        val event = OrderPlacedEvt(aggregateId = "order-1")
        val consumer = CountingConsumer().apply { failure = IllegalStateException("业务校验失败") }
        val wrapped = factory().wrap("测试消费方", consumer)

        assertFailsWith<IllegalStateException> {
            TenantContext.runWith(OutboxTestSchema.TENANT_A) { wrapped.consume(event) }
        }

        assertEquals(0, rowCount("${OutboxTestSchema.CONSUMED_A}"), "消费事务回滚必须连同去重行一起回滚，否则事件被永久吞掉")

        consumer.failure = null
        TenantContext.runWith(OutboxTestSchema.TENANT_A) { wrapped.consume(event) }

        assertEquals(1, consumer.handled.size, "重试应能真正执行业务处理")
        assertEquals(1, rowCount("${OutboxTestSchema.CONSUMED_A}"))
    }

    @Test
    fun `不同消费方对同一事件各自独立去重`() {
        val event = OrderPlacedEvt(aggregateId = "order-1")
        val consumerOne = CountingConsumer()
        val consumerTwo = CountingConsumer()

        TenantContext.runWith(OutboxTestSchema.TENANT_A) {
            factory().wrap("消费方一", consumerOne).consume(event)
            factory().wrap("消费方二", consumerTwo).consume(event)
            factory().wrap("消费方一", consumerOne).consume(event)
        }

        assertEquals(1, consumerOne.handled.size)
        assertEquals(1, consumerTwo.handled.size)
        assertEquals(2, rowCount("${OutboxTestSchema.CONSUMED_A}"))
    }

    @Test
    fun `平台事件去重记入平台表且不需要租户上下文`() {
        val platformEvent = TenantRegisteredEvt()
        val consumer = CountingConsumer()
        val wrapped = factory().wrap("平台消费方", consumer)

        wrapped.consume(platformEvent)
        wrapped.consume(platformEvent)

        assertEquals(1, consumer.handled.size)
        assertEquals(1, modulePlatformConsumedCount(), "只数本模块消费方：平台去重表里可能有别人的行")
        assertEquals(0, rowCount("${OutboxTestSchema.CONSUMED_A}"), "平台事件的去重不得落到任何租户表")
        assertTrue(consumer.tenantWhileHandling.all { it == null }, "平台事件消费期间不应有租户上下文")
    }

    @Test
    fun `租户事件缺少租户上下文时去重快速失败`() {
        val wrapped = factory().wrap("测试消费方", CountingConsumer())

        assertFailsWith<TenantContextMissingException> { wrapped.consume(OrderPlacedEvt()) }

        assertEquals(0, rowCount("${OutboxTestSchema.CONSUMED_A}"))
        assertEquals(0, modulePlatformConsumedCount(), "缺少租户上下文不得降级写平台去重表")
    }
}
