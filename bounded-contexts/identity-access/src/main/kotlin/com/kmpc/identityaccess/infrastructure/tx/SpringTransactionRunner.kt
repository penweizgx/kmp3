package com.kmpc.identityaccess.infrastructure.tx

import com.kmpc.identityaccess.application.port.TransactionRunner
import org.springframework.transaction.support.TransactionTemplate

/**
 * 基于 Spring `TransactionTemplate` 的事务边界实现（值返回版，见 [TransactionRunner]）。
 *
 * 用 `TransactionTemplate` 而不是 `@Transactional` 注解：注解依赖代理，而"哪一段是原子的"
 * 在命令处理器里应当**一眼可见**；Kotlin 方法默认 final 曾被 CGLIB 静默拒绝（见 ADR-0005 的相关记录），
 * 显式边界不受这类规则影响，也能在纯单测里注入一个"直接执行块"的实现。
 *
 * 不支持可空返回值：`TransactionTemplate.execute` 自身用 `null` 表示"未执行"，
 * 若业务返回值也可能是 null，两者无法区分——因此这里把"回调未返回"当成编程错误直接抛。
 */
class SpringTransactionRunner(
    private val transactionTemplate: TransactionTemplate,
) : TransactionRunner {

    override fun <T> inTransaction(block: () -> T): T =
        transactionTemplate.execute { block() }
            ?: error("事务回调未返回结果：TransactionRunner 不支持可空返回值（回调必须返回非 null 结果）")
}
