package com.kmpc.platform.outbox

import com.kmpc.platform.outbox.jpa.DefaultOutboxDispatcher
import com.kmpc.platform.outbox.jpa.JpaOutboxRecorder
import com.kmpc.platform.persistence.tenant.TenantContext
import org.junit.jupiter.api.Test
import java.time.Duration
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 投递器行为测试：投递必达（PENDING → SENT）、失败退避、死信、僵尸抢占回收、同聚合保序。
 *
 * 时间语义全部用 [MutableClock] 驱动，不依赖真实等待。
 */
class OutboxDispatcherTest : OutboxTestBase() {

    @Test
    fun `注册表轮询跨页且一个租户故障后仍可投递其他租户`() {
        val tenantA = OutboxTestSchema.TENANT_A
        val tenantB = OutboxTestSchema.TENANT_B
        val event = OrderPlacedEvt(aggregateId = "order-b")
        val writer = JpaOutboxRecorder(tenantStore, platformStore, null, codec, clock)
        inTransaction { TenantContext.runWith(tenantB) { writer.record(listOf(event)) } }
        assertEquals(0, moduleHintCount())
        val publisher = RecordingEventPublisher()
        val tenantBoundary = object : TransactionBoundary {
            override fun inTransaction(block: () -> Unit) {
                check(TenantContext.current() != tenantA) { "A 库不可用" }
                transactions.inTransaction(block)
            }
        }
        val dispatcher = DefaultOutboxDispatcher(
            platformStore = platformStore,
            tenantStore = tenantStore,
            hints = null,
            codec = codec,
            publisher = publisher,
            transactions = transactions,
            properties = dispatchProperties().apply { maxTenantsPerRound = 1 },
            clock = clock,
            tenantTransactions = tenantBoundary,
            tenantRegistry = OutboxTenantRegistry { after, limit ->
                listOf(tenantA, tenantB).filter { it > after }.take(limit)
            },
        )

        assertEquals(0, dispatcher.dispatchPending().sent)
        assertEquals(1, dispatcher.dispatchPending().sent)
        assertEquals(0, dispatcher.dispatchPending().sent)
        assertEquals(listOf(event.eventId.toString()), publisher.attempts)
    }

