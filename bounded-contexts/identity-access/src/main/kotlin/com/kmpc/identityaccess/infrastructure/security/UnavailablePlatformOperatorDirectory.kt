package com.kmpc.identityaccess.infrastructure.security

import com.kmpc.contracts.port.PlatformOperatorDirectoryPort
import org.slf4j.LoggerFactory

/**
 * `PlatformOperatorDirectoryPort` 的 fail-closed 兜底实现（仅在真实适配器缺位时生效）。
 * 恒返回 `null`/`false` 使总控端点一律 403，构造期打 WARN 提示替代路径而不阻断启动。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
class UnavailablePlatformOperatorDirectory : PlatformOperatorDirectoryPort {

    private val log = LoggerFactory.getLogger(javaClass)

    init {
        log.warn(
            "identity-access 未接入平台身份目录（真实实现 PlatformOperatorDirectoryAdapter 缺位）；" +
                "本兜底生效期间全部**总控侧端点**对任何账号一律 403（fail-closed、刻意如此）。" +
                "通常是装配问题（p_platform_operator 的数据源/仓储没接上），先查装配；" +
                "若只是要执行存量角色迁移（MC1），可走配置驱动的一次性 runner：" +
                "kmpc.identity.role-template-migration.tenants=<租户 id 或 all>（默认 dry-run），" +
                "见 docs/RUNBOOK.md §二 的「存量角色迁移到模板引用」一节。",
        )
    }

    override fun operatorIdOf(accountId: Long): Long? = null

    override fun hasPlatformRole(operatorId: Long, roleCode: String): Boolean = false
}
