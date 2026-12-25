package com.kmpc.platform.web

import jakarta.servlet.FilterChain
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.WebApplicationContextRunner
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.web.cors.CorsConfigurationSource
import org.springframework.web.filter.CorsFilter
import java.time.Duration
import java.util.function.Supplier
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * CORS 过滤器的**语义**：预检短路、来源放行/拒绝、危险组合拦在启动期。
 *
 * ## 为什么这里用裸过滤器而不是 MockMvc / 真容器
 *
 * 本用例要钉的是"规则本身"（哪些来源放行、预检是否短路、缺头怎么办），不需要 MVC
 * 也不需要安全链——用 [MockHttpServletRequest] 直接驱动 [CorsFilter]，失败时的定位成本最低。
 *
 * **"过滤器排在安全链之前"这件事本用例测不到**（那是注册顺序问题，不是过滤器行为），
 * 由 `identity-access` 的真实 Tomcat 用例 `CorsPreflightIT` 覆盖：它断言"预检得到 200
 * 而不是 401"，顺序错了就报红。**MockMvc 抓不到顺序错误**（默认不装过滤器链）。
 *
 * 期望值全部来自实测的 Spring 行为（`DefaultCorsProcessor` / `CorsConfiguration`）：
 *
 * - `allowedHeaders` 含 `*` ⇒ **回显**客户端声明的头（不是把字面量 `*` 写进响应头）；
 * - `allowedHeaders` 留空 ⇒ **不是"全部允许"**，而是"预检带任何请求头就拒绝"（403）。
 *   这条最容易配错（配完看起来更严格，实际把前端打死），所以有专门的用例钉住它。
 */
class KmpcCorsTest {

    private val frontend = "http://localhost:5173"

    private fun filter(props: KmpcCorsProperties = KmpcCorsProperties()): CorsFilter =
        CorsFilter(ApiWebAutoConfiguration().kmpcCorsConfigurationSource(props))

    private fun preflight(
        origin: String,
        method: String = "GET",
        headers: String? = "authorization,x-tenant-id",
        path: String = "/api/identity/me",
    ): MockHttpServletRequest = MockHttpServletRequest("OPTIONS", path).apply {
        addHeader("Origin", origin)
        addHeader("Access-Control-Request-Method", method)
        headers?.let { addHeader("Access-Control-Request-Headers", it) }
    }

    private fun actual(origin: String?, method: String = "GET", path: String = "/api/identity/me"): MockHttpServletRequest =
        MockHttpServletRequest(method, path).apply { origin?.let { addHeader("Origin", it) } }

    /** 预检：200、回显请求头与方法、带 max-age，且**不再继续往下走**。 */
    @Test
    fun `预检请求被直接应答且不继续走后续过滤器`() {
        val response = MockHttpServletResponse()
        var reachedChain = false

        filter().doFilter(preflight(frontend), response, FilterChain { _, _ -> reachedChain = true })

        assertEquals(200, response.status, response.contentAsString)
        assertEquals(frontend, response.getHeader("Access-Control-Allow-Origin"))
        assertTrue(response.getHeader("Access-Control-Allow-Headers")!!.contains("x-tenant-id", ignoreCase = true))
        assertTrue(response.getHeader("Access-Control-Allow-Methods")!!.contains("GET"))
        assertEquals("3600", response.getHeader("Access-Control-Max-Age"))
        assertFalse(reachedChain, "预检已在 CORS 过滤器内应答，不能再往下走（否则会撞上安全链得到 401）")
    }

    /** 非预检请求：响应头照写，但请求**必须**继续往下走。 */
    @Test
    fun `非预检请求带上跨域响应头后继续走后续过滤器`() {
        val response = MockHttpServletResponse()
        var reachedChain = false

        filter().doFilter(actual(frontend), response, FilterChain { _, _ -> reachedChain = true })

        assertTrue(reachedChain, "非预检请求不能被 CORS 过滤器短路")
        assertEquals(frontend, response.getHeader("Access-Control-Allow-Origin"))
    }

    /**
     * **响应头在进入后续过滤器之前就写好**——这是"前端能读到统一错误体"的前提。
     *
     * 后续过滤器（安全链）把状态码改成 401/403 之后，CORS 头仍在响应上；
     * 若 CORS 头只在正常路径上写，浏览器会把 401 的响应体整个丢掉，前端只能报"网络错误"。
     */
    @Test
    fun `后续过滤器改写状态码后跨域响应头依然存在`() {
        val response = MockHttpServletResponse()

        filter().doFilter(actual(frontend), response, FilterChain { _, res ->
            (res as MockHttpServletResponse).status = 401
        })

        assertEquals(401, response.status)
        assertEquals(frontend, response.getHeader("Access-Control-Allow-Origin"))
    }

