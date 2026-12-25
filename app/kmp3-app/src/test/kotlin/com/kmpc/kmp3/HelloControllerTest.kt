package com.kmpc.kmp3

import com.kmpc.identityaccess.application.port.JwtCodec
import com.kmpc.identityaccess.application.port.JwtClaims
import com.kmpc.identityaccess.application.port.TokenType
import java.time.Instant
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get

/**
 * 组合根的入站安全姿态（`/api/hello` 只是一个**样本端点**，用它说明全局规则）。
 *
 * Phase 0.7.4 把 identity-access 接进组合根后，这里的期望**必须**一起改：
 * identity-access 引入 Spring Security 的过滤器链，规则是"放行清单之外一律要认证"。
 * 若只加依赖不改测试，症状是这条用例静默从 200 变 401——看起来像端点坏了，
 * 实际是安全姿态变了。因此下面两条用例把姿态**显式钉住**：
 * 无令牌 → 401；持有效令牌 → 200。
 *
 * 这里只验证"令牌能被过滤器链接受"这一层；账号、口令、权限码的真实链路
 * 由 `EndToEndSmokeIT` 用真实数据库账号端到端覆盖。
 */
@SpringBootTest
@AutoConfigureMockMvc
class HelloControllerTest {

    @Autowired
    lateinit var mockMvc: MockMvc

    /** 用**本进程真实的**编解码器签发令牌：测试不自己拼 JWT，否则签名算法漂移测不出来。 */
    @Autowired
    lateinit var jwtCodec: JwtCodec

    @Test
    fun `未携带令牌访问业务端点返回 401`() {
        mockMvc.get("/api/hello/Kotlin?count=2") {
        }.andExpect {
            status { isUnauthorized() }
        }
    }

    @Test
    fun `携带本进程签发的访问令牌访问业务端点返回问候 json`() {
        val now = Instant.now()
        val token = jwtCodec.sign(
            JwtClaims(
                // `sub` 是**十进制的账号 id**：主键归一为 `Long` 后，过滤器用
                // `subject.toLongOrNull()` 解析主体，解析不出来就按"不是本上下文负责的身份"处理
                // （不建立认证 ⇒ 受保护端点 401）。旧的 `"test-account"` 这类非数字主体
                // 因此不再能通过安全链：用例会从"令牌被接受"变成"令牌被拒"。
                subject = ACCOUNT_ID.toString(),
                jwtId = "test-jti-${now.toEpochMilli()}",
                type = TokenType.ACCESS,
                issuedAt = now,
                expiresAt = now.plusSeconds(900),
                // 令牌里没有租户与权限码（2026-09-18 认证模型切换）：租户来自 `X-Tenant-Id`
                // 请求头并按员工关系校验，权限码每请求从员工角色现算。
                // `/api/hello` 既不要求租户也不要求权限码，因此这个令牌够用；
                // 二者真正被用到的场景见 EndToEndSmokeIT。
            ),
        )

        mockMvc.get("/api/hello/Kotlin?count=2") {
            header("Authorization", "Bearer $token")
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.message") { value("Hello, Kotlin!") }
            jsonPath("$.data.count") { value(2) }
        }
    }

    private companion object {
        /**
         * 令牌主体里的账号 id（十进制字符串）。
         *
         * 取值只要求"是个正整数"：本用例验证的是"本进程签发的令牌能被过滤器链接受"，
         * 账号是否真实存在由 `EndToEndSmokeIT` 用真实注册的账号覆盖。
         */
        const val ACCOUNT_ID = 9_002_001L
    }
}
