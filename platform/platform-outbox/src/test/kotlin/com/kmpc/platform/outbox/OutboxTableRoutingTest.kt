package com.kmpc.platform.outbox

import com.kmpc.platform.persistence.tenant.TenantContext
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 发件箱双通道的租户路由测试。
 *
 * 表结构模型（ADR-0004）：模版表 `t_outbox_event` / `t_consumed_event` 由 `outbox-schema.sql` 创建
 * （供 `ddl-auto=validate` 校验），测试租户分表 `t_outbox_event_9000101` 等由模版 `LIKE` 克隆。
 * 模版表在测试中只读，`OutboxTestBase` 在用例结束断言其为空——漏改写的写入会落进模版表并被抓住。
 */
class OutboxTableRoutingTest : OutboxTestBase() {

    @Test
    fun `租户事件按租户落到各自物理分表`() {
        val eventA = OrderPlacedEvt(aggregateId = "order-A", amount = 111)
        val eventB = OrderPlacedEvt(aggregateId = "order-B", amount = 222)

        inTransaction {
            TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(eventA)) }
            TenantContext.runWith(OutboxTestSchema.TENANT_B) { recorder().record(listOf(eventB)) }
        }

        assertEquals(1, rowCount("${OutboxTestSchema.OUTBOX_A}"))
        assertEquals(1, rowCount("${OutboxTestSchema.OUTBOX_B}"))
        assertEquals(
            listOf("order-A"),
            OutboxTestSchema.queryStrings(dataSource, "SELECT aggregate_id FROM ${OutboxTestSchema.OUTBOX_A}"),
        )
        assertEquals(
            listOf("order-B"),
            OutboxTestSchema.queryStrings(dataSource, "SELECT aggregate_id FROM ${OutboxTestSchema.OUTBOX_B}"),
        )
        assertEquals(
            // 提示行的 tenant_id 是 bigint，读回来的是它的十进制文本
            listOf(OutboxTestSchema.TENANT_A.toString(), OutboxTestSchema.TENANT_B.toString()),
            OutboxTestSchema.queryStrings(
                dataSource,
                "SELECT tenant_id FROM p_outbox_tenant_hint WHERE ${OutboxTestSchema.TENANT_PREDICATE} ORDER BY tenant_id",
            ),
            // 只数本模块租户：提示表是全局表，同库其他写入者的提示行不算进来
        )
    }

    @Test
    fun `查询同样按租户上下文命中各自分表`() {
        val eventA = OrderPlacedEvt(aggregateId = "order-A")

        inTransaction { TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(eventA)) } }

        val claimedByTenantA = TenantContext.runWith(OutboxTestSchema.TENANT_A) {
            tenantStore.findClaimable(clock.instant(), clock.instant(), 100)
        }
        val claimedByTenantB = TenantContext.runWith(OutboxTestSchema.TENANT_B) {
            tenantStore.findClaimable(clock.instant(), clock.instant(), 100)
        }

        assertEquals(listOf<String?>("order-A"), claimedByTenantA.map { it.aggregateId })
        assertTrue(claimedByTenantB.isEmpty(), "租户 B 不应看到租户 A 的待投递事件")
    }

    @Test
    fun `平台事件跨租户可见且不加租户后缀`() {
        val platformEvent = TenantRegisteredEvt(tenantName = "示例学校")

        inTransaction { recorder().record(listOf(platformEvent)) }

        assertEquals(1, modulePlatformOutboxCount())
        // 在任意租户上下文下都能看到平台发件箱（平台表不参与路由）
        val visibleFromTenantB = TenantContext.runWith(OutboxTestSchema.TENANT_B) {
            platformStore.findClaimable(clock.instant(), clock.instant(), 100)
        }
        assertEquals(listOf<String?>("tenant-101"), visibleFromTenantB.map { it.aggregateId })
    }

    @Test
    fun `平台事件与租户事件互不混表`() {
        val platformEvent = TenantRegisteredEvt()
        val tenantEvent = OrderPlacedEvt(aggregateId = "order-1")

        inTransaction {
            recorder().record(listOf(platformEvent))
            TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(tenantEvent)) }
        }

        assertEquals(
            listOf(TENANT_REGISTERED_TYPE),
            OutboxTestSchema.queryStrings(
                dataSource,
                "SELECT event_type FROM p_outbox_event WHERE ${OutboxTestSchema.EVENT_TYPE_PREDICATE}",
            ),
            "平台表里只应出现平台事件类型（租户事件类型若混进来会多出一行）",
        )
        assertEquals(
            listOf(ORDER_PLACED_TYPE),
            OutboxTestSchema.queryStrings(dataSource, "SELECT event_type FROM ${OutboxTestSchema.OUTBOX_A}"),
        )
    }

    @Test
    fun `事件负载以 JSON 落库并携带冻结的类型名`() {
        val event = OrderPlacedEvt(aggregateId = "order-9", amount = 888)

        inTransaction { TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(event)) } }

        val payload = OutboxTestSchema.queryStrings(dataSource, "SELECT payload FROM ${OutboxTestSchema.OUTBOX_A}").single()
        assertTrue(payload.contains("\"amount\":888"), "负载应包含业务字段：$payload")
        assertTrue(payload.contains("\"aggregateId\":\"order-9\""), "负载应包含聚合标识：$payload")
        assertEquals(
            listOf(ORDER_PLACED_TYPE),
            OutboxTestSchema.queryStrings(dataSource, "SELECT event_type FROM ${OutboxTestSchema.OUTBOX_A}"),
        )
    }
}
