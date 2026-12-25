package com.kmpc.platform.persistence.tenant

import java.util.concurrent.Callable

/**
 * 当前请求的租户上下文。
 *
 * 使用 ThreadLocal 存储当前租户 ID；Druid SQL 拦截器在改写 `t_` 前缀表时读取此值。
 * 缺少上下文时命中租户表将快速失败（[TenantContextMissingException]），防止跨租户数据泄露。
 *
 * 另有一个同线程的**路由抑制**标志：置位后拦截器完全跳过改写，
 * 用于入驻建表、模板表访问等受控例外场景（见 [WithoutTenantRouting]）。
 */
object TenantContext {

    private val currentTenantId = ThreadLocal<Long>()
    private val routingSuppressed = ThreadLocal<Boolean>()
    private val connectionPin = ThreadLocal<ConnectionPin>()

    private data class ConnectionPin(val tenantId: Long, var count: Int = 1)

    internal fun pinConnection(tenantId: Long) {
        checkPinnedTenant(tenantId)
        val pin = connectionPin.get()
        if (pin == null) connectionPin.set(ConnectionPin(tenantId)) else pin.count++
    }

    internal fun unpinConnection(tenantId: Long) {
        val pin = checkNotNull(connectionPin.get()) { "租户连接必须由借用它的线程归还" }
        check(pin.tenantId == tenantId) { "归还的连接与线程固定租户不同" }
        if (--pin.count == 0) connectionPin.remove()
    }

    private fun checkPinnedTenant(tenantId: Long?) {
        val pinned = connectionPin.get() ?: return
        check(pinned.tenantId == tenantId) { "租户连接归还前禁止切换租户上下文" }
    }

    /** 获取当前租户 ID；未设置时返回 null。 */
    fun current(): Long? = currentTenantId.get()

    /** 获取当前租户 ID；未设置时抛出 [TenantContextMissingException]。 */
    fun require(): Long =
        currentTenantId.get() ?: throw TenantContextMissingException("当前线程缺少租户上下文，无法路由 t_ 前缀表")

    /** 当前线程是否处于无路由模式。 */
    fun isRoutingSuppressed(): Boolean = routingSuppressed.get() == true

    /** 设置当前租户 ID；已设值时抛异常，避免隐式覆盖造成串租户。 */
    fun set(tenantId: Long) {
        // 租户 id 是 `bigint` 主键：0 与负数不是合法租户（占位值会被当成"有上下文"而放行路由）
        require(tenantId > 0) { "租户 ID 必须是正整数，实际为 $tenantId" }
        checkPinnedTenant(tenantId)
        currentTenantId.set(tenantId)
    }

    /** 清除当前租户 ID 与路由抑制标志（请求结束时必须调用）。 */
    fun clear() {
        checkPinnedTenant(null)
        currentTenantId.remove()
        routingSuppressed.remove()
    }

    /**
     * 在指定租户上下文中执行代码块，执行完毕后恢复原上下文。
     *
     * 校验与 [set] 一致：`0`/负数不是合法租户编号，放行会让改写器生成 `t_clazz_0`
     * 这类表名（不存在则报错，恰好存在则**静默串租户**）。[restore] 是例外——
     * 它恢复的是"之前的状态"，可以为 `null`（原本就没有租户上下文）。
     */
    fun <T> runWith(tenantId: Long, block: () -> T): T {
        require(tenantId > 0) { "租户 ID 必须是正整数，实际为 $tenantId" }
        checkPinnedTenant(tenantId)
        val previousTenant = currentTenantId.get()
        val previousSuppressed = routingSuppressed.get()
        currentTenantId.set(tenantId)
        routingSuppressed.remove()
        try {
            return block()
        } finally {
            restore(previousTenant, previousSuppressed)
        }
    }

    /**
     * 在无租户路由的上下文中执行代码块。
     *
     * 用于入驻建表、Flyway 迁移、模板表访问等场景：拦截器跳过改写，
     * SQL 中的 `t_xxx` 按字面表名执行。
     */
    fun <T> runWithoutRouting(block: () -> T): T {
        checkPinnedTenant(null)
        val previousTenant = currentTenantId.get()
        val previousSuppressed = routingSuppressed.get()
        currentTenantId.remove()
        routingSuppressed.set(true)
        try {
            return block()
        } finally {
            restore(previousTenant, previousSuppressed)
        }
    }

    /** 在无租户路由的上下文中执行代码块（Java 友好的 [Callable] 版本）。 */
    fun <T> callWithoutRouting(block: Callable<T>): T =
        runWithoutRouting { block.call() }

    /** 将当前租户上下文传播到另一个线程（用于异步任务）。 */
    fun <T> propagate(block: Callable<T>): Callable<T> {
        val tenantId = currentTenantId.get()
        val suppressed = routingSuppressed.get()
        return Callable {
            when {
                suppressed == true -> runWithoutRouting { block.call() }
                tenantId != null -> runWith(tenantId) { block.call() }
                else -> block.call()
            }
        }
    }

    private fun restore(previousTenant: Long?, previousSuppressed: Boolean?) {
        checkPinnedTenant(previousTenant)
        if (previousTenant != null) currentTenantId.set(previousTenant) else currentTenantId.remove()
        if (previousSuppressed == true) routingSuppressed.set(true) else routingSuppressed.remove()
    }
}

/** 缺少租户上下文时抛出的异常。 */
class TenantContextMissingException(message: String) : RuntimeException(message)

/**
 * 改写器**没能**把某条 DML 里的租户表全部改写时抛出的异常。
 *
 * ## 为什么需要这么一条异常
 *
 * 表级隔离下"漏改写"的后果不是报错，而是**写错了表**：语句原样打在**模版表** `t_clazz` 上
 * （通常是 0 行，因为模版表按约定必须是空的），租户自己的行原封不动。
 * 表现出来是"删了没生效""改了没变化"，甚至"插入撞唯一键"，而日志里一片安静——
 * Phase 0.7.3 用探针实测确认过这条路径真实存在（Hibernate 的别名批量删除
 * `delete a from t_calendar a where ...` 曾被原样返回，见 `DruidTenantSqlRewriter`）。
 *
 * 这类缺陷排查成本极高（现象与原因隔着好几层），因此这里的选择是：
 * **宁可拒绝执行一条我们没读懂形态的 DML，也不要静默地打在模版表上**。
 * 抛异常会立即失败并指明是哪张表、哪条 SQL，据此补改写形态即可。
 */
class TenantRoutingMissedException(message: String) : RuntimeException(message)
