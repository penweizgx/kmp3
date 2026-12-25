package com.kmpc.identityaccess.infrastructure.catalog

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.identityaccess.application.role.DefineRoleCmd
import com.kmpc.identityaccess.domain.role.RoleAuthorityResolver
import com.kmpc.identityaccess.domain.role.RoleResourceOrigin
import com.kmpc.identityaccess.testsupport.IdentityAccessTestBase
import com.kmpc.identityaccess.testsupport.IdentityEventTypes
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.DefaultApplicationArguments
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * **配置驱动的一次性 runner**（MC1 的"今日可用路径"，2026-10-04 / S3）。
 *
 * 本用例守两件事：
 *
 * 1. **未配置时它不存在**：`kmpc.identity.role-template-migration.tenants` 没配 ⇒
 *    Bean 不注册（`@ConditionalOnProperty`）⇒ 应用行为与迁移前**完全一致**。
 *    这是"不配置就完全 no-op"的字面断言；只测"跑了等于没跑"是不够的，
 *    因为那挡不住"默认对所有租户跑一遍"这种更糟的失败模式。
 * 2. **配置了就能真跑**：`tenants=<租户 id>` + `dry-run=false` 能把该租户的存量角色
 *    迁到模板引用并发出 TE6——这是运维实际要用的那条路径（总控端点今天恒 403）。
 *
 * 另外覆盖 `tenants` 的解析口径（`all` / CSV / 空 / 非法），因为配置写错时的行为
 * 必须是"响亮失败并说清合法取值"，而不是"静默什么都没做"。
 */
class RoleTemplateMigrationRunnerIT : IdentityAccessTestBase() {

    /**
     * 容器里的全部 `ApplicationRunner`。
     *
     * 注入**同类型集合**而不是 `RoleTemplateMigrationRunner?`：runner Bean 的声明类型是
     * `ApplicationRunner`（工厂方法返回类型），按具体类型查会永远查不到，
     * 于是"未配置时不注册"这条断言会变成**空转**（用例绿着但什么都没验）。
     */
    @Autowired
    private lateinit var applicationRunners: List<ApplicationRunner>

    @Test
    fun `未配置 tenants 时不注册迁移 runner（不配置就完全 no-op）`() {
        assertTrue(
            applicationRunners.isNotEmpty(),
            "前提自检：容器里确实有其它 ApplicationRunner（登记器），否则下面的断言是空转",
        )
        assertTrue(
            applicationRunners.none { it is RoleTemplateMigrationRunner },
            "未配置 kmpc.identity.role-template-migration.tenants 时不得注册迁移 runner：" +
                "MC1 是一次有判断的数据动作，绝不能默认对所有租户跑一遍（MG-4）",
        )
    }

    @Test
    fun `tenants 支持 all 与逗号分隔的租户 id`() {
        val runner = runner(tenantSpec = "all")

        val all = runner.resolveTenantIds("all")
        assertTrue(TestTenants.IDENTITY_A in all && TestTenants.IDENTITY_B in all, "测试租户的分表存在 ⇒ 必须被枚举到：$all")
        assertEquals(all.sorted(), all, "枚举结果升序（报告可读、可对比）")
        assertEquals(all.size, all.distinct().size, "不得重复")

        assertEquals(listOf(TestTenants.IDENTITY_A, TestTenants.IDENTITY_B), runner.resolveTenantIds("9000602, 9000601"))
        assertEquals(listOf(TestTenants.IDENTITY_A), runner.resolveTenantIds(" 9000601 , 9000601 "))
        assertEquals(emptyList(), runner.resolveTenantIds("   "))
        assertEquals(runner.resolveTenantIds("all"), runner.resolveTenantIds("ALL"), "all 不区分大小写")
    }

    /**
     * 非法 token ⇒ `IllegalArgumentException`（由 `run` 捕获并打成 ERROR + 合法取值），
     * 绝不"跳过这一项继续"：写错的租户 id 被静默忽略会让运维以为"这个租户不需要迁移"。
     */
    @Test
    fun `tenants 里的非法 token 必须响亮失败`() {
        val runner = runner(tenantSpec = "1000009")

        listOf("1000009,abc", "0", "-1", "1000009,,x").forEach { spec ->
            assertFailsWith<IllegalArgumentException>("期望拒绝 tenants=$spec") { runner.resolveTenantIds(spec) }
        }
    }

    /** dry-run（默认）跑一遍：**角色行一字未动、TE6 一条没有**（runner 不写库的底线）。 */
    @Test
    fun `runner 在 dry-run 下不写库不发事件`() {
        val tenantId = TestTenants.IDENTITY_A
        val tenantCodes = resourceTree.bindable().codesOf(PermissionTier.TENANT)
        val adminId = seedLegacyAdmin(tenantId, tenantCodes)
        val fingerprintBefore = roleFingerprint(tenantId, adminId)

        runner(tenantSpec = tenantId.toString(), dryRun = true).run(EMPTY_ARGS)

        assertEquals(0, countRows("t_role_$tenantId", "template_code IS NOT NULL"))
        assertEquals(fingerprintBefore, roleFingerprint(tenantId, adminId))
        assertEquals(0, outboxCount(tenantId, IdentityEventTypes.ROLE_MIGRATED_TO_TEMPLATE))
    }

