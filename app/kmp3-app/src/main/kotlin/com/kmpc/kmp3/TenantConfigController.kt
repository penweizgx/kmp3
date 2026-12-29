package com.kmpc.kmp3

import com.kmpc.contracts.response.ApiResponse
import java.sql.ResultSet
import javax.sql.DataSource
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.ObjectMapper

data class DemoAccountResponse(
    val code: String,
    val roleName: String,
    val employeeName: String,
    val phone: String,
    val password: String,
    val scope: String?,
    val description: String?,
)

data class DemoConfigResponse(
    val enabled: Boolean,
    val accounts: List<DemoAccountResponse> = emptyList(),
)

/**
 * 租户公开配置响应（匿名可读，仅面向 `ACTIVE` 租户；未带租户头但开启演示模式时可仅携带 `demo`）。
 *
 * 除基础 `tenantName` 与 `defaultLocale` 外，预留 `welcomeTitle` / `welcomeSubtitle` /
 * `logoUrl` / `branding` 字段，并在命中演示租户时附带 `demo` 信息（是否演示与快捷账号列表）。
 */
data class TenantConfigResponse(
    val tenantId: Long? = null,
    val tenantName: String? = null,
    val defaultLocale: String? = null,
    val welcomeTitle: String? = null,
    val welcomeSubtitle: String? = null,
    val logoUrl: String? = null,
    val branding: Map<String, Any?>? = null,
    val demo: DemoConfigResponse? = null,
)

/**
 * 演示环境装配配置：开启时启动打印 WARN，提醒运维当前实例对外暴露演示入口。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DemoProperties::class)
class DemoConfiguration(
    properties: DemoProperties,
) {
    init {
        if (properties.enabled) {
            val tenantCount = properties.tenants.size
            val totalAccounts = if (tenantCount > 0) {
                properties.tenants.values.sumOf { it.accounts.size }
            } else {
                properties.accounts.size
            }
            log.warn(
                "当前实例已开启演示环境模式（kmpc.demo.enabled=true），共配置 {} 个演示租户 / {} 个快捷演示账号；正式生产环境请务必关闭。",
                tenantCount,
                totalAccounts,
            )
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(DemoConfiguration::class.java)
    }
}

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
 * - 携带有效 `X-Tenant-Id` 且命中 `ACTIVE` 租户：返回租户名称、默认语言、预留风格字段，
 *   若该租户在 `kmpc.demo.tenants` 中配置为演示租户则一并返回 `demo` 字段；
 * - 未携带 `X-Tenant-Id`：若实例开启了演示模式且存在默认演示账号，返回仅含 `demo` 的响应，
 *   否则返回 `200 + { code: 0, data: null }`；
 * - `X-Tenant-Id` 非法或租户不存在/未激活：返回 `200 + { code: 0, data: null }`，不暴露探测信息。
 */
@RestController
@RequestMapping("/api/auth")
class TenantConfigController(
    private val query: TenantConfigQuery,
    private val demoProperties: DemoProperties = DemoProperties(),
) {

    @GetMapping("/tenant-config")
    fun getTenantConfig(
        @RequestHeader(name = TENANT_HEADER, required = false) rawTenantId: String? = null,
        @RequestParam(name = "channel", required = false) channel: String? = null,
    ): ApiResponse<TenantConfigResponse?> {
        val isMobile = channel?.trim().equals(CHANNEL_MOBILE, ignoreCase = true)
        val trimmedHeader = rawTenantId?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmedHeader == null) {
            val defaultDemo = resolveDefaultDemoConfig(isMobile) ?: return ApiResponse.ok(null)
            return ApiResponse.ok(TenantConfigResponse(demo = defaultDemo))
        }

        val tenantId = trimmedHeader.toLongOrNull()?.takeIf { it > 0 }
            ?: return ApiResponse.ok(null)
        val tenantConfig = query.findActiveTenantConfig(tenantId)
            ?: return ApiResponse.ok(null)

        return ApiResponse.ok(
            tenantConfig.copy(
                demo = resolveTenantDemoConfig(tenantId.toString(), isMobile),
            ),
        )
    }

    private fun resolveTenantDemoConfig(tenantKey: String, isMobile: Boolean): DemoConfigResponse? {
        if (!demoProperties.enabled) {
            return null
        }
        val tenantDemo = demoProperties.tenants[tenantKey] ?: return null
        val sourceAccounts = if (isMobile) {
            tenantDemo.mobileAccounts.ifEmpty {
                tenantDemo.accounts.filter { it.code.trim() in MOBILE_FALLBACK_CODES }
            }
        } else {
            tenantDemo.accounts
        }
        return DemoConfigResponse(
            enabled = true,
            accounts = resolveAccounts(sourceAccounts),
        )
    }

    private fun resolveDefaultDemoConfig(isMobile: Boolean): DemoConfigResponse? {
        if (!demoProperties.enabled) {
            return null
        }
        val defaultTenantKey = demoProperties.defaultTenantId.trim().takeIf { it.isNotEmpty() }
        val sourceAccounts = if (defaultTenantKey != null && demoProperties.tenants.containsKey(defaultTenantKey)) {
            val tenantDemo = demoProperties.tenants.getValue(defaultTenantKey)
            if (isMobile) {
                tenantDemo.mobileAccounts.ifEmpty {
                    tenantDemo.accounts.filter { it.code.trim() in MOBILE_FALLBACK_CODES }
                }
            } else {
                tenantDemo.accounts
            }
        } else {
            if (isMobile) {
                demoProperties.mobileAccounts.ifEmpty {
                    demoProperties.accounts.filter { it.code.trim() in MOBILE_FALLBACK_CODES }
                }
            } else {
                demoProperties.accounts
            }
        }
        if (sourceAccounts.isEmpty()) {
            return null
        }
        return DemoConfigResponse(
            enabled = true,
            accounts = resolveAccounts(sourceAccounts),
        )
    }

    private fun resolveAccounts(source: List<DemoProperties.DemoAccountProperties>): List<DemoAccountResponse> =
        source.mapNotNull { item ->
            val phone = item.phone.trim()
            val password = item.password.ifBlank { demoProperties.defaultPassword }
            if (phone.isBlank() || password.isBlank()) {
                return@mapNotNull null
            }
            DemoAccountResponse(
                code = item.code.trim().ifBlank { phone },
                roleName = item.roleName.trim().ifBlank { item.code.trim().ifBlank { phone } },
                employeeName = item.employeeName.trim(),
                phone = phone,
                password = password,
                scope = item.scope.trim().ifBlank { null },
                description = item.description.trim().ifBlank { null },
            )
        }

    private companion object {
        const val TENANT_HEADER = "X-Tenant-Id"
        const val CHANNEL_MOBILE = "mobile"
        val MOBILE_FALLBACK_CODES = setOf("campus-admin", "teacher-head", "teacher", "parent", "dual-identity")
    }
}
