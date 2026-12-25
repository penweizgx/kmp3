package com.kmpc.kmp3

import com.kmpc.contracts.response.ApiResponse
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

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
    val badge: String? = null,
    val title: String? = null,
    val notice: String? = null,
    val tenantName: String? = null,
    val accounts: List<DemoAccountResponse> = emptyList(),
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
            log.warn(
                "当前实例已开启演示环境模式（kmpc.demo.enabled=true），共配置 {} 个快捷演示账号；正式生产环境请务必关闭。",
                properties.accounts.size,
            )
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(DemoConfiguration::class.java)
    }
}

/**
 * 演示环境公开配置端点（无需认证、平台级、不带 `X-Tenant-Id`）。
 *
 * 关闭时仅返回 `enabled = false` 与空账号列表，不暴露任何配置细节。
 */
@RestController
@RequestMapping("/api/auth")
class DemoConfigController(
    private val properties: DemoProperties,
) {

    @GetMapping("/demo-config")
    fun getDemoConfig(): ApiResponse<DemoConfigResponse> {
        if (!properties.enabled) {
            return ApiResponse.ok(DemoConfigResponse(enabled = false))
        }

        val resolvedAccounts = properties.accounts.mapNotNull { item ->
            val phone = item.phone.trim()
            val password = item.password.ifBlank { properties.defaultPassword }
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

        return ApiResponse.ok(
            DemoConfigResponse(
                enabled = true,
                badge = properties.badge.trim().ifBlank { null },
                title = properties.title.trim().ifBlank { null },
                notice = properties.notice.trim().ifBlank { null },
                tenantName = properties.tenantName.trim().ifBlank { null },
                accounts = resolvedAccounts,
            ),
        )
    }
}
