package com.kmpc.kmp3

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * 演示环境配置（前缀 `kmpc.demo`）。
 *
 * 默认 `enabled = false`（正式生产环境安全兜底：关闭时不返回任何演示文案或示例账号）。
 * 开启演示环境可通过 `spring.profiles.active=demo` 加载内置 `application-demo.yml`，
 * 或通过外部 YAML / 环境变量覆盖。
 */
@ConfigurationProperties(prefix = "kmpc.demo")
class DemoProperties {

    /** 是否开启演示环境模式（默认关闭）。 */
    var enabled: Boolean = false

    /** 登录页演示环境徽标文案。 */
    var badge: String = "演示环境"

    /** 登录页演示环境提示标题。 */
    var title: String = "当前为在线演示环境"

    /** 登录页演示环境警告信息。 */
    var notice: String = "本环境仅供功能体验，演示数据可能定期重置，请勿录入真实个人信息或敏感业务数据。"

    /** 演示租户名称（仅展示用）。 */
    var tenantName: String = ""

    /** 演示账号统一默认口令（单个账号未单独配置 `password` 时回退使用）。 */
    var defaultPassword: String = ""

    /** 登录页展示的快捷演示账号列表。 */
    var accounts: MutableList<DemoAccountProperties> = mutableListOf()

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

        /** 所属范围/校区标签（如 `总部`、`启智示范校区`）。 */
        var scope: String = ""

        /** 角色简短说明（可选）。 */
        var description: String = ""
    }
}
