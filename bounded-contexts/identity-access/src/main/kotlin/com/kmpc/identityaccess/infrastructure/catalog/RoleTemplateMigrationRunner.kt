package com.kmpc.identityaccess.infrastructure.catalog

import com.kmpc.identityaccess.application.role.MigrateTenantRolesToTemplatesCmd
import com.kmpc.identityaccess.application.role.MigrateTenantRolesToTemplatesHandler
import com.kmpc.identityaccess.application.role.SkippedRoleRecord
import com.kmpc.identityaccess.application.role.TenantRoleMigrationReport
import com.kmpc.identityaccess.domain.role.RoleMigrationSkipReason
import com.kmpc.identityaccess.domain.role.RoleResourceOrigin
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.core.Ordered
import javax.sql.DataSource

/**
 * 存量角色迁移（MC1）的配置驱动一次性 `ApplicationRunner`。
 * 未配置 `tenants` 时不注册 Bean，`dry-run` 默认 `true`，逐租户独立事务且单租户失败不中断。
 * 详见 `docs/backend/design-notes/identity-access.md` 与 `docs/backend/RUNBOOK.md`。
 */
class RoleTemplateMigrationRunner(
    private val migrate: MigrateTenantRolesToTemplatesHandler,
    private val dataSource: DataSource,
    /** `kmpc.identity.role-template-migration.tenants`：`all` 或逗号分隔的租户 id。 */
    private val tenantSpec: String,
    /** `kmpc.identity.role-template-migration.dry-run`（默认 `true`：只报告不写库）。 */
    private val dryRun: Boolean,
    private val registeredTenantIds: (() -> List<Long>)? = null,
) : ApplicationRunner, Ordered {

    override fun getOrder(): Int = IdentityStartupOrder.ROLE_MIGRATION

    private val log = LoggerFactory.getLogger(javaClass)

    override fun run(args: ApplicationArguments) {
        if (tenantSpec.isBlank()) {
            log.warn(
                "存量角色迁移未执行：kmpc.identity.role-template-migration.tenants 为空。" +
                    "把 tenants 配置删掉即可完全关闭本 runner（未配置时它不会注册）。",
            )
            return
        }

        val tenantIds = try {
            resolveTenantIds(tenantSpec)
        } catch (exception: IllegalArgumentException) {
            log.error(
                "存量角色迁移未执行：tenants 配置无法解析（{}）：{}。" +
                    "合法取值：`all` 或逗号分隔的租户 id（如 1000009,1000010）。",
                tenantSpec,
                exception.message,
            )
            return
        }

        if (tenantIds.isEmpty()) {
            log.warn("存量角色迁移未执行：tenants={} 没有解析出任何租户（没有 t_role_<租户 id> 分表？）", tenantSpec)
            return
        }

        log.warn(
            "存量角色迁移开始：tenants={}（解析为 {} 个租户：{}）dryRun={}。" +
                "迁移只改变**权限的来源**，不改变权限本身——判定为引用态的角色此后跟随模板，" +
                "判定为定制态的角色权限逐字不变；本地码一律保留（回滚依据，见 docs/RUNBOOK.md）。",
            tenantSpec,
            tenantIds.size,
            tenantIds,
            dryRun,
        )

        val reports = mutableListOf<TenantRoleMigrationReport>()
        val failures = mutableListOf<String>()
        tenantIds.forEach { tenantId ->
            try {
                reports += migrate.handle(MigrateTenantRolesToTemplatesCmd(tenantId = tenantId, dryRun = dryRun))
            } catch (exception: Exception) {
                // 单租户失败不中断整批（见类 KDoc 第 3 条）：分表缺失是最常见的原因
                failures += "租户 $tenantId：${exception.message}"
                log.error("租户 {} 的存量角色迁移失败（继续下一个租户）：{}", tenantId, exception.message, exception)
            }
        }

        reports.forEach { printReport(it) }

        val totalReferenced = reports.sumOf { it.referencedCount }
        val totalCustomized = reports.sumOf { it.customizedCount }
        val totalUnchanged = reports.sumOf { it.unchanged.size }
        val totalSkipped = reports.sumOf { it.skipped.size }
        if (dryRun) {
            log.warn(
                "存量角色迁移[dry-run]结束：租户 {} 个（失败 {} 个）⇒ 引用态 {} / 定制态 {} / " +
                    "无需改动 {} / 跳过 {}。**本次没有写库、没有发事件**。" +
                    "确认无误后加 --kmpc.identity.role-template-migration.dry-run=false 真跑。",
                reports.size,
                failures.size,
                totalReferenced,
                totalCustomized,
                totalUnchanged,
                totalSkipped,
            )
        } else {
            log.warn(
                "存量角色迁移结束：租户 {} 个（失败 {} 个）⇒ 本次迁移 {} 个（引用态 {} / 定制态 {}）、" +
                    "无需改动 {}、跳过 {}。",
                reports.size,
                failures.size,
                totalReferenced + totalCustomized,
                totalReferenced,
                totalCustomized,
                totalUnchanged,
                totalSkipped,
            )
        }
        if (failures.isNotEmpty()) {
            log.error("存量角色迁移有 {} 个租户失败，需要逐个排查：{}", failures.size, failures)
        }
    }

    /**
     * 逐租户打印判定分布与每个角色的名字 + 理由（dry-run 的验收要求：
     * "引用态 X 个 / 定制态 Y 个 / 跳过 Z 个 + 每个角色的名字与理由"）。
     *
     * `无需改动`（已经是引用态/定制态的角色）只打计数：它们是幂等重跑的常态，
     * 逐条打印会让一个正常租户刷出十几行噪声；`跳过` 逐条打印，因为每一条都对应
     * 一个**需要人看**的理由（非内置、找不到模板、不可定制且本地码超出模板）。
     */
    private fun printReport(report: TenantRoleMigrationReport) {
        val prefix = if (report.dryRun) "[dry-run] " else ""
        log.warn(
            "{}租户 {} 的存量角色迁移判定：引用态 {} / 定制态 {} / 无需改动 {} / 跳过 {}",
            prefix,
            report.tenantId,
            report.referencedCount,
            report.customizedCount,
            report.unchanged.size,
            report.skipped.size,
        )
        report.migrated.forEach { record ->
            log.warn(
                "{}  {}角色 {}（id={}）→ 模板 {}（{}），保留本地码 {} 条：{}",
                prefix,
                if (report.dryRun) "将迁移" else "已迁移",
                record.code,
                record.roleId,
                record.templateCode,
                when (record.resultingOrigin) {
                    RoleResourceOrigin.TEMPLATE_REF -> "引用态，此后跟随模板当前码集合（权限只增不减）"
                    RoleResourceOrigin.TEMPLATE_CUSTOMIZED -> "定制态，权限逐字不变（本地码继续生效）"
                    RoleResourceOrigin.LOCAL -> "自建态（不应出现：迁移的结果一定带模板引用）"
                },
                record.keptLocalCodes.size,
                record.keptLocalCodes.sorted(),
            )
        }
        report.skipped.forEach { skipped -> log.warn("{}  {}", prefix, describeSkip(skipped)) }
        if (report.changedCount == 0 && report.skipped.isEmpty()) {
            log.warn(
                "{}  租户 {} 无需迁移：{} 个角色全部已在模板引用态（幂等重跑的正常结果）。",
                prefix,
                report.tenantId,
                report.unchanged.size,
            )
        }
    }

    private fun describeSkip(skipped: SkippedRoleRecord): String = when (skipped.reason) {
        RoleMigrationSkipReason.NOT_BUILTIN -> "跳过角色 ${skipped.code}（id=${skipped.roleId}）：非内置角色，MC1 不动它"
        RoleMigrationSkipReason.NO_MATCHING_TEMPLATE ->
            "跳过角色 ${skipped.code}（id=${skipped.roleId}）：找不到对应模板（**需要人看**：模板是否漏登记？）"
        RoleMigrationSkipReason.NOT_CUSTOMIZABLE_EXTRA_CODES ->
            "跳过角色 ${skipped.code}（id=${skipped.roleId}）：不可定制且本地码超出模板（**需要人看**）：${skipped.detail}"
        RoleMigrationSkipReason.ALREADY_MIGRATED -> "角色 ${skipped.code} 无需改动：${skipped.detail}"
    }

    /**
     * 解析 `tenants` 配置。
     *
     * - `all` ⇒ 本库**全部存在 `t_role_<租户 id>` 分表的租户**（`information_schema`）；
     * - 其余 ⇒ 逗号分隔的租户 id（允许空格）。
     *
     * ## 为什么 `all` 从**分表**枚举，而不是查 `p_tenant`
     *
     * 迁移的前置条件就是"该租户分表存在"（UC-M-01 前置条件），而"有分表"与"有角色数据"
     * 是同一件事的两面；查 `p_tenant` 反而会带出**尚未克隆分表**的租户（跑起来必然报错），
     * 也会把 identity 的运维通道绑到 platform-tenant 的表结构上。
     *
     * 注意它**不会**跳过测试租户（`9xxxxxx`）——生产环境里那些分表本来就不存在。
     * 本机（开发库 = 测试库，ADR-0004）用 `all` 会连测试租户一起迁，因此
     * **本地演示环境请显式点名租户**（见 RUNBOOK 的告警）。
     *
     * @throws IllegalArgumentException 配置里有非法 token（不是 `all`、不是正整数）
     */
    fun resolveTenantIds(spec: String): List<Long> {
        val trimmed = spec.trim()
        if (trimmed.equals(TENANTS_ALL, ignoreCase = true)) {
            return registeredTenantIds?.invoke() ?: tenantIdsWithRoleShard()
        }

        val tokens = trimmed.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()

        return tokens.map { token ->
            token.toLongOrNull()?.takeIf { it > 0 }
                ?: throw IllegalArgumentException("非法租户 id「$token」（应为正整数，或整个配置写 all）")
        }.distinct().sorted()
    }

    /** 本库存在 `t_role_<租户 id>` 分表的租户（升序）。 */
    private fun tenantIdsWithRoleShard(): List<Long> =
        dataSource.connection.use { connection ->
            connection.prepareStatement(ROLE_SHARD_SQL).use { statement ->
                statement.setString(1, ROLE_SHARD_PATTERN)
                statement.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            ROLE_SHARD_NAME.matchEntire(rs.getString(1))?.groupValues?.get(1)?.toLongOrNull()
                                ?.let { add(it) }
                        }
                    }
                }
            }
        }.distinct().sorted()

    private companion object {

        const val TENANTS_ALL = "all"

        /**
         * 枚举 `t_role_<租户 id>` 分表。
         *
         * 用 `information_schema` 而不是 `SHOW TABLES`：前者能带条件与转义，也与
         * `RoleTemplateRegistrar` / `PermissionResourceRegistrar` 的表探测同一形状。
         * ⚠️ 这里的表名是 `information_schema.tables`（不匹配 `t_` 前缀改写规则），
         * 因此不受租户 SQL 改写影响。
         */
        const val ROLE_SHARD_SQL =
            "SELECT table_name FROM information_schema.tables " +
                "WHERE table_schema = DATABASE() AND table_name LIKE ?"

        /** `t_role_1234567` 形态（`t_role_resource_<id>` 因正则在 `$` 处就被排除）。 */
        const val ROLE_SHARD_PATTERN = "t\\_role\\_%"

        /** 分表名 → 租户 id。 */
        val ROLE_SHARD_NAME = Regex("^t_role_(\\d+)$")
    }
}
