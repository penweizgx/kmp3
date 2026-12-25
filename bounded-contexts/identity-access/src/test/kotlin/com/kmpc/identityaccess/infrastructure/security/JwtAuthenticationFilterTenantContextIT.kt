package com.kmpc.identityaccess.infrastructure.security

import com.kmpc.contracts.response.ErrorCode
import com.kmpc.identityaccess.application.role.DefineRoleCmd
import com.kmpc.identityaccess.testsupport.IdentityAccessTestBase
import com.kmpc.identityaccess.testsupport.numberedId
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `JwtAuthenticationFilter` 与租户上下文之间的契约（走真实过滤器链 + 真实分表路由）。
 *
 * ## 本用例防的是什么
 *
 * 表级隔离（ADR-0001）要求"当前请求读写哪个租户的分表"完全由**已认证身份**决定。
 * 认证模型切换后租户来自 `X-Tenant-Id` 请求头，因此多了一条新的失效方式：
 * **请求头被当成可信输入**（不校验员工关系就建立上下文）= 跨租户读写。
 *
 * 因此这里逐条钉住四条契约：
 * 1. 请求头的租户在**通过准入判定后**变成请求线程的 `TenantContext`，并真的决定分表路由；
 * 2. 没有员工关系 / 租户非 ACTIVE 时**拒绝且不建立上下文**（业务代码根本跑不起来）；
 * 3. 不带请求头时**清掉**继承来的上下文（不继承外层），并伴随"缺上下文"的快速失败；
 * 4. 请求结束后线程上不残留租户上下文（线程池复用会把它带进下一个请求）。
 */
class JwtAuthenticationFilterTenantContextIT : IdentityAccessTestBase() {

    @Test
    fun `请求头的租户在准入通过后决定请求线程的租户上下文`() {
        defineRole(TestTenants.IDENTITY_A, "ROLE_A")
        defineRole(TestTenants.IDENTITY_B, "ROLE_B")
        val accountId = register(DEFAULT_PHONE)
        staffDirectory.employ(accountId, TestTenants.IDENTITY_A, numberedId(TestTenants.IDENTITY_A, 1))
        val token = loginAccessToken(DEFAULT_PHONE)

        val context = getJson("/api/test/tenant-context", token, tenantId = TestTenants.IDENTITY_A)
        check(context.status == 200) { "探针端点应可访问，实际 ${context.status}：${context.contentAsString}" }
        assertTenantId(context, TestTenants.IDENTITY_A)

        // 上下文真的驱动了分表路由：租户 A 的请求只看得见 A 的角色
        val visible = getJson("/api/test/visible-roles?codes=ROLE_A,ROLE_B", token, tenantId = TestTenants.IDENTITY_A)
        check(visible.status == 200) { visible.contentAsString }
        assertTenantId(visible, TestTenants.IDENTITY_A)
        assertTrue(
            read<Map<String, String>>(visible, "$.roles").containsKey("ROLE_A"),
            "租户 A 的请求必须看得到 A 的角色：${visible.contentAsString}",
        )
        assertFalse(
            read<Map<String, String>>(visible, "$.roles").containsKey("ROLE_B"),
            "跨租户泄漏：租户 A 的请求看到了 B 的角色：${visible.contentAsString}",
        )
    }

    /**
     * **认证模型切换后最重要的新增守卫**：请求头不是可信输入。
     *
     * 冒充租户（哪怕账号在其他租户里有员工关系）必须被拒，且**不得建立租户上下文**——
     * 若先建上下文再拒绝，任何漏过拒绝的代码路径（例如异步任务、异常处理里的查询）
     * 都会落到别的租户的分表上。
     */
    @Test
    fun `冒充其他租户被拒且不建立租户上下文`() {
        val accountId = register(DEFAULT_PHONE)
        staffDirectory.employ(accountId, TestTenants.IDENTITY_A, numberedId(TestTenants.IDENTITY_A, 1))
        val token = loginAccessToken(DEFAULT_PHONE)

        // 该账号在租户 B 没有员工关系：带 B 的请求头必须被拒（400 + 业务码 10005）
        val denied = getJson("/api/test/tenant-context", token, tenantId = TestTenants.IDENTITY_B)
        assertEquals(400, denied.status, denied.contentAsString)
        assertEquals(ErrorCode.TENANT_ACCESS_DENIED.code, read<Int>(denied, "$.code"), denied.contentAsString)
        assertNull(TenantContext.current(), "被拒的请求不得留下租户上下文")
    }

    @Test
    fun `不带请求头时不继承外层上下文，并以缺上下文快速失败`() {
        defineRole(TestTenants.IDENTITY_A, "ROLE_A")
        register(DEFAULT_PHONE)
        val token = loginAccessToken(DEFAULT_PHONE)

        TenantContext.runWith(TestTenants.IDENTITY_B) {
            val context = getJson("/api/test/tenant-context", token)
            check(context.status == 200) { context.contentAsString }
            assertNull(
                read<String?>(context, "$.tenantId"),
                "不带 X-Tenant-Id 的请求绝不能继承外层租户上下文（否则 = 跨租户读写）：${context.contentAsString}",
            )

            // 租户表读取在缺上下文时快速失败（400），而不是落到 B 的分表或模版表
            val visible = getJson("/api/test/visible-roles?codes=ROLE_A", token)
            assertEquals(400, visible.status, visible.contentAsString)

            assertEquals(
                TestTenants.IDENTITY_B,
                TenantContext.current(),
                "不继承 ≠ 破坏：外层上下文必须在请求结束后原样还原",
            )
        }
    }

    @Test
    fun `请求结束后线程上不残留租户上下文`() {
        val accountId = register(DEFAULT_PHONE)
        staffDirectory.employ(accountId, TestTenants.IDENTITY_A, numberedId(TestTenants.IDENTITY_A, 1))
        val token = loginAccessToken(DEFAULT_PHONE)

        // 进入本过滤器前线程上没有上下文（真实请求的常态）：退出后也必须没有
        assertNull(TenantContext.current(), "用例前置：测试线程应无租户上下文")
        getJson("/api/test/tenant-context", token, tenantId = TestTenants.IDENTITY_A)
        assertNull(
            TenantContext.current(),
            "过滤器退出后残留租户上下文：线程池复用时会把这个租户带进下一个请求",
        )
    }

    @Test
    fun `无令牌与非本上下文令牌都不会改变租户上下文`() {
        // 无令牌：外层上下文保持原样（本过滤器不认领这类请求）
        TenantContext.runWith(TestTenants.IDENTITY_B) {
            assertEquals(401, getJson("/api/test/tenant-context").status)
            assertEquals(TestTenants.IDENTITY_B, TenantContext.current())
        }

        // 伪造/非法令牌：同样不认领，不改上下文
        TenantContext.runWith(TestTenants.IDENTITY_B) {
            assertEquals(401, getJson("/api/test/tenant-context", "not-a-jwt").status)
            assertEquals(TestTenants.IDENTITY_B, TenantContext.current())
        }
    }

    /** 断言探针端点看到的租户 id。 */
    private fun assertTenantId(response: MockHttpServletResponse, expected: Long) {
        assertEquals(expected, readLong(response, "$.tenantId"), response.contentAsString)
    }

    private fun defineRole(tenantId: Long, code: String) {
        TenantContext.runWith(tenantId) {
            defineRoleHandler.handle(
                DefineRoleCmd(name = code, code = code, localResourceCodes = setOf("identity:account:read")),
            )
        }
    }
}
