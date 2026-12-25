package com.kmpc.identityaccess.infrastructure.autoconfigure

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * identity-access 的配置项（前缀 `kmpc.identity`）。
 *
 * **刻意不含任何默认密钥**：`jwt.secret` 默认为空字符串，为空时 [com.kmpc.identityaccess.infrastructure.security.Hs256JwtCodec]
 * 构造即失败（= 应用启动失败）。绝不自动生成临时密钥——那会让"重启后全部令牌静默失效"变成默认行为，
 * 多实例部署下更是各实例密钥不同、互相拒绝对方的令牌。
 */
@ConfigurationProperties(prefix = "kmpc.identity")
class IdentityProperties {

    /**
     * 雪花 id 的节点号（`kmpc.identity.node-id`，0~1023）。
     *
     * **多实例必须各不相同**，否则同一毫秒内可能撞号（见 `SnowflakeIdGenerator` 的 KDoc）。
     * 本上下文只用它生成账号/角色 id；租户 id 的节点号属 platform-tenant（前缀 `kmpc.tenant.*`）。
     */
    var nodeId: Long = 1

    /** 令牌相关配置。 */
    val jwt = Jwt()

    /** 吊销集相关配置。 */
    val revocation = Revocation()

    /** 短信验证码通道配置。 */
    val verification = Verification()

    /** 通知（短信）通道配置。 */
    val notification = Notification()

    /** 存量角色迁移（MC1）的一次性运维 runner 配置（2026-10-04，S3）。 */
    val roleTemplateMigration = RoleTemplateMigration()

    /** `kmpc.identity.jwt.*`。 */
    class Jwt {

        /** HS256 密钥（`kmpc.identity.jwt.secret`）；**空值即启动失败**，至少 32 字节。 */
        var secret: String = ""

        /** 访问令牌有效期（AD-6：15 分钟）。 */
        var accessTtl: Duration = Duration.ofMinutes(15)

        /**
         * 刷新令牌有效期。
         *
         * AD-6 未规定该值，取 14 天（同期主流做法；配合"每次刷新即轮换"，泄漏窗口远小于该值）。
         * 这是**产品决策的默认值**，需要调整时改配置即可，不必改代码。
         */
        var refreshTtl: Duration = Duration.ofDays(14)
    }

    /** `kmpc.identity.revocation.*`。 */
    class Revocation {

        /**
         * 吊销集实现（`kmpc.identity.revocation.store=in-memory|redis`）。
         *
         * 默认 `in-memory` 是为了"引入依赖即可本地跑起来"；**多实例部署必须改为 `redis`**
         * （见 `InMemoryTokenRevocationStore` 的语义差距说明与启动 WARN 日志）。
         */
        var store: RevocationStore = RevocationStore.IN_MEMORY

        /** Redis 连接配置（仅 `store=redis` 时使用）。 */
        val redis = Redis()

        /** `kmpc.identity.revocation.redis.*`。 */
        class Redis {

            /** Redis URI。 */
            var uri: String = "redis://127.0.0.1:6379"

            /** 吊销集键前缀（多环境共用同一 Redis 时用来隔离）。 */
            var keyPrefix: String = "kmpc:identity:revoked:"
        }
    }

    /**
     * `kmpc.identity.verification.*`。
     *
     * ## 为什么默认是 `DISABLED` 而不是"随便放行"
     *
     * 真实短信通道需要运营商凭据，本仓库不提供。此时只有两种默认：
     * 拒绝一切（注册暂时不可用，但没有任何认证路径被放宽）或放过一切
     * （"任意验证码都通过"= 任何人在生产上都能用任意手机号注册账号）。
     * 这里选前者，并把"本地怎么打开注册"写进启动 WARN 与 RUNBOOK。
     */
    class Verification {

        /**
         * 通道形态（`kmpc.identity.verification.mode=disabled|mock`）。
         *
         * `mock` 是**本地调试**通道：接受 [universalCode]，启动打印 WARN。**生产禁止开启**。
         */
        var mode: VerificationMode = VerificationMode.DISABLED

        /**
         * 调试通道接受的通用码（`kmpc.identity.verification.universal-code`，默认 `000000`）。
         *
         * 刻意是"一个配置的固定码"而不是"任意码都通过"：固定码能被日志、能被文档、
         * 能被运维一眼看出来；"任意码"则是一个静默的认证后门。
         */
        var universalCode: String = "000000"
    }

    /** 验证码通道形态。 */
    enum class VerificationMode {
        /** 未配置真实通道（注册返回 503 并说明缺什么配置）。 */
        DISABLED,

        /** 本地调试通道（接受通用码；生产禁止开启）。 */
        MOCK,
    }

    /**
     * `kmpc.identity.notification.*`（2026-09-22 新增）。
     *
     * ## 为什么与 [Verification] 分开而不是共用一个 mode
     *
     * 两者的失败纪律**恰好相反**（见 `NotificationPort` 的 KDoc 对照表）：
     * 验证码是安全边界（未配置即 fail-closed），通知是副作用（未配置只记 WARN）。
     * 共用一个开关会出现"为了本地能注册而打开 mock，结果把通知也一起放开了"，
     * 或反过来"为了发通知打开 mock，结果验证码变成通用码"——两种都是安全事故。
     */
    class Notification {

        /**
         * 通道形态（`kmpc.identity.notification.mode=disabled|mock`）。
         *
         * `mock` 是**本地调试**通道：只把内容打进日志（含明文初始口令），**生产禁止开启**。
         */
        var mode: NotificationMode = NotificationMode.DISABLED
    }

    /** 通知通道形态。 */
    enum class NotificationMode {
        /** 未配置真实通道（只记 WARN，业务继续，`notified = false`）。 */
        DISABLED,

        /** 本地调试通道（写日志、不真实发送；生产禁止开启）。 */
        MOCK,
    }

    /** 吊销集实现选择。 */
    enum class RevocationStore {
        /** 进程内（单实例可用；多实例/重启后丢失，见实现 KDoc）。 */
        IN_MEMORY,

        /** Redis（多实例部署的唯一正确选择）。 */
        REDIS,
    }

    /**
     * `kmpc.identity.role-template-migration.*`：MC1 存量角色迁移的一次性运维通道。
     * `tenants` 默认空串（Runner 不注册），`dryRun` 默认 `true`（防误改生产库）。
     * 详见 `docs/backend/design-notes/identity-access.md` 与 `docs/backend/RUNBOOK.md`。
     */
    class RoleTemplateMigration {

        /**
         * 要迁移的租户（`kmpc.identity.role-template-migration.tenants`）：
         * `all` 或逗号分隔的 7 位租户 id（例如 `1000009,1000010`）。
         *
         * 默认空串 ⇒ **不执行任何迁移**（runner 不注册）。
         */
        var tenants: String = ""

        /**
         * 只报告不写库（`kmpc.identity.role-template-migration.dry-run`，**默认 `true`**）。
         */
        var dryRun: Boolean = true
    }
}