    /** 没有 `Origin` 头（同源请求、curl、服务端调用）时不该写任何 CORS 头。 */
    @Test
    fun `同源请求不写跨域响应头`() {
        val response = MockHttpServletResponse()
        filter().doFilter(actual(origin = null), response, FilterChain { _, _ -> })

        assertNull(response.getHeader("Access-Control-Allow-Origin"), "非跨域请求不该出现 CORS 头")
    }

    /** 默认允许任意来源（前端换端口、换机器调试时不必逐个登记）。 */
    @Test
    fun `默认允许任意来源`() {
        val response = MockHttpServletResponse()
        filter().doFilter(preflight("http://192.168.1.20:3000"), response, FilterChain { _, _ -> })

        assertEquals(200, response.status)
        assertEquals("http://192.168.1.20:3000", response.getHeader("Access-Control-Allow-Origin"))
    }

    /** 显式列出来源时：清单内的放行（含子域通配），清单外的**不写 CORS 头**。 */
    @Test
    fun `显式来源清单只放行清单内的来源`() {
        val props = KmpcCorsProperties().apply {
            allowedOriginPatterns = mutableListOf(frontend, "https://*.example.com")
        }
        val cors = filter(props)

        val allowed = MockHttpServletResponse()
        cors.doFilter(preflight(frontend), allowed, FilterChain { _, _ -> })
        assertEquals(200, allowed.status)
        assertEquals(frontend, allowed.getHeader("Access-Control-Allow-Origin"))

        val subdomain = MockHttpServletResponse()
        cors.doFilter(preflight("https://admin.example.com"), subdomain, FilterChain { _, _ -> })
        assertEquals("https://admin.example.com", subdomain.getHeader("Access-Control-Allow-Origin"))

        val denied = MockHttpServletResponse()
        cors.doFilter(preflight("https://evil.example.net"), denied, FilterChain { _, _ -> })
        assertNull(
            denied.getHeader("Access-Control-Allow-Origin"),
            "清单外的来源不得拿到 CORS 头——给了就等于任何网站都能读本 API 的响应",
        )
    }

    /**
     * **`allowedHeaders` 留空不是"全部允许"**（Spring 的语义：预检带任何请求头就拒绝）。
     *
     * 这条用例钉的是一个"配了看起来更安全、实际把前端打死"的坑：留空后预检返回
     * 403 `Invalid CORS request`，浏览器只报 CORS 错误，服务端日志里没有任何异常。
     */
    @Test
    fun `allowedHeaders 留空时带自定义头的预检会被拒绝`() {
        val props = KmpcCorsProperties().apply { allowedHeaders = mutableListOf() }
        val response = MockHttpServletResponse()

        filter(props).doFilter(preflight(frontend), response, FilterChain { _, _ -> })

        assertEquals(403, response.status, "Spring 的语义：allowedHeaders 留空 ⇒ 预检带请求头即拒绝")
    }

    /** 默认配置下前端加的任意自定义头都能过预检（`*` = 回显，而不是写死一个 `*`）。 */
    @Test
    fun `默认配置回显任意自定义请求头`() {
        val response = MockHttpServletResponse()
        filter().doFilter(
            preflight(frontend, headers = "authorization,x-tenant-id,x-request-id"),
            response,
            FilterChain { _, _ -> },
        )

        assertEquals(200, response.status)
        val allowed = response.getHeader("Access-Control-Allow-Headers")!!
        assertTrue(allowed.contains("x-request-id", ignoreCase = true), "实际回显：$allowed")
        assertFalse(allowed.contains("*"), "`*` 的语义是回显，不该把字面量 `*` 写进响应头：$allowed")
    }

    /** 未登记的响应头对 JS 不可见；登记后才出现在 `Access-Control-Expose-Headers`。 */
    @Test
    fun `exposedHeaders 只暴露登记过的响应头`() {
        val plain = MockHttpServletResponse()
        filter().doFilter(actual(frontend), plain, FilterChain { _, _ -> })
        assertNull(plain.getHeader("Access-Control-Expose-Headers"))

        val props = KmpcCorsProperties().apply { exposedHeaders = mutableListOf("X-Request-Id") }
        val exposed = MockHttpServletResponse()
        filter(props).doFilter(actual(frontend), exposed, FilterChain { _, _ -> })
        assertEquals("X-Request-Id", exposed.getHeader("Access-Control-Expose-Headers"))
    }

    /**
     * **凭据 + 通配符来源 ⇒ 装配期失败**。
     *
     * Spring 自己会拦住 `allowedOrigins=["*"] + credentials`，但 **patterns 模式绕过了它的校验**
     * ——这个组合等于"任何网站都能带着用户的 Cookie 调用本 API"，必须在装配期就拒绝，
     * 而不是等它静默生效。
     */
    @Test
    fun `允许凭据时不得使用通配符来源`() {
        val props = KmpcCorsProperties().apply { allowCredentials = true }

        val failure = assertFailsWith<IllegalStateException> {
            ApiWebAutoConfiguration().kmpcCorsConfigurationSource(props)
        }
        assertTrue(failure.message!!.contains("allow-credentials"), failure.message!!)

        // 显式列出来源后可以开启凭据（来源成了白名单，不再有"任意网站"的问题）
        props.allowedOriginPatterns = mutableListOf(frontend)
        val response = MockHttpServletResponse()
        filter(props).doFilter(preflight(frontend), response, FilterChain { _, _ -> })
        assertEquals("true", response.getHeader("Access-Control-Allow-Credentials"))
    }

