package com.kmpc.kmp3

import com.kmpc.contracts.response.ApiResponse
import java.sql.ResultSet
import javax.sql.DataSource
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.ObjectMapper

/**
 * 租户公开配置响应（匿名可读，仅面向 `ACTIVE` 租户）。
 *
 * 除基础 `tenantName` 与 `defaultLocale` 外，预留 `welcomeTitle` / `welcomeSubtitle` /
 * `logoUrl` / `branding` 字段，便于后续按租户定制登录页及全局风格。
 */
data class TenantConfigResponse(
    val tenantId: Long,
    val tenantName: String,
    val defaultLocale: String? = null,
    val welcomeTitle: String? = null,
    val welcomeSubtitle: String? = null,
    val logoUrl: String? = null,
    val branding: Map<String, Any?>? = null,
)

/**
 * 租户公开配置查询端口（便于单测替换与隔离数据源细节）。
 */
fun interface TenantConfigQuery {
    fun findActiveTenantConfig(tenantId: Long): TenantConfigResponse?
}

/**
 * 基于平台库 `p_tenant` + `p_tenant_config` 的公开配置查询实现。
 *
 * 仅返回 `status = 'ACTIVE'` 且未逻辑删除的租户；若旧库尚未执行 `V003__tenant_config.sql`，
 * 自动降级为仅读取 `p_tenant.name`，不阻断登录页加载。
 */
@Service
class JdbcTenantConfigQuery(
    @Qualifier("platformDataSource") dataSource: DataSource,
    private val objectMapper: ObjectMapper,
) : TenantConfigQuery {

    private val jdbcTemplate = JdbcTemplate(dataSource)

    override fun findActiveTenantConfig(tenantId: Long): TenantConfigResponse? {
        return try {
            jdbcTemplate.query(FULL_SQL, ::mapFullRow, tenantId).firstOrNull()
        } catch (ex: DataAccessException) {
            log.debug("读取 p_tenant_config 失败，降级仅查 p_tenant（tenantId={}）: {}", tenantId, ex.message)
            jdbcTemplate.query(FALLBACK_SQL, ::mapFallbackRow, tenantId).firstOrNull()
        }
    }

    private fun mapFullRow(rs: ResultSet, rowNum: Int): TenantConfigResponse {
        val baseName = rs.getString("tenant_name").trim()
        val displayName = rs.getString("display_name")?.trim()?.takeIf { it.isNotEmpty() }
        val brandingJson = rs.getString("branding_json")?.trim()?.takeIf { it.isNotEmpty() }
        val branding = brandingJson?.let { parseBranding(it) }
        return TenantConfigResponse(
            tenantId = rs.getLong("id"),
            tenantName = displayName ?: baseName,
            defaultLocale = rs.getString("default_locale")?.trim()?.takeIf { it.isNotEmpty() },
            welcomeTitle = rs.getString("welcome_title")?.trim()?.takeIf { it.isNotEmpty() },
            welcomeSubtitle = rs.getString("welcome_subtitle")?.trim()?.takeIf { it.isNotEmpty() },
            logoUrl = rs.getString("logo_url")?.trim()?.takeIf { it.isNotEmpty() },
            branding = branding,
        )
    }

    private fun mapFallbackRow(rs: ResultSet, rowNum: Int): TenantConfigResponse =
        TenantConfigResponse(
            tenantId = rs.getLong("id"),
            tenantName = rs.getString("tenant_name").trim(),
        )

    private fun parseBranding(raw: String): Map<String, Any?>? =
        try {
            objectMapper.readValue(raw, BRANDING_TYPE)
        } catch (ex: Exception) {
            log.warn("忽略非法租户 branding_json 配置: {}", ex.message)
            null
        }

    private companion object {
        val log = LoggerFactory.getLogger(JdbcTenantConfigQuery::class.java)
        val BRANDING_TYPE = object : TypeReference<Map<String, Any?>>() {}

        const val FULL_SQL = """
            SELECT t.id,
                   t.name AS tenant_name,
                   c.display_name,
                   c.default_locale,
                   c.welcome_title,
                   c.welcome_subtitle,
                   c.logo_url,
                   c.branding_json
            FROM p_tenant t
            LEFT JOIN p_tenant_config c
              ON c.tenant_id = t.id AND c.opt_deleted = 0
            WHERE t.id = ?
              AND t.status = 'ACTIVE'
              AND t.opt_deleted = 0
            LIMIT 1
        """

        const val FALLBACK_SQL = """
            SELECT t.id, t.name AS tenant_name
            FROM p_tenant t
            WHERE t.id = ?
              AND t.status = 'ACTIVE'
              AND t.opt_deleted = 0
            LIMIT 1
        """
    }
}

/**
 * 租户公开配置端点（无需认证，按 `X-Tenant-Id` 请求头识别目标租户）。
 *
 * - 请求头缺失、格式非法、租户不存在或未激活时，统一返回 `200 + { code: 0, data: null }`，
 *   让登录页按默认态渲染且不产生前端报错或探测噪音。
 */
@RestController
@RequestMapping("/api/auth")
class TenantConfigController(
    private val query: TenantConfigQuery,
) {

    @GetMapping("/tenant-config")
    fun getTenantConfig(
        @RequestHeader(name = TENANT_HEADER, required = false) rawTenantId: String?,
    ): ApiResponse<TenantConfigResponse?> {
        val tenantId = rawTenantId?.trim()?.toLongOrNull()?.takeIf { it > 0 }
            ?: return ApiResponse.ok(null)
        return ApiResponse.ok(query.findActiveTenantConfig(tenantId))
    }

    private companion object {
        const val TENANT_HEADER = "X-Tenant-Id"
    }
}
