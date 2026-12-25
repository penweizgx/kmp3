package com.kmpc.staffing.application.command

import com.kmpc.platform.domain.BaseAggregateRoot
import com.kmpc.platform.outbox.OutboxRecorder

/**
 * 命令处理器的共同基座：把"聚合方法 → 同事务写发件箱"这条路径收敛到一处。
 *
 * AD-3 的核心是"领域事件与聚合状态**同事务**落库"。落到代码上就是：应用层读出
 * `pendingEvents`，在**同一个事务**里交给 [OutboxRecorder]。每个处理器各写一遍这段逻辑，
 * 迟早有人在某个分支里忘了 `record`（表现是"状态改了但下游永远收不到事件"，测试很难发现）——
 * 因此做成唯一入口（与 org-structure 的同名基座同一理由；两个上下文各自持有一份是刻意的：
 * 共享它会引入一个跨上下文的"应用层基座"模块，而 ADR-0006 的立场是上下文之间只共享**契约**）。
 */
abstract class OutboxAwareHandler(
    protected val outbox: OutboxRecorder,
) {

    /**
     * 把聚合在本次方法调用中记录的事件写进发件箱（同事务）。
     *
     * @return 记录的事件数（0 = 本次无实际变化，例如重复授予已持有的角色）
     */
    protected fun record(aggregate: BaseAggregateRoot, platform: Boolean = false): Int {
        val events = aggregate.pullPendingEvents()
        if (events.isEmpty()) return 0
        if (platform) outbox.recordPlatform(events) else outbox.record(events)
        return events.size
    }
}
