package com.kmpc.identityaccess.application.port

/**
 * 事务边界端口（**值返回版**）。
 *
 * ## 为什么不直接复用 `platform-outbox` 的 `TransactionBoundary`
 *
 * 那个端口是 `fun inTransaction(block: () -> Unit)`——它为"投递器的每个小块各成事务"而设计，
 * 不返回值。命令处理器必须把结果（新账号 id、令牌对）返回给 API 层，套用 Unit 版就只能靠
 * `var result: T? = null` 这种捕获变量的写法，把一个明确的事务边界写成一团可变状态。
 *
 * 端口定义在本上下文而非平台：这是**应用层的事务声明**（"这一步是原子的"），
 * 与 outbox 的投递事务是两件事，将来若要收进平台基座，把它上移即可。
 *
 * 实现见 `infrastructure.tx.SpringTransactionRunner`（`TransactionTemplate`）。
 * 选端口而不是 `@Transactional` 注解的原因有两条：
 * 1. `application` 包按计划 §2.1 不含 Spring 注解，命令处理器因此能在纯单测里跑
 *    （注入 `{ block -> block() }` 即可）；
 * 2. 事务边界在代码里显式可见，不被代理与自调用规则影响（Kotlin 方法 final 的历史坑见 ADR-0005 的相关记录）。
 */
interface TransactionRunner {

    /** 在一个事务内执行并返回结果；块内抛异常则回滚。 */
    fun <T> inTransaction(block: () -> T): T
}
