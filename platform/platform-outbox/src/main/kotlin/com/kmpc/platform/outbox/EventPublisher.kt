package com.kmpc.platform.outbox

import com.kmpc.platform.domain.DomainEvent

/**
 * 进程内事件发布端口。
 *
 * 投递器只依赖本端口，不直接依赖 Spring：单体部署下由 Spring `ApplicationEventPublisher` 适配实现，
 * 未来切换跨进程投递（预留 Kafka）时替换适配器即可，投递器逻辑不变。
 */
fun interface EventPublisher {

    /** 发布一个已解码的领域事件（同步语义：返回即代表下游已处理）。 */
    fun publish(event: DomainEvent)
}
