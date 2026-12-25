package com.kmpc.platform.outbox

import com.kmpc.platform.domain.DomainEvent
import kotlin.reflect.KClass

/**
 * 编码后的事件负载。
 *
 * @param eventType 事件类型名，作为反序列化定位键随记录一起落库
 * @param payload 事件负载 JSON（按平台事件契约冻结，禁止携带框架类型）
 */
data class EncodedOutboxEvent(
    val eventType: String,
    val payload: String,
)

/**
 * 事件负载编解码端口。
 *
 * 发件箱是**跨版本可读的持久化格式**：事件一旦落库，字段语义即冻结。
 * 编解码必须成对参与类型注册（[EventTypeRegistry]），未注册的事件类型在写入与读取两侧
 * 都快速失败，避免出现"写得进去、读不出来"的历史数据。
 */
interface OutboxEventCodec {

    /** 编码事件；事件类型未注册时抛 [UnregisteredEventTypeException]。 */
    fun encode(event: DomainEvent): EncodedOutboxEvent

    /** 解码事件；类型未知时抛 [UnknownEventTypeException]。 */
    fun decode(eventType: String, payload: String): DomainEvent
}

/**
 * 事件类型注册表：类型名 ↔ 事件类 ↔ 反序列化器。
 *
 * 双重注册（类型名重复、事件类重复）均视为装配错误，立即失败。
 */
class EventTypeRegistry {

    private data class Entry(
        val eventClass: KClass<out DomainEvent>,
        val decoder: (String) -> DomainEvent,
    )

    private val byTypeName = java.util.concurrent.ConcurrentHashMap<String, Entry>()
    private val typeNameByClass = java.util.concurrent.ConcurrentHashMap<KClass<out DomainEvent>, String>()

    /** 注册一个事件类型的反序列化器。 */
    fun register(
        eventType: String,
        eventClass: KClass<out DomainEvent>,
        decoder: (String) -> DomainEvent,
    ) {
        require(eventType.isNotBlank()) { "事件类型名不能为空" }
        val previous = byTypeName.putIfAbsent(eventType, Entry(eventClass, decoder))
        require(previous == null) {
            "事件类型重复注册: $eventType（已注册 ${previous?.eventClass?.qualifiedName}）"
        }
        typeNameByClass[eventClass] = eventType
    }

    /** 查询事件类对应的类型名；未注册时抛 [UnregisteredEventTypeException]。 */
    fun typeNameOf(eventClass: KClass<out DomainEvent>): String =
        typeNameByClass[eventClass]
            ?: throw UnregisteredEventTypeException(
                "事件类未注册到 Outbox 类型注册表: ${eventClass.qualifiedName}；" +
                    "未注册的事件无法保证落库后可反序列化，禁止写入"
            )

    /** 按类型名解码；类型未知时抛 [UnknownEventTypeException]。 */
    fun decode(eventType: String, payload: String): DomainEvent =
        (byTypeName[eventType] ?: throw UnknownEventTypeException("未知事件类型: $eventType")).decoder(payload)

    /** 已注册的类型名快照（诊断用）。 */
    fun registeredTypeNames(): Set<String> = byTypeName.keys.toSet()
}

/** 写入时事件类未注册。 */
class UnregisteredEventTypeException(message: String) : IllegalStateException(message)

/** 读取时事件类型未知（通常为降级版本或手工写入的历史数据）。 */
class UnknownEventTypeException(message: String) : IllegalStateException(message)
