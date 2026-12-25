package com.kmpc.orgstructure.it

import com.kmpc.orgstructure.api.TenantContextFilter
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.context.annotation.Bean
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * **安全回归测试**：`X-Tenant-Id` 请求头过滤器必须**默认关闭**。
 *
 * 这条用例存在的理由不是"覆盖一个 Bean"，而是钉住一条具体的越权路径：
 * 该过滤器与 Phase 0.7.4 的令牌过滤器叠加时，**令牌不带 `tid`** 的场景下
 * 请求头建立的租户上下文仍然生效，客户端可用任意 `X-Tenant-Id` 冒充租户——
 * 在表级隔离（ADR-0001）下等于跨租户读写。
 *
 * 因此它的默认值是一个**安全属性**，而不是配置偏好：任何把默认值改成 `true`
 * （或把 `@ConditionalOnProperty` 删掉）的改动都必须让这条用例变红。
 *
 * 说明：本用例显式把开关设为 `false`（即使 `application.properties` 里为集成测试打开了它），
 * 才能验证"默认/关闭态"下的装配结果；生产组合根没有任何地方打开它。
 */
@SpringBootTest(
    classes = [TenantContextFilterDisabledTest.TestApplication::class],
    properties = ["kmpc.org.tenant-context-header.enabled=false"],
)
class TenantContextFilterDisabledTest {

    @SpringBootApplication
    @EntityScan("com.kmpc")
    class TestApplication {

        /** 入驻步骤回报替身（生产里由 platform-tenant 供应；订阅方依赖它）。 */
        @Bean
        fun itOnboardingStepReportingPort(): InMemoryOnboardingStepReportingPort =
            InMemoryOnboardingStepReportingPort()
    }

    @Autowired private lateinit var context: ApplicationContext

    @Test
    fun `关闭开关后请求头租户过滤器不得注册`() {
        val beans = context.getBeanNamesForType(TenantContextFilter::class.java)
        assertTrue(
            beans.isEmpty(),
            "TenantContextFilter 必须默认不注册：它从请求头取租户，与令牌过滤器叠加时" +
                "会让『令牌不带 tid』的请求用客户端自称的租户读写数据（跨租户）。" +
                "实际注册的 Bean：${beans.toList()}",
        )
    }

    @Test
    fun `租户上下文端口仍然可用（关掉的只是入站请求头这一条来源）`() {
        // 关闭过滤器不等于"没有租户上下文能力"：事件监听器、将来的令牌过滤器
        // 都要用同一个端口建立上下文，因此这个 Bean 必须仍在。
        assertTrue(
            context.getBeanNamesForType(com.kmpc.orgstructure.domain.port.TenantContextScope::class.java).isNotEmpty(),
            "TenantContextScope 是租户上下文的唯一建立端口，不得随过滤器一起消失",
        )
        assertFalse(context.getBeanNamesForType(TenantContextFilter::class.java).isNotEmpty())
    }
}
