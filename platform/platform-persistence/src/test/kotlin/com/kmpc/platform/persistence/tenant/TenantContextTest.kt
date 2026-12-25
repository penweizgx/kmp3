package com.kmpc.platform.persistence.tenant

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TenantContextTest {

    @AfterTest
    fun cleanup() = TenantContext.clear()

    @Test
    fun `缺上下文时 require 抛异常 current 返回 null`() {
        assertNull(TenantContext.current())
        assertFailsWith<TenantContextMissingException> { TenantContext.require() }
    }

    @Test
    fun `set 非正数租户 ID 被拒绝`() {
        // 租户 id 已是 `bigint` 主键：非法值不再是空字符串，而是 0 与负数
        // （占位值会被当成"有上下文"而放行路由，所以必须挡在 set 里）
        assertFailsWith<IllegalArgumentException> { TenantContext.set(0L) }
        assertFailsWith<IllegalArgumentException> { TenantContext.set(-1L) }
    }

    @Test
    fun `runWith 非正数租户 ID 被拒绝，且不会留下上下文`() {
        // runWith 是请求线程真正走的那条路（过滤器把 X-Tenant-Id 喂进来），
        // 只挡 set 是不够的：runWith(0L) 会建立"有上下文"状态，改写器据此生成
        // `t_clazz_0`（不存在则报错，恰好存在则静默串租户）
        assertFailsWith<IllegalArgumentException> { TenantContext.runWith(0L) { } }
        assertFailsWith<IllegalArgumentException> { TenantContext.runWith(-1L) { } }
        assertNull(TenantContext.current(), "被拒绝的 runWith 不得留下租户上下文")
    }

    @Test
    fun `嵌套 runWith 执行后恢复外层上下文`() {
        TenantContext.runWith(101L) {
            assertEquals(101L, TenantContext.current())
            TenantContext.runWith(102L) {
                assertEquals(102L, TenantContext.current())
            }
            assertEquals(101L, TenantContext.current())
        }
        assertNull(TenantContext.current())
    }

    @Test
    fun `runWithoutRouting 抑制路由并恢复上下文与标志`() {
        TenantContext.runWith(101L) {
            assertFalse(TenantContext.isRoutingSuppressed())
            TenantContext.runWithoutRouting {
                assertNull(TenantContext.current())
                assertTrue(TenantContext.isRoutingSuppressed())
            }
            assertEquals(101L, TenantContext.current())
            assertFalse(TenantContext.isRoutingSuppressed())
        }
        assertFalse(TenantContext.isRoutingSuppressed())
    }

    @Test
    fun `runWithoutRouting 内异常也会恢复原状态`() {
        TenantContext.runWith(101L) {
            assertFailsWith<IllegalStateException> {
                TenantContext.runWithoutRouting { throw IllegalStateException("boom") }
            }
            assertEquals(101L, TenantContext.current())
            assertFalse(TenantContext.isRoutingSuppressed())
        }
    }

    @Test
    fun `propagate 携带租户上下文到新线程`() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = TenantContext.runWith(101L) {
                executor.submit(TenantContext.propagate(java.util.concurrent.Callable { TenantContext.current() })).get(5, TimeUnit.SECONDS)
            }
            assertEquals(101L, result)
            assertNull(TenantContext.current())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `propagate 携带无路由模式到新线程`() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val suppressed = TenantContext.runWithoutRouting {
                executor.submit(TenantContext.propagate(java.util.concurrent.Callable { TenantContext.isRoutingSuppressed() }))
                    .get(5, TimeUnit.SECONDS)
            }
            assertTrue(suppressed)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `clear 同时清除租户与抑制标志`() {
        TenantContext.runWithoutRouting {
            TenantContext.clear()
        }
        assertNull(TenantContext.current())
        assertFalse(TenantContext.isRoutingSuppressed())
    }
}
