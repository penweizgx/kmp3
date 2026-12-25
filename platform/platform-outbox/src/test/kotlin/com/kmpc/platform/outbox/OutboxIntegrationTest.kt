package com.kmpc.platform.outbox

import com.kmpc.platform.domain.DomainEvent
import com.kmpc.platform.persistence.tenant.TenantContext
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Outbox 全链路集成测试：业务事务写入 → 抢占 → 投递 → 幂等消费。
 *
 * 覆盖 Phase 0.4 的三条验收：**事件与业务同事务**、**投递必达**、**消费幂等**。
 * 整条链路跑在真实 Hibernate + Druid 租户改写 + H2 之上，
 * 且测试库不含逻辑表（漏改写必然失败）。
 */
class OutboxIntegrationTest : OutboxTestBase() {

    /** 观察型消费方：记录处理过的事件及其发生时的租户上下文。 */
    private class ObservingConsumer : EventConsumer {

        val handled = mutableListOf<String>()
        val tenantWhileHandling = mutableListOf<Long?>()

        override fun consume(event: DomainEvent) {
            handled += event.eventId.toString()
            tenantWhileHandling += TenantContext.current()
        }

        /** 事件 ID → 处理时的租户上下文。 */
        fun tenantByEvent(): Map<String, Long?> = handled.zip(tenantWhileHandling).toMap()
    }

    /** 组装"投递 + 幂等消费"的完整下游：发布到进程内即交给幂等包装的消费方。 */
    private fun dispatchingTo(consumerName: String, consumer: EventConsumer): OutboxDispatcher {
        val wrapped = IdempotentConsumerFactory(deduplication, transactions).wrap(consumerName, consumer)
        return dispatcher(EventPublisher { event -> wrapped.consume(event) })
    }

    @Test
    fun `业务事务提交后事件经投递到达幂等消费方`() {
        val events = listOf(
            OrderPlacedEvt(aggregateId = "order-1", amount = 1),
            OrderPlacedEvt(aggregateId = "order-2", amount = 2),
        )
        inTransaction { TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(events) } }

        val consumer = ObservingConsumer()
        val report = dispatchingTo("集成测试消费方", consumer).dispatchPending()

