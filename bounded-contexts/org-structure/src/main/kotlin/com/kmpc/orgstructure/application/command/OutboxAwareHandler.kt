package com.kmpc.orgstructure.application.command

import com.kmpc.platform.domain.BaseAggregateRoot
import com.kmpc.platform.outbox.OutboxRecorder

/**
 * 命令处理器的共同基座：把"聚合方法 → 同事务写发件箱"这条路径收敛到一处。
 *
 * AD-3 的核心是"领域事件与聚合状态**同事务**落库"。把这句话落到代码上就是：
 * 应用层读出 `pendingEvents`，在**同一个事务**里交给 [OutboxRecorder]。
 * 每个处理器各写一遍这段逻辑，迟早有人在某个分支里忘了 `record`（表现是
 * "状态改了但下游永远收不到事件"，且测试很难发现）——因此做成唯一入口。
 *
 * 事务边界由 `@Transactional` 注解在具体处理器方法上声明：Kotlin 类与方法默认 final，
 * Spring 用 CGLIB 代理**类**仍可拦截（方法本身是 public 且非 final 即可，
 * 这里所有处理器都是 `open class` + `open fun`）。这与 `platform-outbox` 里
 * `SpringTransactionBoundary` 手动开事务的做法一致，只是入口不同——
 * 处理器是入站边界（一次命令一个事务），而投递器需要"每步各成小事务"。
 */
abstract class OutboxAwareHandler(
    protected val outbox: OutboxRecorder,
) {

    /**
     * 把聚合在本次方法调用中记录的事件写进发件箱（同事务）。
     *
     * 入参类型是 [BaseAggregateRoot] 而不是 `AggregateRoot` 接口：事件队列与
     * `pullPendingEvents()` 的**所有权**在基类上（接口只承诺只读的 `pendingEvents`），
     * 这正是"只有聚合自己能产生事件、只有应用服务能取走事件"的边界表达。
     *
     * @return 记录的事件数（0 = 本次无实际变化，例如重复撤销同一日的覆盖）
     */
    protected fun record(aggregate: BaseAggregateRoot): Int {
        val events = aggregate.pullPendingEvents()
        if (events.isEmpty()) return 0
        outbox.record(events)
        return events.size
    }
}
