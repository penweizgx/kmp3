package com.kmpc.platform.outbox

import org.springframework.transaction.support.TransactionTemplate

/**
 * 事务边界端口。
 *
 * 投递器与幂等消费者需要"每次抢占/每次投递/每条去重记录各成一个小事务"，
 * 但不应因此把领域逻辑绑死在 Spring 事务管理器上。把边界抽象成端口后，
 * 单测可注入直接执行块的实现，集成测试注入 [SpringTransactionBoundary]。
 */
interface TransactionBoundary {

    /** 在一个事务内执行 [block]；块内抛出异常则回滚。 */
    fun inTransaction(block: () -> Unit)
}

/**
 * 基于 Spring [TransactionTemplate] 的事务边界实现。
 *
 * 刻意不使用 `@Transactional` 注解：注解依赖 Spring 代理，而 Kotlin 类与方法默认 final
 * （CGLIB 无法代理 final 成员，见 `WithoutTenantRoutingAspectTest` 的同类约束）。
 * 显式事务边界既避开该坑，也让"哪几步各成事务"在代码里一目了然。
 */
class SpringTransactionBoundary(
    private val transactionTemplate: TransactionTemplate,
) : TransactionBoundary {

    override fun inTransaction(block: () -> Unit) {
        transactionTemplate.executeWithoutResult { block() }
    }
}