    /** 空配置跑一遍：什么都不做（也不抛）。 */
    @Test
    fun `runner 在空 tenants 下什么都不做`() {
        val tenantId = TestTenants.IDENTITY_B
        val tenantCodes = resourceTree.bindable().codesOf(PermissionTier.TENANT)
        val adminId = seedLegacyAdmin(tenantId, tenantCodes)

        runner(tenantSpec = "  ", dryRun = false).run(EMPTY_ARGS)

        assertEquals(0, countRows("t_role_$tenantId", "template_code IS NOT NULL"))
        assertEquals(0, outboxCount(tenantId, IdentityEventTypes.ROLE_MIGRATED_TO_TEMPLATE))
        assertEquals(RoleResourceOrigin.LOCAL, origin(tenantId, adminId))
    }

    /**
     * **真跑的端到端**：`tenants=<租户>` + `dry-run=false` ⇒ 存量管理员迁成引用态并发出 TE6。
     *
     * 这条跑的就是运维在 4.4 之前实际会用的命令（`--kmpc.identity.role-template-migration...`），
     * 因此它比"直接调处理器"多覆盖一层：配置 → 租户解析 → 逐租户命令 → 报告打印。
     */
    @Test
    fun `runner 真跑把指定租户的存量角色迁到模板引用`() {
        val tenantId = TestTenants.IDENTITY_B
        val tenantCodes = resourceTree.bindable().codesOf(PermissionTier.TENANT)
        val releasedLater = tenantCodes.sorted().last()
        val adminId = seedLegacyAdmin(tenantId, tenantCodes - releasedLater)

        runner(tenantSpec = tenantId.toString(), dryRun = false).run(EMPTY_ARGS)

        assertEquals(
            1,
            countRows(
                "t_role_$tenantId",
                "id = $adminId AND template_code = '${BuiltinRoleTemplates.TENANT_ADMIN}' AND customized = b'0'",
            ),
            "指定租户的存量管理员应已迁为引用态",
        )
        assertEquals(RoleResourceOrigin.TEMPLATE_REF, origin(tenantId, adminId))
        assertEquals(1, outboxCount(tenantId, IdentityEventTypes.ROLE_MIGRATED_TO_TEMPLATE))
        assertEquals(
            tenantCodes,
            TenantContext.runWith(tenantId) {
                RoleAuthorityResolver.resolveOne(
                    roleRepository.findById(adminId)!!,
                    roleTemplates.findByCode(BuiltinRoleTemplates.TENANT_ADMIN),
                    tenantCodes,
                ).codes
            },
            "迁移后该角色跟随模板（权限只增不减）",
        )
    }

    /**
     * 单个租户失败**不中断整批**（类 KDoc 第 3 条）。
     *
     * 用一个**不存在分表**的租户 id 构造失败：runner 必须记下失败并继续把后面的租户跑完，
     * 而不是"第 1 个失败 ⇒ 后面的一个都没跑"。
     */
    @Test
    fun `某个租户失败不中断后续租户`() {
        val missingTenant = 999999999L
        val tenantId = TestTenants.IDENTITY_A
        val tenantCodes = resourceTree.bindable().codesOf(PermissionTier.TENANT)
        val adminId = seedLegacyAdmin(tenantId, tenantCodes)

        runner(tenantSpec = "$missingTenant,$tenantId", dryRun = false).run(EMPTY_ARGS)

        assertEquals(
            1,
            countRows("t_role_$tenantId", "id = $adminId AND template_code IS NOT NULL"),
            "前一个租户失败后，后面的租户仍必须被处理",
        )
    }

    // ── 辅助 ────────────────────────────────────────────────────────────────

    private fun runner(tenantSpec: String, dryRun: Boolean = true): RoleTemplateMigrationRunner =
        RoleTemplateMigrationRunner(
            migrate = migrateTenantRolesToTemplatesHandler,
            dataSource = dataSource,
            tenantSpec = tenantSpec,
            dryRun = dryRun,
        )

    /** 造一个"存量快照式内置管理员"（`builtin = true` ∧ `template_code IS NULL`）。 */
    private fun seedLegacyAdmin(tenantId: Long, localCodes: Set<String>): Long = TenantContext.runWith(tenantId) {
        defineRoleHandler.handle(
            DefineRoleCmd(
                name = "存量角色 tenant-admin",
                code = "tenant-admin",
                localResourceCodes = localCodes,
                builtin = true,
            ),
        ).roleId
    }

    private fun origin(tenantId: Long, roleId: Long): RoleResourceOrigin =
        TenantContext.runWith(tenantId) { roleRepository.findById(roleId)!!.resourceOrigin }

    private fun roleFingerprint(tenantId: Long, roleId: Long): String = MySqlTestSupport.queryStrings(
        dataSource,
        "SELECT CONCAT_WS('|', IFNULL(template_code, 'NULL'), customized + 0, customizable + 0, " +
            "status, opt_version, opt_modified_at) FROM t_role_$tenantId WHERE id = $roleId",
    ).single()

    private companion object {

        /** `ApplicationRunner.run` 的参数（本 runner 不读命令行，全部走配置）。 */
        val EMPTY_ARGS = DefaultApplicationArguments(*emptyArray())
    }
}
