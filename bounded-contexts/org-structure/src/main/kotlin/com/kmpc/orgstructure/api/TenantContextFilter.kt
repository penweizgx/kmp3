package com.kmpc.orgstructure.api

import com.kmpc.orgstructure.domain.port.TenantContextScope
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.filter.OncePerRequestFilter

/**
 * 调试用 `X-Tenant-Id` 请求头过滤器（不做校验，**默认关闭、生产禁止开启**）。
 * 正式租户上下文仅由 `identity` 的 `JwtAuthenticationFilter` 经准入校验后建立；缺失时放行由下游快速失败。
 * 详见 `docs/backend/design-notes/org-structure.md#tenantcontextfilterkt`。
 */
open class TenantContextFilter(
    private val tenantContext: TenantContextScope,
) : OncePerRequestFilter() {

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        // 租户 id 是 `bigint` 主键：解析不出来的请求头直接当"没带"处理（本过滤器是模块内调试用，
        // 且它读的是**未经校验**的请求头——见类 KDoc 的越权路径；生产入口是 identity 的过滤器）。
        // 非正数（`0`/负数）同样当"没带"：`runWith` 会拒绝它们，放进去只会变成 500
        val tenantId = request.getHeader(TENANT_HEADER)?.trim()?.toLongOrNull()?.takeIf { it > 0 }
        if (tenantId == null) {
            filterChain.doFilter(request, response)
            return
        }

        tenantContext.runWith(tenantId) { filterChain.doFilter(request, response) }
    }

    companion object {
        /**
         * 请求头名。
         *
         * 刻意带 `X-` 前缀并写进文档，避免被误当作认证头。**它不是一个可信来源**：
         * 见类 KDoc 的越权路径。
         */
        const val TENANT_HEADER = "X-Tenant-Id"
    }
}
