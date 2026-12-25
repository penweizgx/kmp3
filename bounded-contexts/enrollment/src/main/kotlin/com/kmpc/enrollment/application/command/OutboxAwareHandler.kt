package com.kmpc.enrollment.application.command

import com.kmpc.platform.domain.BaseAggregateRoot
import com.kmpc.platform.outbox.OutboxRecorder

/**
 * 命令处理器的发件箱基类（与 org-structure / staffing 的同名类同构）。
 *
 * 纪律：**聚合不直接写库、也不直接发事件**——它只 `register(...)` 自己的领域事件；
 * 处理器落库后调 [record] 把待发事件**在同一事务内**交 [OutboxRecorder]。
 * 事件与业务数据同事务，配合 outbox 的投递重试，"发过事件但没落库"与
 * "落了库但事件丢了"这两种不一致都不存在。
 *
 * [record] 返回事件条数：命令回执里的 `eventTypes`（给客户端与日志看的可观测信息）
 * 由处理器在调用**之前**从 `aggregate.pendingEvents` 取，两者不重复消费。
 */
abstract class OutboxAwareHandler(protected val outbox: OutboxRecorder) {

    /** 把聚合的待发事件登记进发件箱；返回登记条数。 */
    protected fun record(aggregate: BaseAggregateRoot): Int {
        val events = aggregate.pullPendingEvents()
        if (events.isEmpty()) return 0
        outbox.record(events)
        return events.size
    }
}
