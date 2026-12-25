package com.kmpc.platform.domain

import java.time.Instant
import java.util.UUID
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private data class TestEvent(
    override val eventId: UUID = UUID.randomUUID(),
    override val aggregateId: String,
    override val occurredAt: Instant = Instant.now(),
) : DomainEvent

/**
 * 测试聚合 id：主键已归一为 `Long`（见 AGENTS.md），而事件信封字段 `aggregateId` 仍是 `String`
 * （`id.toString()`），因此断言里比较的是它的十进制文本。
 */
private const val AGGREGATE_ID = 42L

private class TestAggregate(id: Long) : BaseAggregateRoot(id) {
    fun doBusiness() = register(TestEvent(aggregateId = id.toString()))
}

class BaseAggregateRootTest {

    @Test
    fun `业务方法记录事件后可按序读取`() {
        val aggregate = TestAggregate(AGGREGATE_ID)

        aggregate.doBusiness()
        aggregate.doBusiness()

        val events = aggregate.pendingEvents
        assertEquals(2, events.size)
        assertTrue(events.all { it.aggregateId == AGGREGATE_ID.toString() })
    }

    @Test
    fun `pull 会清空待发布事件`() {
        val aggregate = TestAggregate(AGGREGATE_ID)
        aggregate.doBusiness()

        assertEquals(1, aggregate.pullPendingEvents().size)
        assertEquals(0, aggregate.pullPendingEvents().size)
    }

    @Test
    fun `版本只能单调递增`() {
        val aggregate = TestAggregate(AGGREGATE_ID)

        aggregate.markPersisted(1L)
        aggregate.markPersisted(2L)

        assertEquals(2L, aggregate.version)
        assertFailsWith<IllegalArgumentException> { aggregate.markPersisted(1L) }
    }

    @Test
    fun `领域不变量失败抛出领域异常`() {
        val exception = assertFailsWith<InvariantViolationException> {
            requireInvariant(false, "余额不足")
        }
        assertEquals("余额不足", exception.message)
    }
}

class SynchronousCommandBusTest {

    data class CreateTenant(override val type: String = "CreateTenant") : Command

    @Test
    fun `命令分发给已注册处理器`() {
        val bus = SynchronousCommandBus()
        val command = CreateTenant()
        bus.register(CreateTenant::class) { CommandResult(aggregateId = "tenant-1") }

        val result = bus.dispatch(command)

        assertEquals("tenant-1", result.aggregateId)
    }

    @Test
    fun `重复注册处理器快速失败`() {
        val bus = SynchronousCommandBus()
        bus.register(CreateTenant::class) { CommandResult(null) }

        assertFailsWith<IllegalArgumentException> {
            bus.register(CreateTenant::class) { CommandResult(null) }
        }
    }

    @Test
    fun `未注册处理器快速失败`() {
        val bus = SynchronousCommandBus()

        assertFailsWith<CommandHandlerNotFoundException> {
            bus.dispatch(CreateTenant())
        }
    }
}