    @Test
    fun `投递成功后置为 SENT 并清理租户提示行`() {
        val event = OrderPlacedEvt(aggregateId = "order-1")
        inTransaction { TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(event)) } }
        val publisher = RecordingEventPublisher()

        val report = dispatcher(publisher).dispatchPending()

        assertEquals(1, report.claimed)
        assertEquals(1, report.sent)
        assertEquals(listOf(event.eventId.toString()), publisher.attempts)
        assertEquals(listOf("SENT"), OutboxTestSchema.queryStrings(dataSource, "SELECT status FROM ${OutboxTestSchema.OUTBOX_A}"))
        assertEquals(1, rowCount("${OutboxTestSchema.OUTBOX_A}", "sent_at IS NOT NULL"), "投递成功必须记录 sent_at")
        assertEquals(0, moduleHintCount(), "投递成功后提示行应删除，避免租户枚举无限增长")
    }

    @Test
    fun `投递失败按退避重试且未到期不再捞取`() {
        val event = OrderPlacedEvt(aggregateId = "order-1")
        inTransaction { TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(event)) } }
        val publisher = RecordingEventPublisher().apply { failWith = RuntimeException("下游暂时不可用") }

        val firstRound = dispatcher(publisher).dispatchPending()

        assertEquals(1, firstRound.retried)
        assertEquals(0, firstRound.failed)
        assertEquals(listOf("PENDING"), OutboxTestSchema.queryStrings(dataSource, "SELECT status FROM ${OutboxTestSchema.OUTBOX_A}"))
        assertEquals(listOf("1"), OutboxTestSchema.queryStrings(dataSource, "SELECT retry_count FROM ${OutboxTestSchema.OUTBOX_A}"))
        val lastError = OutboxTestSchema.queryStrings(dataSource, "SELECT last_error FROM ${OutboxTestSchema.OUTBOX_A}").single()
        assertContains(lastError, "下游暂时不可用")

        // 退避未到期：同一次投递不得再次抢占
        val immediateRetry = dispatcher(publisher).dispatchPending()
        assertEquals(0, immediateRetry.claimed, "退避期内不得重复投递")
        assertEquals(1, publisher.attempts.size)

        // 退避到期后重投成功
        clock.advance(Duration.ofSeconds(10))
        publisher.failWith = null
        val secondRound = dispatcher(publisher).dispatchPending()

        assertEquals(1, secondRound.sent)
        assertEquals(listOf("SENT"), OutboxTestSchema.queryStrings(dataSource, "SELECT status FROM ${OutboxTestSchema.OUTBOX_A}"))
        assertEquals(2, publisher.attempts.size)
    }

    @Test
    fun `连续失败达到上限进入死信并停止投递`() {
        val event = OrderPlacedEvt(aggregateId = "order-1")
        inTransaction { TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(event)) } }
        val publisher = RecordingEventPublisher().apply { failWith = RuntimeException("下游持续失败") }
        val properties = dispatchProperties().apply { maxRetries = 2 }

        val roundOne = dispatcher(publisher, properties).dispatchPending()
        clock.advance(Duration.ofSeconds(10))
        val roundTwo = dispatcher(publisher, properties).dispatchPending()

        assertEquals(1, roundOne.retried)
        assertEquals(1, roundTwo.failed, "达到重试上限应进入死信")
        assertEquals(listOf("FAILED"), OutboxTestSchema.queryStrings(dataSource, "SELECT status FROM ${OutboxTestSchema.OUTBOX_A}"))
        assertEquals(listOf("2"), OutboxTestSchema.queryStrings(dataSource, "SELECT retry_count FROM ${OutboxTestSchema.OUTBOX_A}"))

        clock.advance(Duration.ofHours(1))
        val afterDeadLetter = dispatcher(publisher, properties).dispatchPending()

        assertEquals(0, afterDeadLetter.claimed, "死信不得被自动重投")
        assertEquals(2, publisher.attempts.size)
    }

    @Test
    fun `死信重放后可以再次投递成功`() {
        val event = OrderPlacedEvt(aggregateId = "order-1")
        inTransaction { TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(event)) } }
        OutboxTestSchema.updateTable(dataSource, "UPDATE ${OutboxTestSchema.OUTBOX_A} SET status = 'FAILED', retry_count = 3")

        val requeued = inTransaction {
            TenantContext.runWith(OutboxTestSchema.TENANT_A) { tenantStore.requeue(event.eventId.toString(), clock.instant()) }
        }
        assertTrue(requeued, "FAILED 记录应被重新入队")

        val publisher = RecordingEventPublisher()
        val report = dispatcher(publisher).dispatchPending()

        assertEquals(1, report.sent)
        assertEquals(listOf("SENT"), OutboxTestSchema.queryStrings(dataSource, "SELECT status FROM ${OutboxTestSchema.OUTBOX_A}"))
        assertEquals(listOf("0"), OutboxTestSchema.queryStrings(dataSource, "SELECT retry_count FROM ${OutboxTestSchema.OUTBOX_A}"))
    }

    @Test
    fun `僵尸抢占记录被下一轮回收并投递`() {
        val event = OrderPlacedEvt(aggregateId = "order-1")
        inTransaction { TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(event)) } }
        // 模拟"抢占者崩溃"：记录停在 SENDING，locked_at 停留在很久以前
        jpqlUpdate(
            OutboxTestSchema.TENANT_A,
            "update TenantOutboxEventEntity e " +
                "set e.status = :sending, e.lockedBy = :token, e.lockedAt = :lockedAt " +
                "where e.eventId = :eventId",
        ) { query ->
            query.setParameter("sending", OutboxEventStatus.SENDING)
            query.setParameter("token", "dead-instance")
            query.setParameter("lockedAt", clock.instant().minusSeconds(300))
            query.setParameter("eventId", event.eventId.toString())
        }

        val publisher = RecordingEventPublisher()
        val report = dispatcher(publisher).dispatchPending()

        assertEquals(1, report.claimed, "超过僵尸阈值的抢占必须被回收")
        assertEquals(1, report.sent)
        assertEquals(listOf("SENT"), OutboxTestSchema.queryStrings(dataSource, "SELECT status FROM ${OutboxTestSchema.OUTBOX_A}"))
    }

    @Test
    fun `未超时的抢占不会被其他实例回收`() {
        val event = OrderPlacedEvt(aggregateId = "order-1")
        inTransaction { TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(event)) } }
        jpqlUpdate(
            OutboxTestSchema.TENANT_A,
            "update TenantOutboxEventEntity e " +
                "set e.status = :sending, e.lockedBy = :token, e.lockedAt = :lockedAt " +
                "where e.eventId = :eventId",
        ) { query ->
            query.setParameter("sending", OutboxEventStatus.SENDING)
            query.setParameter("token", "live-instance")
            query.setParameter("lockedAt", clock.instant().minusSeconds(5))
            query.setParameter("eventId", event.eventId.toString())
        }

        val report = dispatcher(RecordingEventPublisher()).dispatchPending()

        assertEquals(0, report.claimed, "抢占仍在有效期内，不得被抢走（否则下游收到重复投递）")
    }

    @Test
    fun `同聚合事件每轮只投递最早一条并保持发生顺序`() {
        val base = clock.instant()
        val events = listOf(
            OrderPlacedEvt(aggregateId = "order-1", occurredAt = base, amount = 1),
            OrderPlacedEvt(aggregateId = "order-1", occurredAt = base.plusSeconds(1), amount = 2),
            OrderPlacedEvt(aggregateId = "order-1", occurredAt = base.plusSeconds(2), amount = 3),
        )
        inTransaction { TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(events) } }

        val publisher = RecordingEventPublisher()
        val dispatcher = dispatcher(publisher)

        val firstRound = dispatcher.dispatchPending()
        assertEquals(1, firstRound.claimed, "同聚合每轮只推进一条，避免下游看到乱序事实")
        assertEquals(2, firstRound.skippedForOrdering)

        // 余下的推进不写死轮次：投到无事可做并在上限内断言收敛
        dispatchUntilSettled(dispatcher)

        assertEquals(
            listOf(1L, 2L, 3L),
            publisher.published.map { (it as OrderPlacedEvt).amount },
            "投递顺序必须与事件发生顺序一致",
        )
        assertEquals(0, rowCount("${OutboxTestSchema.OUTBOX_A}", "status <> 'SENT'"))
        assertEquals(0, moduleHintCount())
    }

    @Test
    fun `平台通道与租户通道在同一轮内各自投递`() {
        val platformEvent = TenantRegisteredEvt()
        val tenantEvent = OrderPlacedEvt(aggregateId = "order-1")
        inTransaction {
            recorder().record(listOf(platformEvent))
            TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(tenantEvent)) }
        }

        val publisher = RecordingEventPublisher()
        // 通道数断言取"本模块的通道 + 同库别人的通道"：提示表是全局的，别人的提示行也会被枚举到
        val foreignLanes = foreignTenantLanes()
        val report = dispatcher(publisher).dispatchPending()

        assertEquals(2, report.sent)
        assertEquals(1 + foreignLanes, report.tenantLanes, "本模块只有租户 A 一条租户通道（同库其他写入者另有 $foreignLanes 条）")
        assertEquals(
            listOf("SENT"),
            OutboxTestSchema.queryStrings(
                dataSource,
                "SELECT status FROM p_outbox_event WHERE ${OutboxTestSchema.EVENT_TYPE_PREDICATE}",
            ),
        )
        assertEquals(
            listOf("SENT"),
            OutboxTestSchema.queryStrings(dataSource, "SELECT status FROM ${OutboxTestSchema.OUTBOX_A}"),
        )
        assertTrue(
            publisher.publishedTypes().containsAll(listOf("TenantRegisteredEvt", "OrderPlacedEvt")),
            "两条通道的事件都应投递：${publisher.publishedTypes()}",
        )
    }

    @Test
    fun `无待投递事件时投递是空操作`() {
        val foreignLanes = foreignTenantLanes()
        val report = dispatcher(RecordingEventPublisher()).dispatchPending()

        // 本模块无待投递事件：除了"别人的租户通道被扫到"之外，报告必须什么都不做
        assertEquals(DispatchReport.EMPTY.copy(tenantLanes = foreignLanes), report)
        assertEquals(0, report.claimed + report.sent + report.retried + report.failed, "空操作不得动任何记录")
    }
}
