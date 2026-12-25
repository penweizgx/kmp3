package com.kmpc.platform.persistence.tenant

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.stereotype.Service
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 验证 [WithoutTenantRouting] 注解经切面后确实打开无路由模式，并在方法退出后恢复上下文。
 */
@SpringBootTest(classes = [WithoutTenantRoutingAspectTest.TestApplication::class])
class WithoutTenantRoutingAspectTest {

    @SpringBootApplication
    class TestApplication

    @Autowired
    private lateinit var fixture: RoutingFixture

    @Test
    fun `标注方法执行期内抑制路由并恢复原上下文`() {
        TenantContext.clear()
        try {
            TenantContext.runWith(101L) {
                val observed = fixture.withoutRouting()

                assertNull(observed.tenantId, "无路由模式下不应有租户上下文")
                assertTrue(observed.suppressed, "无路由模式下抑制标志应为 true")
                // 切面退出后必须恢复调用方原有的租户上下文与路由状态
                assertEquals(101L, TenantContext.current())
                assertFalse(TenantContext.isRoutingSuppressed())
            }
        } finally {
            TenantContext.clear()
        }
    }

    @Test
    fun `未标注方法不受影响`() {
        TenantContext.clear()
        try {
            val observed = TenantContext.runWith(101L) { fixture.normal() }

            assertEquals(101L, observed.tenantId)
            assertFalse(observed.suppressed)
        } finally {
            TenantContext.clear()
        }
    }
}

/**
 * 测试夹具：一个方法标注 [WithoutTenantRouting]，一个不标注。
 *
 * 类与 `@WithoutTenantRouting` 方法都必须是 `open`：Spring AOP 使用 CGLIB 代理，
 * 而 Kotlin 类/成员默认 final。生产代码中的聚合/应用服务如需被切面代理，同样要加 `open`
 * （或将 `allopen` 插件纳入构建）。
 */
@Service
open class RoutingFixture {

    data class Observation(val tenantId: Long?, val suppressed: Boolean)

    @WithoutTenantRouting
    open fun withoutRouting(): Observation =
        Observation(TenantContext.current(), TenantContext.isRoutingSuppressed())

    open fun normal(): Observation =
        Observation(TenantContext.current(), TenantContext.isRoutingSuppressed())
}
