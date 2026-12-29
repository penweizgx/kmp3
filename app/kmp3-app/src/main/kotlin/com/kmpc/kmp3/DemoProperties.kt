package com.kmpc.kmp3

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * 演示环境配置（前缀 `kmpc.demo`）。
 *
 * 默认 `enabled = false`（正式生产环境安全兜底：关闭时不返回任何演示账号）。
 * 开启演示环境可通过 `spring.profiles.active=demo` 加载内置 `application-demo.yml`，
 * 或通过外部 YAML / 环境变量覆盖。
 *
 * 登录页演示标识、标题、提示文案均由前端本地化管理，后端仅维护演示开关与各租户快捷账号。
 */
@ConfigurationProperties(prefix = "kmpc.demo")
class DemoProperties {

    /** 是否开启演示环境模式（默认关闭）。 */
    var enabled: Boolean = false

    /** 演示账号统一默认口令（单个账号未单独配置 `password` 时回退使用）。 */
    var defaultPassword: String = ""

    /** 未携带 `X-Tenant-Id` 时默认回退的演示租户编号（例如 `1000003`）。 */
    var defaultTenantId: String = ""

    /**
     * 按租户编号维护的演示账号配置（键为数字租户 ID，如 `"1000001"` / `"1000002"` / `"1000003"`）。
     * 携带 `X-Tenant-Id` 请求时仅命中此处声明的租户才视为演示租户。
     */
    var tenants: MutableMap<String, TenantDemoProperties> = linkedMapOf()

    /** 兼容单租户简化配置的顶层账号列表（仅当 `tenants` 未命中且无租户头时回退使用）。 */
    var accounts: MutableList<DemoAccountProperties> = mutableListOf()

    /** 兼容单租户简化配置的移动端演示账号列表（`channel=mobile` 时优先使用）。 */
    var mobileAccounts: MutableList<DemoAccountProperties> = mutableListOf()

    class TenantDemoProperties {
        /** 该演示租户的快捷演示账号列表（管理台默认读取）。 */
        var accounts: MutableList<DemoAccountProperties> = mutableListOf()

        /** 该演示租户的移动端体验账号列表（含家长、老师、校区管理员；`channel=mobile` 时优先读取）。 */
        var mobileAccounts: MutableList<DemoAccountProperties> = mutableListOf()
    }

    class DemoAccountProperties {
        /** 角色码/唯一标识（如 `tenant-admin`）。 */
        var code: String = ""

        /** 岗位角色显示名（如 `租户管理员`）。 */
        var roleName: String = ""

        /** 员工姓名（如 `系统管理员`）。 */
        var employeeName: String = ""

        /** 登录手机号。 */
        var phone: String = ""

        /** 单独口令；留空时回退到 `kmpc.demo.default-password`。 */
        var password: String = ""

        /** 所属范围/校区标签（如 `总部`、`启智示范园`）。 */
        var scope: String = ""

        /** 角色简短说明（可选）。 */
        var description: String = ""
    }
}
