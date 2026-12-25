package com.kmpc.platform.outbox

import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.persistence.tenant.TenantContextMissingException
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * 写入端事务语义测试：AD-3「事件与状态变更同事务落库」的直接验收。
 *
 * 这些用例对应 V1 的结构性缺陷 D3（`afterCommit` 发布、无事务即丢发）：
 * 提交才可见、回滚不可见、无事务调用直接失败。
 */
class OutboxRecorderTransactionTest : OutboxTestBase() {

    @Test
    fun `业务事务提交后事件与租户提示一并可见`() {
        val event = OrderPlacedEvt(aggregateId = "order-1")

        inTransaction {
            TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(event)) }
        }

        assertEquals(1, rowCount("${OutboxTestSchema.OUTBOX_A}"))
        assertEquals(0, rowCount("${OutboxTestSchema.OUTBOX_B}"), "不得写入其他租户的分表")
        assertEquals(0, modulePlatformOutboxCount(), "租户事件不得落到平台表（只数本模块的事件类型：平台表里可能有别人的行）")
        assertEquals(
            // 提示行的 tenant_id 是 bigint，这里读的是它的十进制文本
            listOf(OutboxTestSchema.TENANT_A.toString()),
            OutboxTestSchema.queryStrings(
                dataSource,
                "SELECT tenant_id FROM p_outbox_tenant_hint WHERE ${OutboxTestSchema.TENANT_PREDICATE}",
            ),
            "提示行必须与事件同事务写入，否则投递器枚举不到该租户",
        )
    }

    @Test
    fun `业务事务回滚后事件与提示都不落库`() {
        val event = OrderPlacedEvt(aggregateId = "order-1")

        rollbackTransaction {
            TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(event)) }
        }

        assertEquals(0, rowCount("${OutboxTestSchema.OUTBOX_A}"), "事务回滚后事件必须一并消失")
        assertEquals(0, moduleHintCount(), "提示行也必须回滚，避免扫描幽灵租户")
    }

    @Test
    fun `无活动事务时写入快速失败`() {
        val event = OrderPlacedEvt()

        val exception = assertFailsWith<IllegalStateException> {
            TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(listOf(event)) }
        }

        assertContains(exception.message!!, "业务事务")
        assertEquals(0, rowCount("${OutboxTestSchema.OUTBOX_A}"))
    }

    @Test
    fun `租户事件缺少租户上下文时快速失败且不混入平台表`() {
        val event = OrderPlacedEvt()

        assertFailsWith<TenantContextMissingException> {
            inTransaction { recorder().record(listOf(event)) }
        }

        assertEquals(0, rowCount("${OutboxTestSchema.OUTBOX_A}"))
        assertEquals(0, modulePlatformOutboxCount(), "缺少租户上下文的事件绝不能降级写入平台表")
    }

    @Test
    fun `平台事件无需租户上下文即可写入平台发件箱`() {
        val event = TenantRegisteredEvt()

        inTransaction { recorder().record(listOf(event)) }

        assertEquals(1, modulePlatformOutboxCount())
        assertEquals(0, rowCount("${OutboxTestSchema.OUTBOX_A}"))
        assertEquals(0, moduleHintCount(), "平台事件不属于任何租户，不登记租户提示")
    }

    @Test
    fun `空事件列表不产生任何写入`() {
        inTransaction { TenantContext.runWith(OutboxTestSchema.TENANT_A) { recorder().record(emptyList()) } }

        assertEquals(0, rowCount("${OutboxTestSchema.OUTBOX_A}"))
        assertEquals(0, moduleHintCount())
    }
}
