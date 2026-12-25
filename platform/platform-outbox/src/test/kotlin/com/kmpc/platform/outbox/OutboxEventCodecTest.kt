package com.kmpc.platform.outbox

import com.kmpc.platform.domain.DomainEvent
import com.kmpc.platform.outbox.codec.JacksonOutboxEventCodec
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 事件负载编解码测试（纯单元测试，不启动 Spring）。
 *
 * 落库格式是长期契约：类型名必须显式注册且稳定，未注册的事件在**写侧**就失败，
 * 避免产生"写得进去、以后读不出来"的历史数据。
 */
class OutboxEventCodecTest {

    /** 未注册到类型表的事件，用于验证写侧快速失败。 */
    private data class UnregisteredEvt(
        override val eventId: java.util.UUID = java.util.UUID.randomUUID(),
        override val aggregateId: String? = "unknown",
        override val occurredAt: Instant = Instant.parse("2026-09-16T08:00:00Z"),
    ) : DomainEvent

    private fun codec(): JacksonOutboxEventCodec = registerTestEventTypes(JacksonOutboxEventCodec())

    @Test
    fun `租户事件编解码往返保持语义`() {
        val event = OrderPlacedEvt(
            aggregateId = "order-7",
            occurredAt = Instant.parse("2026-09-16T08:30:00Z"),
            amount = 1234,
        )
        val codec = codec()

        val encoded = codec.encode(event)
        val decoded = codec.decode(encoded.eventType, encoded.payload)

        assertEquals(ORDER_PLACED_TYPE, encoded.eventType)
        assertEquals(event, decoded)
    }

    @Test
    fun `平台事件编解码往返保持语义`() {
        val event = TenantRegisteredEvt(tenantName = "示例学校", occurredAt = Instant.parse("2026-09-16T09:00:00Z"))
        val codec = codec()

        val encoded = codec.encode(event)

        assertEquals(TENANT_REGISTERED_TYPE, encoded.eventType)
        assertEquals(event, codec.decode(encoded.eventType, encoded.payload))
    }

    @Test
    fun `未注册的事件类在写入时快速失败`() {
        val codec = codec()

        val exception = assertFailsWith<UnregisteredEventTypeException> { codec.encode(UnregisteredEvt()) }

        assertTrue(exception.message!!.contains("未注册"), "实际消息: ${exception.message}")
    }

    @Test
    fun `未知事件类型在读取时快速失败`() {
        val codec = codec()

        assertFailsWith<UnknownEventTypeException> {
            codec.decode("test.unknown.event", "{}")
        }
    }

    @Test
    fun `重复注册同一类型名快速失败`() {
        val codec = codec()

        assertFailsWith<IllegalArgumentException> {
            codec.register(ORDER_PLACED_TYPE, OrderPlacedEvt::class)
        }
    }

    @Test
    fun `已注册类型清单可用于启动期审计`() {
        assertEquals(setOf(ORDER_PLACED_TYPE, TENANT_REGISTERED_TYPE), codec().registeredTypeNames())
    }
}
