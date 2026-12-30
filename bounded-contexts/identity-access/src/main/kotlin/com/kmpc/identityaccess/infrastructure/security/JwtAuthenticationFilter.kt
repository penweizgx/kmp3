package com.kmpc.identityaccess.infrastructure.security

import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.security.AccessLogAttributes
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.identityaccess.application.auth.TenantAccess
import com.kmpc.identityaccess.application.auth.TenantAccessDeniedException
import com.kmpc.identityaccess.application.auth.TenantAccessService
import com.kmpc.identityaccess.application.platform.PlatformAccessService
import com.kmpc.identityaccess.application.port.InvalidTokenException
import com.kmpc.identityaccess.application.port.JwtClaims
import com.kmpc.identityaccess.application.port.JwtCodec
import com.kmpc.identityaccess.application.port.TokenType
import com.kmpc.platform.persistence.tenant.TenantContext
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource
import org.springframework.web.filter.OncePerRequestFilter

/**
 * 访问令牌过滤器（`X-Tenant-Id` 唯一合法入口）：验签后查一次平台身份，带租户头时经 [TenantAccessService] 准入。
 * 请求结束还原进入前的租户上下文；不查吊销集，无令牌或非法令牌不触碰上下文。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
class JwtAuthenticationFilter(
    private val codec: JwtCodec,
    private val tenantAccess: TenantAccessService,
    /**
     * 平台管理员身份的解析入口（2026-10-04）。
     *
     * 放在过滤器里判、并把结论**传给** [TenantAccessService]，而不是让那个服务自己去查：
     * 1. 无租户头的平台级请求（`GET /api/tenants`、`POST /api/onboarding`）也要有平台身份，
     *    而那些请求根本不进 `TenantAccessService`；
     * 2. 一个请求只查一次 `p_platform_operator`（唯一键点查），不重复。
     */
    private val platformAccess: PlatformAccessService,
    /**
     * 拒绝响应体的序列化器。
     *
     * 刻意**自带一个默认实现**而不是从容器注入：拒绝路径只序列化一个固定的
     * `Map<String, String>`（没有 Kotlin data class、不需要任何自定义模块），
     * 而"过滤器依赖容器的某个 ObjectMapper Bean"会让过滤器的可用性取决于
     * 装配顺序与模块是否注册——拒绝路径是安全路径，越简单越好。
     */
    private val errorWriter: ApiErrorWriter = ApiErrorWriter(),
) : OncePerRequestFilter() {

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val claims = resolveClaims(request)
        if (claims == null) {
            // 没有（或没有合法的）本上下文令牌 = 不是本上下文负责的身份。
            // 此时**完全不碰**租户上下文：它可能属于别的机制（内部调用、模块内调试过滤器）。
            // 授权由过滤器链后段裁决（需要认证的端点会得到 401）。
            filterChain.doFilter(request, response)
            return
        }

        // 令牌主体是账号 id（十进制）。本上下文签发的令牌一定是数字；解析不出来说明这枚令牌
        // 不是按我们的口径签的（旧格式/别的签发方），按"不是本上下文负责的身份"处理：
        // 不建立身份、不碰租户上下文，交给链后段裁决（需要认证的端点会得到 401）。
        val accountId = claims.subject.toLongOrNull()
        if (accountId == null) {
            filterChain.doFilter(request, response)
            return
        }

        // 平台身份：**每个已认证请求一次**唯一键点查（刻意不缓存，撤销必须立刻生效；
        // 这是系统里权限最大的身份，不能让它躲在 15 分钟的令牌窗口后面）。
        val platformAdmin = platformAccess.isOperator(accountId)
        request.setAttribute(AccessLogAttributes.ACCOUNT_ID, accountId)
        request.setAttribute(AccessLogAttributes.PLATFORM_ADMIN, platformAdmin)

        val rawTenantId = request.getHeader(TENANT_HEADER)?.trim()?.takeIf { it.isNotEmpty() }
        if (rawTenantId == null) {
            runWithoutTenantContext {
                withAuthentication(principal(claims, accountId, access = null, platformAdmin = platformAdmin)) {
                    filterChain.doFilter(request, response)
                }
            }
            return
        }

        // 租户 id 是 `bigint` 主键：非数字、`0`、负数都不可能命中任何租户，直接 403。
        // 刻意**不**宽容解析成 0 再往下走——那会让"请求头写错了"表现成"没有权限"；
        // 也不能放过 `0`/负数：`TenantContext.runWith` 会拒绝它们，放进去只会变成 500。
        val tenantId = rawTenantId.toLongOrNull()?.takeIf { it > 0 }
        if (tenantId == null) {
            rejectTenantAccess(
                request,
                response,
                TenantAccessDeniedException("$TENANT_HEADER 必须是正数租户编号，实际为「$rawTenantId」"),
            )
            return
        }

        // 租户范围请求：准入判定失败时**不建立上下文**、不进业务代码，直接 403。
        val access = try {
            tenantAccess.authorize(accountId, tenantId, platformAdmin)
        } catch (denied: TenantAccessDeniedException) {
            rejectTenantAccess(request, response, denied)
            return
        }

        request.setAttribute(AccessLogAttributes.RESOLVED_TENANT_ID, access.tenantId)
        access.employeeId?.let { request.setAttribute(AccessLogAttributes.EMPLOYEE_ID, it) }
        access.employeeName?.let { request.setAttribute(AccessLogAttributes.EMPLOYEE_NAME, it) }

        TenantContext.runWith(access.tenantId) {
            withAuthentication(principal(claims, accountId, access, platformAdmin)) {
                filterChain.doFilter(request, response)
            }
        }
    }

    /** 建立 Spring Security 身份（权限码来自本次请求的准入判定），执行完清理。 */
    private fun <T> withAuthentication(principal: AccountPrincipal, block: () -> T): T {
        val authentication = UsernamePasswordAuthenticationToken(
            principal,
            null,
            principal.authorities.map { SimpleGrantedAuthority(it) },
        )
        val previous = SecurityContextHolder.getContext().authentication
        SecurityContextHolder.getContext().authentication = authentication
        return try {
            block()
        } finally {
            // 线程池复用线程：残留的身份会让下一个请求带上上一个请求的主体。
            SecurityContextHolder.getContext().authentication = previous
        }
    }

    /**
     * 以"没有租户"执行请求，并保证线程在退出时回到进入前的状态。
     *
     * **必须显式清掉继承来的租户上下文**：否则"已认证的 A 账号 + 外层建立的 B 租户上下文"
     * 就构成跨租户读写——这是本项目最严重的故障类型，宁可让请求以"缺少租户上下文"
     * 快速失败（`t_` 表读写在缺上下文时抛 `TenantContextMissingException`）。
     * 退出时**还原**而不是简单 `clear()`：外层过滤器可能持有自己的上下文。
     */
    private fun <T> runWithoutTenantContext(block: () -> T): T {
        val inherited = TenantContext.current()
        return try {
            TenantContext.clear()
            block()
        } finally {
            TenantContext.clear()
            if (inherited != null) TenantContext.set(inherited)
        }
    }

    /**
     * 解析访问令牌；任何非法情况都返回 null（= 当作匿名请求）。
     *
     * 这里**不抛异常**：`Authorization` 头写错格式、令牌过期、令牌是刷新令牌，
     * 都属于"这个请求没有有效身份"，最终由授权规则统一给 401——比在过滤器里抛
     * 一个语义不清的异常更容易预期（也让登录端点能忽略客户端带来的陈旧令牌）。
     */
    private fun resolveClaims(request: HttpServletRequest): JwtClaims? {
        val header = request.getHeader(HttpHeaders.AUTHORIZATION) ?: return null
        if (!header.startsWith(BEARER_PREFIX, ignoreCase = true)) return null
        val token = header.substring(BEARER_PREFIX.length).trim()
        if (token.isEmpty()) return null

        return try {
            codec.verify(token, TokenType.ACCESS)
        } catch (exception: InvalidTokenException) {
            null
        }
    }

    /**
     * 组装本次请求的身份投影。
     *
     * ## 权限码的两条来源（[platformAdmin] 决定走哪条）
     *
     * - **带租户头**：`access.authorities`（员工角色展开，或平台管理员的租户层全量）；
     * - **不带租户头**：普通账号是**空集**（账号级端点靠 `isAuthenticated` 而不是权限码，
     *   见 `/api/identity/me` 的 KDoc），平台管理员则是**平台层全集**——
     *   否则 `@PreAuthorize("hasAuthority('platform:…')")` 会把平台管理员挡在自己的平台端点外面
     *   （那些端点天然没有租户头：开租户时那个租户还不存在）。
     */
    private fun principal(
        claims: JwtClaims,
        accountId: Long,
        access: TenantAccess?,
        platformAdmin: Boolean,
    ): AccountPrincipal =
        AccountPrincipal(
            accountId = accountId,
            tenantId = access?.tenantId,
            employeeId = access?.employeeId,
            employeeName = access?.employeeName,
            authorities = access?.authorities
                ?: if (platformAdmin) platformAccess.platformScopeAuthorities() else emptySet(),
            tokenId = claims.jwtId,
            platformAdmin = platformAdmin,
            templatePermissions = access?.templatePermissions,
            phone = access?.phone,
            identities = access?.identities.orEmpty(),
        )

    /**
     * 拒绝租户范围请求（403 + 与全局返回体一致的结构，见 [ApiErrorWriter]）。
     *
     * 用 **403 而不是 401**：身份是有效的（令牌没问题），拒绝的是"进入这个租户"，
     * 401 会让客户端去重新登录——而重新登录解决不了"你在本租户没有员工关系"。
     *
     * 响应体刻意不区分"租户不存在/已停用"与"你没有员工关系"：区分开就等于提供了一个
     * 枚举租户 id 的接口（本项目其他地方的登录报错也遵循同一口径）。原因写进服务端日志。
     */
    private fun rejectTenantAccess(
        request: HttpServletRequest,
        response: HttpServletResponse,
        denied: TenantAccessDeniedException,
    ) {
        logger.warn("拒绝租户范围请求（${denied.javaClass.simpleName}）：${denied.message.orEmpty()}")
        request.setAttribute(AccessLogAttributes.ERROR_CODE, ErrorCode.TENANT_ACCESS_DENIED.code.toString())
        request.setAttribute(AccessLogAttributes.EXCEPTION_CLASS, denied.javaClass.name)
        errorWriter.write(request, response, ErrorCode.TENANT_ACCESS_DENIED)
    }

    private companion object {
        const val BEARER_PREFIX = "Bearer "

        /**
         * 工作空间请求头名。
         *
         * 刻意带 `X-` 前缀并写进文档，避免被误当作认证头。**它不是可信来源**：
         * 它的每一个取值都要先过 [TenantAccessService] 的准入判定（见类 KDoc）。
         */
        const val TENANT_HEADER = "X-Tenant-Id"
    }
}
