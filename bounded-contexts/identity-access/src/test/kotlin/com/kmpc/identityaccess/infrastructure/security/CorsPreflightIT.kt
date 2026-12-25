package com.kmpc.identityaccess.infrastructure.security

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
 * **真实容器**下的 CORS：预检必须被应答，而且错误响应也要带跨域头。
 *
 * ## 为什么必须是真实 Tomcat（MockMvc 抓不到这一整类问题）
 *
 * 浏览器跨域访问本 API 时，两件事只有真实容器 + 过滤器链才成立：
 *
 * 1. **预检请求（`OPTIONS`）不带 `Authorization` 头**。若 CORS 由 `HandlerMapping`
 *    （`WebMvcConfigurer.addCorsMappings` / `@CrossOrigin`）处理，它会排在安全过滤器链**之后**，
 *    于是预检先撞上 `anyRequest().authenticated()` ⇒ **401**。浏览器把这报成 CORS 错误，
 *    前端看到"跨域被拦"，而服务端日志里**什么都没有**——这是最费时间的一类排查。
 *    正确做法是 `CorsFilter` 排在安全链之前（见 `ApiWebAutoConfiguration` 的 KDoc），
 *    本用例的 `预检请求不被安全链拦成 401` 就是这件事的守卫。
 * 2. **错误响应也要带 `Access-Control-Allow-Origin`**。否则浏览器会**丢弃响应体**，
 *    前端只能报"网络错误"，而我们精心统一的 `{code,data,msg}`（含"请登录""手机号已注册"）
 *    根本到不了前端。这一条对 401/403/400/404/405 全都成立，因此下面逐个断言。
 *
 * `MockMvc` 默认不装过滤器链，上述两点在 MockMvc 下**全是假绿**；`KmpcCorsTest`
 * 只覆盖过滤器自身的语义（放行/拒绝/短路），覆盖不了"顺序"与"真实响应"。
 *
 * 本用例不读写业务数据，但上下文仍需要真实 MySQL 才能启动（ADR-0004）。
 */