    /** 方法清单是显式的：没登记的方法在预检阶段就被拒绝，而不是"看起来能用"。 */
    @Test
    fun `未登记的方法在预检阶段被拒绝`() {
        val props = KmpcCorsProperties().apply { allowedMethods = mutableListOf("GET", "POST") }
        val response = MockHttpServletResponse()

        filter(props).doFilter(preflight(frontend, method = "DELETE"), response, FilterChain { _, _ -> })

        assertEquals(403, response.status)
    }

    /** 缓存时长可配（预检往返次数直接影响前端首屏的请求数）。 */
    @Test
    fun `maxAge 可配置`() {
        val props = KmpcCorsProperties().apply { maxAge = Duration.ofMinutes(10) }
        val response = MockHttpServletResponse()

        filter(props).doFilter(preflight(frontend), response, FilterChain { _, _ -> })

        assertEquals("600", response.getHeader("Access-Control-Max-Age"))
    }

    /**
     * 装配层：默认注册 CORS 过滤器，且顺序**必须早于安全链**；`enabled=false` 时完全不注册。
     *
     * 顺序断言是这条用例的重点：Boot 直接暴露 `CorsFilter` Bean 时会按默认顺序
     * （`LOWEST_PRECEDENCE`）注册，排在安全链之后 ⇒ 预检被 401 拦掉。
     * 用 [WebApplicationContextRunner] 而不是 [org.springframework.boot.test.context.runner.ApplicationContextRunner]：
     * 后者不是 Web 上下文，`@ConditionalOnWebApplication(SERVLET)` 会让整条自动装配都不生效
     * ——那样"关掉时不注册"会**假绿**。
     */
    @Test
    fun `默认注册 CORS 过滤器且顺序早于安全链`() {
        val runner = WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ApiWebAutoConfiguration::class.java))

        runner.run { ctx ->
            val registration = ctx.getBean("kmpcCorsFilter", FilterRegistrationBean::class.java)
            assertEquals(OrderedHighestPrecedence, registration.order, "CORS 过滤器必须排在安全链（-100）之前")
        }

        runner.withPropertyValues("kmpc.cors.enabled=false").run { ctx ->
            assertFalse(ctx.containsBean("kmpcCorsFilter"), "关掉 CORS 后不该再注册过滤器")
            assertTrue(ctx.containsBean("apiExceptionAdvice"), "关掉 CORS 不该影响统一返回体的异常映射")
        }
    }

    /**
     * **上下文里已存在别的 `CorsConfigurationSource` 时，仍然使用本模块的规则。**
     *
     * 这条钉的是一个实测踩到的坑：`@ConditionalOnMissingBean`（无参）按**返回类型**判断，
     * 而 Spring MVC 自己注册了 `mvcHandlerMappingIntrospector`（`HandlerMappingIntrospector`
     * 实现了 `CorsConfigurationSource`）⇒ 本模块的规则 Bean **被静默跳过**，过滤器拿到 MVC
     * 那套规则，症状是"预检 200 但没有 `Access-Control-Allow-Origin`"——配置看起来配上了，
     * 前端照样跨域失败。这里显式放一个同名类型的 Bean 来复现那个上下文。
     */
    @Test
    fun `上下文里已有其他 CorsConfigurationSource 时仍使用本模块规则`() {
        // 模拟 Spring MVC 的 mvcHandlerMappingIntrospector：一个"永远返回 null 规则"的源
        val competing: CorsConfigurationSource = CorsConfigurationSource { null }
        WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ApiWebAutoConfiguration::class.java))
            .withBean("mvcHandlerMappingIntrospector", CorsConfigurationSource::class.java, Supplier { competing })
            .run { ctx ->
                assertTrue(
                    ctx.containsBean("kmpcCorsConfigurationSource"),
                    "本模块的 CORS 规则 Bean 被别的 CorsConfigurationSource 挤掉了",
                )

                val registration = ctx.getBean("kmpcCorsFilter", FilterRegistrationBean::class.java)
                val response = MockHttpServletResponse()
                @Suppress("UNCHECKED_CAST")
                (registration.filter as CorsFilter).doFilter(preflight(frontend), response, FilterChain { _, _ -> })

                assertEquals(200, response.status, "若用上了别的规则源，预检会被拒绝或没有跨域头")
                assertEquals(frontend, response.getHeader("Access-Control-Allow-Origin"))
            }
    }

    private companion object {
        /** `Ordered.HIGHEST_PRECEDENCE`。 */
        private const val OrderedHighestPrecedence = Int.MIN_VALUE
    }
}
