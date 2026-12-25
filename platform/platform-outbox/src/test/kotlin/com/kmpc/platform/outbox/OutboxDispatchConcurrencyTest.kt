package com.kmpc.platform.outbox

import com.kmpc.platform.persistence.tenant.TenantContext
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 多实例投递的抢占语义测试。
 *
 * 单体部署也可能出现多实例（滚动发布、双活），因此"同一条记录只被一个实例抢到"
 * 必须由数据库条件更新保证，而不是靠"只有一个调度器"的假设。
 */
class OutboxDispatchConcurrencyTest : OutboxTestBase() {

    @Test
    fun `抢占在投递前已提交且投递期间保持 SENDING`() {
        val event = OrderPlacedEvt(aggregateId = "order-1")
        inTransaction { TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(event)) } }

        val observedStatuses = mutableListOf<String>()
        val publisher = RecordingEventPublisher().apply {
            onPublish = {
                observedStatuses += OutboxTestSchema
                    .queryStrings(dataSource, "SELECT status FROM ${OutboxTestSchema.OUTBOX_A}")
                    .single()
            }
        }

        dispatcher(publisher).dispatchPending()

        assertEquals(
            listOf("SENDING"),
            observedStatuses,
            "投递进行中记录应处于 SENDING：抢占事务必须先提交，否则崩溃后无人知道该事件在途",
        )
    }

    @Test
    fun `投递进行中其他实例无法抢占同一条记录`() {
        val event = OrderPlacedEvt(aggregateId = "order-1")
        inTransaction { TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(event)) } }

        val publisherA = RecordingEventPublisher()
        val publisherB = RecordingEventPublisher()
        val dispatcherA = dispatcher(publisherA, lockToken = "instance-A")
        val dispatcherB = dispatcher(publisherB, lockToken = "instance-B")

        // 在 A 投递该事件的同一时刻，B 发起一轮投递（模拟两个实例交错）
        var reportB: DispatchReport? = null
        publisherA.onPublish = { reportB = dispatcherB.dispatchPending() }

        val reportA = dispatcherA.dispatchPending()

        // 先断言"前提成立"：A 必须在本轮投递出这条记录（否则下面拿到的是 NPE，
        // 而 NPE 完全看不出真正原因——记录被谁改了/为什么捞不到）
        assertEquals(1, reportA.claimed, "A 实例必须先抢到这条记录：$reportA")
        assertEquals(1, reportA.sent, "A 实例必须先投递这条记录：$reportA")
        val observedB = checkNotNull(reportB) {
            "A 投递期间 B 未发起任何一轮投递（A 的报告：$reportA）——" +
                "说明 A 根本没投出去，问题在 A 的抢占阶段而不是 B 的抢占语义"
        }
        assertEquals(0, observedB.claimed, "A 抢占成功期间 B 不得抢到同一条记录")
        assertTrue(publisherB.published.isEmpty(), "同一事件不得被两个实例同时投递")
    }

    @Test
    fun `两个实例顺序执行时事件只投递一次`() {
        val events = listOf(
            OrderPlacedEvt(aggregateId = "order-1"),
            OrderPlacedEvt(aggregateId = "order-2"),
        )
        inTransaction { TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(events) } }

        val publisherA = RecordingEventPublisher()
        val publisherB = RecordingEventPublisher()

        val reportA = dispatcher(publisherA, lockToken = "instance-A").dispatchPending()
        val reportB = dispatcher(publisherB, lockToken = "instance-B").dispatchPending()

        assertEquals(2, reportA.sent)
        assertEquals(0, reportB.claimed)
        assertEquals(0, reportB.sent)
        assertEquals(2, publisherA.published.size)
        assertTrue(publisherB.published.isEmpty())
    }
}