@SpringBootTest(
    classes = [IdentityAccessTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
class CorsPreflightIT {

    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var codec: JwtCodec

    private val http: HttpClient = HttpClient.newHttpClient()

    private val frontend = "http://localhost:5173"

    private fun send(
        method: String,
        path: String,
        origin: String? = frontend,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
    ): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
        origin?.let { builder.header("Origin", it) }
        headers.forEach { (k, v) -> builder.header(k, v) }
        builder.method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun assertCorsHeader(response: HttpResponse<String>, because: String) {
        assertEquals(
            frontend,
            response.headers().firstValue("Access-Control-Allow-Origin").orElse(null),
            "$because；没有这个头，浏览器会丢弃响应体，前端只能报\"网络错误\"（看不到 {code,data,msg}）。" +
                "实际响应：${response.statusCode()} ${response.body()}",
        )
    }

    /**
     * 预检：**200 而不是 401**，且回显方法/请求头。
     *
     * 这是"CORS 过滤器排在安全链之前"的守卫。把过滤器顺序改回默认（或改用
     * `WebMvcConfigurer.addCorsMappings`）时，这里立刻变成 401。
     */
    @Test
    fun `预检请求不被安全链拦成 401`() {
        val response = send(
            "OPTIONS",
            "/api/identity/me",
            headers = mapOf(
                "Access-Control-Request-Method" to "GET",
                "Access-Control-Request-Headers" to "authorization,x-tenant-id",
            ),
        )

        assertEquals(
            200,
            response.statusCode(),
            "预检必须被 CORS 过滤器直接应答。若得到 401，说明过滤器排在安全链之后" +
                "（或 CORS 交给 HandlerMapping 处理了）——浏览器会把它报成 CORS 错误。响应体：${response.body()}",
        )
        assertCorsHeader(response, "预检响应缺少 Access-Control-Allow-Origin")
        val allowedHeaders = response.headers().firstValue("Access-Control-Allow-Headers").orElse("")
        assertTrue(
            allowedHeaders.contains("x-tenant-id", ignoreCase = true),
            "预检必须放行 X-Tenant-Id（租户级端点全靠它路由分表），实际：$allowedHeaders",
        )
        assertTrue(
            response.headers().firstValue("Access-Control-Allow-Methods").orElse("").contains("GET"),
            "预检必须声明允许的方法",
        )
        assertTrue(response.headers().firstValue("Access-Control-Max-Age").isPresent, "缺少预检缓存时长")
    }

    /** 未认证（401）：错误响应也必须带跨域头，否则前端读不到"请登录"。 */
    @Test
    fun `未认证的 401 响应带跨域头`() {
        val response = send("GET", "/api/identity/me")

        assertEquals(401, response.statusCode(), response.body())
        assertCorsHeader(response, "401 响应缺少跨域头")
        assertTrue(response.body().contains("\"code\":401"), "错误体应是统一外壳，实际：${response.body()}")
    }

    /** 业务失败（400）：同理，前端要能读到"手机号或口令不正确"。 */
    @Test
    fun `业务失败的 400 响应带跨域头`() {
        val response = send(
            "POST",
            "/api/auth/login",
            headers = mapOf("Content-Type" to "application/json"),
            body = """{"phone":"13999990000","password":"whatever"}""",
        )

        assertEquals(400, response.statusCode(), response.body())
        assertCorsHeader(response, "400 响应缺少跨域头")
    }

    /**
     * 路径不存在（404）与方法不支持（405）：也走同一条路径。
     *
     * 两条都**必须带令牌**：未认证时安全链先给 401（`anyRequest().authenticated()` 在
     * 路由之前），这是刻意的——"路径写错"与"没登录"是两件事，只有认证之后才能区分
     * （见 `ErrorDispatchStatusIT`）。
     */
    @Test
    fun `404 与 405 响应带跨域头`() {
        val token = accessToken()

        val notFound = send("GET", "/api/does-not-exist", headers = mapOf("Authorization" to "Bearer $token"))
        assertEquals(404, notFound.statusCode(), notFound.body())
        assertCorsHeader(notFound, "404 响应缺少跨域头")

        val wrongMethod = send("POST", "/api/identity/me", headers = mapOf("Authorization" to "Bearer $token"))
        assertEquals(405, wrongMethod.statusCode(), wrongMethod.body())
        assertCorsHeader(wrongMethod, "405 响应缺少跨域头")
    }

    /**
     * 用真实编解码器签一个访问令牌（不落库：认证只依赖令牌声明）。
     *
     * `sub` **必须是数字**：账号 id 是 `bigint`，过滤器按十进制解析主体
     * （`JwtAuthenticationFilter` 里 `subject.toLongOrNull()`），解析不出来就当作匿名请求 ⇒ 401，
     * 而下面的 404/405 用例要的正是"已认证之后"才能区分出来的状态码。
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

    /** 同源/非浏览器请求（没有 `Origin`）不该被加上 CORS 头——免得把"跨域专用头"当成通用头。 */
    @Test
    fun `没有 Origin 的请求不带跨域头`() {
        val response = send("GET", "/api/identity/me", origin = null)

        assertEquals(401, response.statusCode(), response.body())
        assertTrue(
            response.headers().firstValue("Access-Control-Allow-Origin").isEmpty,
            "非跨域请求不该出现 Access-Control-Allow-Origin",
        )
    }

    private companion object {

        /**
         * 令牌主体（账号 id）的夹具值。
         *
         * 账号 id 是 `bigint`，占位值不再是 `"it-cors-account"` 这样的字符串；
         * 本用例不落库、不查账号，只需要"主体是一个合法的数字账号 id"。
         */
        const val ACCOUNT_ID = 900_000_002L
    }
}