        assertEquals(2, report.sent)
        assertEquals(events.map { it.eventId.toString() }.sorted(), consumer.handled.sorted())
        assertEquals(0, rowCount("${OutboxTestSchema.OUTBOX_A}", "status <> 'SENT'"), "投递完成后不得有未结算记录")
        assertEquals(0, moduleHintCount(), "投递完成后本模块租户的提示行应清空")
        assertEquals(2, rowCount("${OutboxTestSchema.CONSUMED_A}"))
    }

    @Test
    fun `消费成功但结算前崩溃时重投不会重复执行业务`() {
        val event = OrderPlacedEvt(aggregateId = "order-1", amount = 7)
        inTransaction { TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(event)) } }

        val consumer = ObservingConsumer()
        val wrapped = IdempotentConsumerFactory(deduplication, transactions).wrap("集成测试消费方", consumer)

        // 场景：消费方已处理完事件，但投递器在"结算"前崩溃（经典 at-least-once 窗口）
        var crashBeforeSettlement = true
        val properties = dispatchProperties()
        val dispatcher = dispatcher(
            EventPublisher { published ->
                wrapped.consume(published)
                if (crashBeforeSettlement) throw RuntimeException("结算前崩溃")
            },
            properties = properties,
        )

        val firstRound = dispatcher.dispatchPending()

        assertEquals(1, firstRound.retried, "未结算的投递必须回到待投递（提示行保留，保证还能被扫到）")
        assertEquals(1, consumer.handled.size, "第一轮业务处理已完成")

        crashBeforeSettlement = false
        clock.advance(properties.baseBackoff)
        val secondRound = dispatcher.dispatchPending()

        assertEquals(1, secondRound.sent, "重复投递必须仍然发生（投递必达优先于去重）")
        assertEquals(1, consumer.handled.size, "重复投递不得重复执行业务（去重表生效）")
        assertEquals(1, rowCount("${OutboxTestSchema.CONSUMED_A}"))
        assertEquals(0, rowCount("${OutboxTestSchema.OUTBOX_A}", "status <> 'SENT'"))
    }

    @Test
    fun `业务事务回滚时事件既不落库也不投递`() {
        val event = OrderPlacedEvt(aggregateId = "order-1")

        rollbackTransaction { TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(event)) } }

        val consumer = ObservingConsumer()
        val report = dispatchingTo("集成测试消费方", consumer).dispatchPending()

        assertEquals(0, report.claimed, "回滚的事务不得留下任何可投递事件（对照 V1 afterCommit 丢发缺陷）")
        assertTrue(consumer.handled.isEmpty())
        assertEquals(0, rowCount("${OutboxTestSchema.OUTBOX_A}"))
    }

    @Test
    fun `租户事件在各自租户上下文投递而平台事件无租户上下文`() {
        val platformEvent = TenantRegisteredEvt(tenantName = "示例学校")
        val eventA = OrderPlacedEvt(aggregateId = "order-A")
        val eventB = OrderPlacedEvt(aggregateId = "order-B")

        inTransaction {
            recorder().record(listOf(platformEvent))
            TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(eventA)) }
            TenantContext.runWith(OutboxTestSchema.TENANT_B) { recorder().record(listOf(eventB)) }
        }

        val consumer = ObservingConsumer()
        // 通道数断言取"本模块的通道 + 同库别人的通道"：提示表是全局的，别人的提示行也会被枚举到
        val foreignLanes = foreignTenantLanes()
        val report = dispatchingTo("集成测试消费方", consumer).dispatchPending()

        val tenantByEvent = consumer.tenantByEvent()
        assertEquals(3, report.sent)
        assertEquals(
            2 + foreignLanes,
            report.tenantLanes,
            "两个租户各一条通道 + 平台通道（同库其他写入者另有 $foreignLanes 条租户通道）",
        )
        assertEquals(null, tenantByEvent[platformEvent.eventId.toString()], "平台事件应在无租户上下文下投递")
        assertEquals(OutboxTestSchema.TENANT_A, tenantByEvent[eventA.eventId.toString()])
        assertEquals(OutboxTestSchema.TENANT_B, tenantByEvent[eventB.eventId.toString()])
        assertEquals(1, modulePlatformConsumedCount(), "平台事件去重记平台表（只数本模块消费方）")
        assertEquals(1, rowCount("${OutboxTestSchema.CONSUMED_A}"))
        assertEquals(1, rowCount("${OutboxTestSchema.CONSUMED_B}"))
    }

    @Test
    fun `同聚合事件按发生顺序到达消费方`() {
        val base = clock.instant()
        val events = (1..3).map { index ->
            OrderPlacedEvt(
                aggregateId = "order-1",
                occurredAt = base.plusSeconds(index.toLong()),
                amount = index.toLong(),
            )
        }
        val amountByEvent = events.associate { it.eventId.toString() to it.amount }

        inTransaction { TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(events) } }

        val consumer = ObservingConsumer()
        val dispatcher = dispatchingTo("集成测试消费方", consumer)
        // 保序投递下"同一聚合每轮只推进一条"，需要几轮取决于事件条数：不写死轮次，
        // 投到无事可做并在上限内断言收敛（写死 3 轮会因任一轮少捞到一条而随机报红）
        dispatchUntilSettled(dispatcher)

        assertEquals(
            listOf(1L, 2L, 3L),
            consumer.handled.map { amountByEvent.getValue(it) },
            "下游必须按事件发生顺序看到同一聚合的事实",
        )
        assertEquals(0, rowCount("${OutboxTestSchema.OUTBOX_A}", "status <> 'SENT'"))
    }
}
