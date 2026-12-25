package com.kmpc.platform.outbox.codec

import com.kmpc.platform.domain.DomainEvent
import com.kmpc.platform.outbox.EncodedOutboxEvent
import com.kmpc.platform.outbox.EventTypeRegistry
import com.kmpc.platform.outbox.OutboxEventCodec
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import kotlin.reflect.KClass

/**
 * 基于 Jackson 3（Boot 4 默认）的事件负载编解码实现。
 *
 * 用**显式类型注册**而不是"按类名反射实例化"：事件类型名是落库格式的一部分，
 * 一旦写入就不能随类名/包名重构漂移；注册制把"哪些事件可以进 Outbox、其类型名是什么"
 * 固化成启动期即可审计的清单，未注册的事件在写侧就失败（不允许产生读不出来的历史数据）。
 *
 * 每个限界上下文通过实现 `OutboxEventTypeRegistrar` 注册自己的事件类型。
 */
class JacksonOutboxEventCodec(
    private val mapper: ObjectMapper = defaultMapper(),
    private val registry: EventTypeRegistry = EventTypeRegistry(),
) : OutboxEventCodec {

    /** 注册事件类型；返回自身便于链式声明多个事件。 */
    fun <T : DomainEvent> register(eventType: String, eventClass: KClass<T>): JacksonOutboxEventCodec {
        registry.register(eventType, eventClass) { payload -> mapper.readValue(payload, eventClass.java) }
        return this
    }

    override fun encode(event: DomainEvent): EncodedOutboxEvent {
        val eventType = registry.typeNameOf(event::class)
        return EncodedOutboxEvent(eventType = eventType, payload = mapper.writeValueAsString(event))
    }

    override fun decode(eventType: String, payload: String): DomainEvent =
        registry.decode(eventType, payload)

    /** 已注册类型名快照，供启动日志/健康检查审计。 */
    fun registeredTypeNames(): Set<String> = registry.registeredTypeNames()

    companion object {
        /**
         * 默认 ObjectMapper：注册 Kotlin 模块以支持 Kotlin data class 事件
         * （无默认构造、val 属性、非空字段判定的处理都依赖该模块）。
         *
         * Jackson 3 的 databind 已内置 Java 时间类型支持，`Instant` 直接序列化为 ISO-8601，
         * 无需额外注册 `JavaTimeModule`（已用 JDK 21 + Jackson 3.1.5 实测往返一致）。
         */
        fun defaultMapper(): ObjectMapper {
            val builder = JsonMapper.builder()
            builder.addModule(KotlinModule.Builder().build())
            return builder.build()
        }
    }
}
