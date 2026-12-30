package com.kmpc.platform.web

import jakarta.servlet.DispatcherType
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.MessageSource
import org.springframework.context.annotation.Bean
import org.springframework.context.support.AbstractApplicationContext
import org.springframework.core.Ordered
import org.springframework.web.cors.CorsConfiguration
import org.springframework.web.cors.CorsConfigurationSource
import org.springframework.web.cors.UrlBasedCorsConfigurationSource
import org.springframework.web.filter.CorsFilter
import org.springframework.web.servlet.DispatcherServlet
import org.springframework.web.servlet.LocaleResolver
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.ser.std.ToStringSerializer

/**
 * 对外 HTTP 契约层自动装配：注册 [ApiExceptionAdvice]、排在安全链之前的 [CorsFilter]
 *（`HIGHEST_PRECEDENCE`，勿在安全配置再开 `http.cors()`）及全局 `Long` → 字符串序列化。
 * 装配动机与预检/错误响应头约束见 `docs/backend/design-notes/platform-and-app.md` §1.2。
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableConfigurationProperties(KmpcCorsProperties::class)
class ApiWebAutoConfiguration {

    @Bean(name = [AbstractApplicationContext.MESSAGE_SOURCE_BEAN_NAME])
    @ConditionalOnMissingBean(name = [AbstractApplicationContext.MESSAGE_SOURCE_BEAN_NAME])
    fun messageSource(): MessageSource = ApiMessageResolver.createDefaultMessageSource()

    @Bean(name = [DispatcherServlet.LOCALE_RESOLVER_BEAN_NAME])
    @ConditionalOnMissingBean(name = [DispatcherServlet.LOCALE_RESOLVER_BEAN_NAME])
    fun localeResolver(): LocaleResolver = ApiMessageResolver.createDefaultLocaleResolver()

    @Bean
    @ConditionalOnMissingBean
    fun apiMessageResolver(messageSource: MessageSource): ApiMessageResolver =
        ApiMessageResolver(messageSource)

    @Bean
    @ConditionalOnMissingBean
    fun apiExceptionAdvice(apiMessageResolver: ApiMessageResolver): ApiExceptionAdvice =
        ApiExceptionAdvice(apiMessageResolver)

    /**
     * 全局把 `Long` 序列化成字符串：雪花式业务 id 远超 `Number.MAX_SAFE_INTEGER`，
     * 浏览器直接用 JSON number 读取会丢精度。反序列化不改：Jackson 仍支持 JSON 字符串
     * 绑定到 `Long`，因此前端提交字符串 id、后端保持领域模型的 `Long` 口径不变。
     */
    @Bean
    @ConditionalOnMissingBean(name = ["longToStringJsonMapperBuilderCustomizer"])
    fun longToStringJsonMapperBuilderCustomizer(): JsonMapperBuilderCustomizer {
        val module = SimpleModule("KmpcLongToString").apply {
            addSerializer(Long::class.javaObjectType, ToStringSerializer.instance)
            addSerializer(Long::class.javaPrimitiveType, ToStringSerializer.instance)
        }
        return JsonMapperBuilderCustomizer { builder -> builder.addModule(module) }
    }

    /**
     * 全局把系统边界日期序列化成 `null`：`1970-01-01` / `9999-01-01` 是“未指定”或
     * “无穷远”的占位值，不能泄漏给前端当成真实业务日期展示。领域层仍可使用
     * `LocalDate.MIN` / `LocalDate.MAX` 参与比较和排序；这里只在对外 JSON 契约层抹平。
     */
    @Bean
    @ConditionalOnMissingBean(name = ["dateBoundaryJsonMapperBuilderCustomizer"])
    fun dateBoundaryJsonMapperBuilderCustomizer(): JsonMapperBuilderCustomizer {
        val module = SimpleModule("KmpcDateBoundaryNull").apply {
            addSerializer(LocalDate::class.javaObjectType, LocalDateBoundaryNullSerializer)
        }
        return JsonMapperBuilderCustomizer { builder -> builder.addModule(module) }
    }

    /**
     * CORS 规则：来源按**模式**匹配（支持 `https://` + `*.example.com` 的子域通配），并把
     * "允许凭据 + 通配符来源"这一危险组合拦在启动期（见下）。
     *
     * ## ⚠️ 条件必须是"按名字"而不是 `@ConditionalOnMissingBean`（实测踩过）
     *
     * 无参的 `@ConditionalOnMissingBean` 按**返回类型**（`CorsConfigurationSource`）判断，
     * 而 Spring MVC 自己就注册了一个该类型的 Bean——`mvcHandlerMappingIntrospector`
     * （`HandlerMappingIntrospector` 实现了 `CorsConfigurationSource`）。于是本方法**被跳过**，
     * 过滤器转而拿到 MVC 那套规则，症状是：**预检返回 200 却没有 `Access-Control-Allow-Origin`**，
     * 前端照样跨域失败，而配置看起来"已经配上了"。`@ConditionalOnMissingBean(name = ...)`
     * 只按名字判断，既避开了这个冲突，又保留"同名 Bean 可覆盖"的口子。
     */
    @Bean
    @ConditionalOnMissingBean(name = ["kmpcCorsConfigurationSource"])
    @ConditionalOnProperty(name = ["kmpc.cors.enabled"], havingValue = "true", matchIfMissing = true)
    fun kmpcCorsConfigurationSource(props: KmpcCorsProperties): CorsConfigurationSource {
        val wildcard = props.allowedOriginPatterns.any { it.contains("*") }
        // 凭据 + 通配符来源：任何网站都能带着用户的凭据调用本 API。Spring 允许这么配
        // （patterns 模式绕过了它自己的校验），因此这里显式拦住——静默放开是安全缺陷，
        // 而"启动失败 + 说清怎么改"能在部署前就暴露它。
        check(!(props.allowCredentials && wildcard)) {
            "CORS 配置非法：kmpc.cors.allow-credentials=true 不能与通配符来源" +
                "（kmpc.cors.allowed-origin-patterns=${props.allowedOriginPatterns}）同时使用——" +
                "那等于允许任何网站携带用户凭据调用本 API。" +
                "请显式列出前端来源（如 https://admin.example.com），或关闭 allow-credentials。"
        }
        if (wildcard) {
            logger.warn(
                "CORS 允许任意来源（kmpc.cors.allowed-origin-patterns=*）：任何网站都能从浏览器" +
                    "读取本 API 的响应。本 API 用 Bearer 令牌认证、且未开启 allow-credentials，" +
                    "匿名端点（注册/登录/发码）本就对公网开放，因此默认如此；" +
                    "生产建议显式列出前端来源。",
            )
        }

        val configuration = CorsConfiguration().apply {
            allowedOriginPatterns = props.allowedOriginPatterns
            allowedMethods = props.allowedMethods
            allowedHeaders = props.allowedHeaders
            exposedHeaders = props.exposedHeaders
            allowCredentials = props.allowCredentials
            maxAge = props.maxAge.seconds
        }
        return UrlBasedCorsConfigurationSource().apply { registerCorsConfiguration("/**", configuration) }
    }

    /**
     * 把 [CorsFilter] 注册到**安全链之前**（顺序理由见类 KDoc）。
     *
     * 用 `FilterRegistrationBean` 而不是直接暴露 `CorsFilter` Bean：直接暴露时 Boot 按
     * **默认顺序**（`LOWEST_PRECEDENCE`）注册，过滤器会排在安全链之后——预检又会被 401 拦掉，
     * 而**这个顺序错误在 MockMvc 测试里看不出来**（MockMvc 默认不装过滤器链）。
     */
    @Bean
    @ConditionalOnProperty(name = ["kmpc.cors.enabled"], havingValue = "true", matchIfMissing = true)
    fun kmpcCorsFilter(
        // 按**名字**注入：上下文里还有 Spring MVC 的 `mvcHandlerMappingIntrospector`
        // 也是 `CorsConfigurationSource`，按类型注入会变成"两个候选"（或悄悄注错那个）。
        @Qualifier("kmpcCorsConfigurationSource") source: CorsConfigurationSource,
    ): FilterRegistrationBean<CorsFilter> {
        val registration = FilterRegistrationBean(CorsFilter(source))
        registration.setName("kmpcCorsFilter")
        registration.addUrlPatterns("/*")
        registration.order = Ordered.HIGHEST_PRECEDENCE
        registration.setDispatcherTypes(
            DispatcherType.REQUEST,
            DispatcherType.ASYNC,
            DispatcherType.ERROR,
        )
        return registration
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(ApiWebAutoConfiguration::class.java)
    }
}

/** 对外隐藏 `LocalDate.MIN`、`LocalDate.MAX` 和系统边界日期，正常日期仍用 ISO 格式。 */
private object LocalDateBoundaryNullSerializer : ValueSerializer<LocalDate>() {
    private val boundaries = setOf(
        LocalDate.MIN,
        LocalDate.of(1970, 1, 1),
        LocalDate.MAX,
        LocalDate.of(9999, 1, 1),
    )

    override fun serialize(value: LocalDate, gen: JsonGenerator, ctxt: SerializationContext) {
        if (value in boundaries) {
            gen.writeNull()
        } else {
            gen.writeString(value.format(DateTimeFormatter.ISO_LOCAL_DATE))
        }
    }
}
