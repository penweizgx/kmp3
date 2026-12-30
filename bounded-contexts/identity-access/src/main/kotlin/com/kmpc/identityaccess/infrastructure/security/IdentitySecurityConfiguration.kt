package com.kmpc.identityaccess.infrastructure.security

import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccessLogAttributes
import com.kmpc.identityaccess.application.auth.TenantAccessService
import com.kmpc.identityaccess.application.platform.PlatformAccessService
import com.kmpc.identityaccess.application.port.JwtCodec
import com.kmpc.platform.web.ApiMessageResolver
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.core.userdetails.UserDetailsService
import org.springframework.security.core.userdetails.UsernameNotFoundException
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter

/**
 * Spring Security 过滤器链（无状态 Bearer 令牌，关闭 session/csrf/formLogin/httpBasic/logout）。
 * 显式返回 401 入口点与 403 统一错误体；API 文档路径默认不放行，仅 `kmpc.api-docs.enabled=true` 时开放。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
@EnableMethodSecurity
class IdentitySecurityConfiguration {

    /**
     * 访问令牌过滤器（被过滤器链引用；单独成 Bean 便于测试直接构建链路）。
     *
     * 它同时承担"按 `X-Tenant-Id` 建立租户上下文 + 解析该租户下的权限码"，
     * 因此依赖 [TenantAccessService]（见两个类的 KDoc）。
     *
     * **2026-10-04 起还依赖 [PlatformAccessService]**：平台身份（`p_platform_operator`）
     * 在过滤器里判一次，既用于租户准入（平台管理员可以进没有员工关系的租户），
     * 也用于**无租户头**的平台级请求（那些请求不进 [TenantAccessService]，
     * 却需要平台层权限码才能过 `@PreAuthorize`）。
     */
    @Bean
    fun jwtAuthenticationFilter(
        codec: JwtCodec,
        tenantAccess: TenantAccessService,
        platformAccess: PlatformAccessService,
        apiErrorWriter: ApiErrorWriter,
    ): JwtAuthenticationFilter = JwtAuthenticationFilter(
        codec = codec,
        tenantAccess = tenantAccess,
        platformAccess = platformAccess,
        errorWriter = apiErrorWriter,
    )

    /**
     * 安全层的错误写出器（与全局 advice 同一形状）。
     *
     * 单独成 Bean 而不是各处 `new`：401/403 与过滤器里的 403 必须是**同一份实现**，
     * 否则"三种拒绝路径三种形状"的老问题会重新长出来。
     */
    @Bean
    fun apiErrorWriter(messageResolverProvider: ObjectProvider<ApiMessageResolver>): ApiErrorWriter =
        ApiErrorWriter(messageResolver = messageResolverProvider.getIfAvailable { ApiMessageResolver.default() })

    /**
     * 屏蔽 Boot 的默认内存用户（`UserDetailsServiceAutoConfiguration`）。
     *
     * 不做这件事的症状：启动日志出现 `Using generated security password: <uuid>`，
     * 每个实例一个随机口令的"默认账号"真实存在于容器里。本上下文的过滤器链把
     * `formLogin`/`httpBasic` 都关了，因此它**用不上**——但"容器里存在一个可用的默认账号"
     * 是那种平时无害、出事时被当成后门的东西，而且它每次启动都在日志里刷存在感，
     * 会让人误以为系统有内置账号。
     *
     * 这里提供一个**拒绝一切查询**的实现（而不是留空）：语义上明确宣告"本上下文没有
     * 用户名/口令的 UserDetails 流程"，账号只来自 `/api/auth/login` 与 JWT。
     * `@ConditionalOnMissingBean`：将来某个上下文真要用 UserDetails 时，以它的实现为准。
     */
    @Bean
    @ConditionalOnMissingBean(UserDetailsService::class)
    fun identityUserDetailsService(): UserDetailsService = UserDetailsService { username ->
        throw UsernameNotFoundException(
            "本上下文不提供 UserDetails 认证（未启用 formLogin/httpBasic）：账号认证走 /api/auth/login 与 JWT；拒绝查询 $username",
        )
    }

    @Bean
    fun identitySecurityFilterChain(
        http: HttpSecurity,
        jwtAuthenticationFilter: JwtAuthenticationFilter,
        apiErrorWriter: ApiErrorWriter,
        @Value("\${kmpc.api-docs.enabled:false}") apiDocsEnabled: Boolean,
    ): SecurityFilterChain {
        // 文档路径**只在显式打开调试台时**才进放行清单（默认关 ⇒ 匿名访问得到 401）。
        // 这是本上下文唯一"由组合根的开关决定放行"的地方：路径是字面量、不引 springdoc
        // （本模块不允许依赖文档工具，见根构建的依赖禁令），代价是改文档路径要同步改这里，
        // 因此 application.properties 里写明"不要改 springdoc 的路径配置"。
        val permitted = if (apiDocsEnabled) PERMITTED_PATTERNS + API_DOC_PATTERNS else PERMITTED_PATTERNS

        http
            .csrf { it.disable() }
            .httpBasic { it.disable() }
            .formLogin { it.disable() }
            .logout { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .authorizeHttpRequests { authorize ->
                authorize.requestMatchers(*permitted).permitAll()
                authorize.anyRequest().authenticated()
            }
            .exceptionHandling { handling ->
                // 401 与 403 都写**统一返回体**（{code,data,msg}），不再走 Boot 默认的
                // `{timestamp,status,error,path}`。见 ApiErrorWriter 的 KDoc。
                handling.authenticationEntryPoint { request, response, exception ->
                    request.setAttribute(AccessLogAttributes.ERROR_CODE, ErrorCode.UNAUTHENTICATED.code.toString())
                    request.setAttribute(AccessLogAttributes.EXCEPTION_CLASS, exception.javaClass.name)
                    apiErrorWriter.write(request, response, ErrorCode.UNAUTHENTICATED)
                }
                handling.accessDeniedHandler { request, response, exception ->
                    request.setAttribute(AccessLogAttributes.ERROR_CODE, ErrorCode.ACCESS_DENIED.code.toString())
                    request.setAttribute(AccessLogAttributes.EXCEPTION_CLASS, exception.javaClass.name)
                    apiErrorWriter.write(request, response, ErrorCode.ACCESS_DENIED)
                }
            }
            .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter::class.java)

        return http.build()
    }

    private companion object {
        /**
         * 无需认证的路径清单；必须包含 `/error` 防止容器 ERROR 派发被匿名拦成空体 401（见 `ErrorDispatchStatusIT`）。
         * 排查 401 时先检查 15 分钟访问令牌是否过期；详见 `docs/backend/design-notes/identity-access.md`。
         */
        val PERMITTED_PATTERNS = arrayOf(
            "/actuator/health",
            "/actuator/info",
            "/api/auth/login",
            "/api/auth/register",
            "/api/auth/refresh",
            // 租户公开配置（按 X-Tenant-Id 读取，用于域名识别租户后的展示信息、默认语言、风格配置及演示账号）
            "/api/auth/tenant-config",
            // 发验证码是注册流程的第一步，必须匿名可访问（还没有账号，谈不上认证）
            "/api/auth/verification-code",
            "/error",
        )

        /**
         * API 文档路径（OpenAPI 规范 + Swagger UI）。**仅当 `kmpc.api-docs.enabled=true` 时放行。**
         *
         * 放行它们等于"匿名可读全部端点与参数"——这是一份给攻击者的地图，因此默认**关**，
         * 且打开时由组合根打 WARN（见 `ApiDocsConfiguration` 与 RUNBOOK §二）。
         *
         * 路径是字面量而不是读 springdoc 的配置：本模块不允许依赖文档工具（根构建的依赖禁令），
         * 而"为了读一个路径字符串而引一整个 starter"会把文档栈拖进认证上下文。
         */
        val API_DOC_PATTERNS = arrayOf(
            "/v3/api-docs",
            "/v3/api-docs/**",
            "/swagger-ui.html",
            "/swagger-ui/**",
            "/webjars/**",
        )
    }
}
