package com.kmpc.identityaccess.infrastructure.security

import com.kmpc.contracts.response.ErrorCode
import com.kmpc.identityaccess.application.port.JwtCodec
import com.kmpc.identityaccess.application.port.JwtClaims
import com.kmpc.identityaccess.application.port.TokenType
import com.kmpc.identityaccess.testsupport.IdentityAccessTestApplication
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 真实 Tomcat 容器（`RANDOM_PORT`）下的错误响应状态码测试：
 * 补足 `MockMvc` 不触发 ERROR 派发的盲区，确保 403/404/405 不被安全链覆盖为空体 401。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
@SpringBootTest(
    classes = [IdentityAccessTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
class ErrorDispatchStatusIT {

    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var codec: JwtCodec

    private val http: HttpClient = HttpClient.newHttpClient()

    /**
     * "已认证但进不了租户"由**租户准入判定**触发（`X-Tenant-Id` 指向一个该账号没有员工关系的租户），
     * 而不是"令牌里没有权限码"（令牌已经不带权限码了）。
     *
     * 状态码归类收口后它是 **400 + `10005`**（业务码）——但这条用例的**原意不变**：
     * 它要钉的是"状态码没有被 ERROR 派发覆盖成 401"。若 `/error` 被安全链拦下，
     * 这里会得到 401，用例照样报红。
     */
    @Test
    fun `已认证但进不了租户返回 400 加业务码而不是被覆盖成 401`() {
        val response = send("GET", "/api/identity/me", accessToken(), tenantId = 9000401L)

        assertEquals(
            400,
            response.statusCode(),
            "应为 400（已认证、但账号在本租户没有有效员工关系 ⇒ 业务码 10005）。若得到 401，" +
                "通常是 /error 未放行导致 ERROR 派发被安全链拦下。响应体：${response.body()}",
        )
        assertTrue(
            response.body().contains("\"code\":${ErrorCode.TENANT_ACCESS_DENIED.code}"),
            "拒绝原因应是可机器识别的业务码（统一返回体 {code,data,msg}），实际响应体：${response.body()}",
        )
    }

    @Test
    fun `已认证访问不存在的路径返回 404 而不是被覆盖成 401`() {
        val response = send("GET", "/api/does-not-exist", accessToken())

        assertEquals(
            404,
            response.statusCode(),
            "应为 404。若得到 401，说明错误派发（/error）被安全链拦下并覆盖了真实状态码。" +
                "响应体：${response.body()}",
        )
    }

    @Test
    fun `已认证用错方法返回 405 而不是被覆盖成 401`() {
        val response = send("POST", "/api/identity/me", accessToken())

        assertEquals(
            405,
            response.statusCode(),
            "应为 405。若得到 401，同上是 /error 未放行。" +
                "响应体：${response.body()}",
        )
    }

    @Test
    fun `未认证请求受保护端点仍然是 401`() {
        val response = send("GET", "/api/identity/me", token = null)

        // 这条是"上一条修复没有顺手把认证放水"的反向守卫：
        // 放行 /error 只是让错误响应能如实返回，不能让受保护端点变成匿名可访问。
        assertEquals(401, response.statusCode(), "未认证仍应为 401，响应体：${response.body()}")
    }

    /**
     * 用真实编解码器签一个访问令牌（不落库：认证只依赖令牌声明）。
     *
     * 令牌里**没有**租户与权限码（2026-09-18 认证模型切换），因此本用例里的令牌
     * 只能证明"认证通过"，不能证明"有权限"——权限不足的 403 由 `@PreAuthorize` 给，
     * 而那个需要 `X-Tenant-Id` + 有效员工关系（见 `JwtAuthenticationFilter`）。
     *
     * `sub` **必须是数字**：账号 id 是 `bigint`，过滤器按十进制解析主体
     * （`JwtAuthenticationFilter` 里 `subject.toLongOrNull()`），解析不出来就当作匿名请求 ⇒ 401。
     * 本用例要的是"已认证、但进不了租户"，因此这里给一个数字账号 id（不需要在库中存在：
     * 不带 `X-Tenant-Id` 的请求不会查账号）。
     */
    private fun accessToken(): String {
        val now = Instant.now()
        return codec.sign(
            JwtClaims(
                subject = ACCOUNT_ID.toString(),
                jwtId = UUID.randomUUID().toString(),
                type = TokenType.ACCESS,
                issuedAt = now,
                expiresAt = now.plusSeconds(300),
            ),
        )
    }

    private fun send(
        method: String,
        path: String,
        token: String?,
        tenantId: Long? = null,
    ): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
        if (token != null) builder.header("Authorization", "Bearer $token")
        if (tenantId != null) builder.header("X-Tenant-Id", tenantId.toString())
        builder.method(method, HttpRequest.BodyPublishers.noBody())
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    private companion object {

        /**
         * 令牌主体（账号 id）的夹具值。
         *
         * 账号 id 是 `bigint`，因此占位值不再是 `"it-error-dispatch-account"` 这样的字符串。
         * 本用例不落库、不查账号，只需要"主体是一个合法的数字账号 id"。
         */
        const val ACCOUNT_ID = 900_000_001L
    }
}
