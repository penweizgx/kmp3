package com.kmpc.identityaccess.api

import com.kmpc.contracts.port.PlatformOperatorDirectoryPort
import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.identityaccess.application.role.DefineRoleCmd
import com.kmpc.identityaccess.domain.role.RoleResourceOrigin
import com.kmpc.identityaccess.infrastructure.catalog.BuiltinRoleTemplates
import com.kmpc.identityaccess.testsupport.IdentityAccessTestBase
import com.kmpc.identityaccess.testsupport.IdentityEventTypes
import com.kmpc.identityaccess.testsupport.IdentityAccessTestApplication
import com.kmpc.identityaccess.testsupport.numberedId
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 总控迁移端点的**成功路径**（用一个"允许一切"的运营身份**替身**）。
 *
 * ## 为什么这条用例必须存在（而不是只测 403）
 *
 * 生产装配里该端点对**没有平台授权行**的账号恒 403（平台身份判定 fail-closed）——
 * 而"运维真的手工登记了一个平台管理员"那条路今天仍然走不通（模板 CRUD 的码还没进目录，SD-3），
 * 于是"端点本身对不对"没有任何覆盖：请求体→命令、报告 DTO→JSON、枚举序列化、
 * 幂等参数（`dryRun` 默认 `true`）这几处全在盲区，而它们恰恰是那组码一进目录
 * 就会立刻生效的部分。"今天全是 403"不能当成"不需要测成功路径"。
 *
 * 因此本类用 [TestPlatformOperatorDirectoryPort] 把身份判定打开，走**真实 HTTP** 调一次：
 * 断言 200、报告字段、落库结果与 TE6。**替身只替"谁是运营"这一件事**——
 * 迁移判定、事务、发件箱、鉴权解析全部是真实实现。
 *
 * > ⚠️ 这个替身**绝不能**搬到生产装配里：它等于"任何登录用户都是运营"，
 * > 正是 `UnavailablePlatformOperatorDirectory` 的 KDoc 点名要避免的失败模式（计划 §七 M5）。
 */
@SpringBootTest(classes = [IdentityAccessTestApplication::class])
@AutoConfigureMockMvc
// 显式 `@Import` 子配置：嵌套 `@TestConfiguration` 的自动探测在本基座的
// `@SpringBootTest(classes=...)` 组合下不生效（实测：端口 Bean 仍是 fail-closed 实现），
// 而"以为替身生效了、其实没有"会让本类退化成"又测了一遍 403"——宁可写明确。
@Import(PlatformRoleMigrationOperatorIT.PermissiveOperatorConfiguration::class)
class PlatformRoleMigrationOperatorIT : IdentityAccessTestBase() {

    /** 只替"谁是平台运营"：见类 KDoc 的警告。 */
    @TestConfiguration
    class PermissiveOperatorConfiguration {

        @Bean
        fun testPlatformOperatorDirectory(): PlatformOperatorDirectoryPort = TestPlatformOperatorDirectoryPort()
    }

    /**
     * 平台运营身份替身：**任何账号都是运营**（仅测试）。
     *
     * `operatorIdOf` 故意返回账号自身（真实实现会查 `p_platform_operator` 的运营编号，
     * 本用例不关心它；端点只判"非 null 且有该平台角色"）。
     */
    class TestPlatformOperatorDirectoryPort : PlatformOperatorDirectoryPort {

        override fun operatorIdOf(accountId: Long): Long = accountId

        override fun hasPlatformRole(operatorId: Long, roleCode: String): Boolean =
            roleCode == "platform:role-template:manage"
    }

    @Test
    fun `平台运营调总控端点能真迁并返回逐角色报告`() {
        assertEquals(
            TestPlatformOperatorDirectoryPort::class,
            platformOperatorDirectory::class,
            "前提自检：本上下文的运营身份端口必须是替身（否则请求会先撞上 fail-closed 的 403）",
        )
        val tenantId = TestTenants.IDENTITY_A
        val tenantCodes = resourceTree.bindable().codesOf(PermissionTier.TENANT)
        val releasedLater = tenantCodes.sorted().last()
        val legacyAdminId = seedLegacyAdmin(tenantId, tenantCodes - releasedLater)
        val operator = register(DEFAULT_PHONE)
        // 运营账号在本租户**没有**员工关系：因此下面这条请求**不带** X-Tenant-Id
        // （带了会被租户准入拦成 400/10005，见控制器 KDoc）
        val token = loginAccessToken(DEFAULT_PHONE)

        val response = postJson(
            "/api/identity/platform/roles/migrate-to-templates",
            """{"tenantId":$tenantId,"dryRun":false}""",
            accessToken = token,
        )

        assertEquals(200, response.status, "运营身份下端点应当成功：${response.contentAsString}")
        assertEquals(tenantId, readLong(response, "$.data.tenantId"))
        assertEquals(false, read<Boolean>(response, "$.data.dryRun"))
        assertEquals(1, read<Int>(response, "$.data.referencedCount"), "管理员判为引用态")
        assertEquals(0, read<Int>(response, "$.data.customizedCount"))
        assertEquals(1, read<Int>(response, "$.data.changedCount"))
        assertEquals("tenant-admin", readString(response, "$.data.migrated[0].code"))
        assertEquals(BuiltinRoleTemplates.TENANT_ADMIN, readString(response, "$.data.migrated[0].templateCode"))
        assertEquals("TEMPLATE_REF", readString(response, "$.data.migrated[0].resultingOrigin"))
        assertEquals(
            (tenantCodes - releasedLater).size,
            read<Int>(response, "$.data.migrated[0].keptLocalCodeCount"),
            "报告只给保留本地码的**条数**（清单在行里，回滚时查库）",
        )
        assertTrue(
            !response.contentAsString.contains("effectiveResourceCodes"),
            "报告里**不得**出现解析出来的有效权限码（那是查询端点的活，避免被误读成快照）",
        )
        assertTrue(
            !response.contentAsString.contains("keptLocalCodes"),
            "保留的本地码只给**条数**（清单在行里、回滚时查库），避免调用方把它当成权限展示",
        )

        // 落库 + 事件：真迁（不是 dry-run 的"报告"）
        assertEquals(
            1,
            countRows("t_role_$tenantId", "id = $legacyAdminId AND template_code IS NOT NULL"),
        )
        assertEquals(RoleResourceOrigin.TEMPLATE_REF, origin(tenantId, legacyAdminId))
        assertEquals(1, outboxCount(tenantId, IdentityEventTypes.ROLE_MIGRATED_TO_TEMPLATE))
        assertTrue(operator > 0)
    }

    /** `dryRun` 默认 `true`：请求体里不写它 ⇒ 只报告、不写库（HTTP 上的"手滑"保护）。 */
    @Test
    fun `请求体省略 dryRun 时只报告不写库`() {
        val tenantId = TestTenants.IDENTITY_B
        val tenantCodes = resourceTree.bindable().codesOf(PermissionTier.TENANT)
        val legacyAdminId = seedLegacyAdmin(tenantId, tenantCodes)
        register(DEFAULT_PHONE)
        val token = loginAccessToken(DEFAULT_PHONE)

        val response = postJson(
            "/api/identity/platform/roles/migrate-to-templates",
            """{"tenantId":$tenantId}""",
            accessToken = token,
        )

        assertEquals(200, response.status, response.contentAsString)
        assertEquals(true, read<Boolean>(response, "$.data.dryRun"), "默认必须是 dry-run")
        assertEquals(1, read<Int>(response, "$.data.changedCount"), "报告里说「将要迁移」")
        assertEquals(
            0,
            countRows("t_role_$tenantId", "id = $legacyAdminId AND template_code IS NOT NULL"),
            "dry-run 不得写库",
        )
        assertEquals(0, outboxCount(tenantId, IdentityEventTypes.ROLE_MIGRATED_TO_TEMPLATE))
    }

    /**
     * 请求头与请求体的租户**不一致** ⇒ 400（防"以为在迁 A、实际会迁 B"）。
     *
     * 这条也顺带证明了 `X-Tenant-Id` 的准入先于命令执行（账号在两个租户都有员工关系时才走得到守卫），
     * 以及"总控命令的租户以请求体为准"这条口径。
     */
    @Test
    fun `请求头与请求体的租户不一致时拒绝`() {
        val tenantId = TestTenants.IDENTITY_A
        val tenantCodes = resourceTree.bindable().codesOf(PermissionTier.TENANT)
        val legacyAdminId = seedLegacyAdmin(tenantId, tenantCodes)
        val operator = register(DEFAULT_PHONE)
        // 让账号在 B 租户也有员工关系（否则带 B 的租户头会先被准入拦掉，测不到守卫）
        staffDirectory.employ(
            accountId = operator,
            tenantId = TestTenants.IDENTITY_B,
            employeeId = numberedId(TestTenants.IDENTITY_B, EMPLOYEE_SEQUENCE),
            roleCodes = emptySet(),
        )
        val token = loginAccessToken(DEFAULT_PHONE)

        val response = postJson(
            "/api/identity/platform/roles/migrate-to-templates",
            """{"tenantId":$tenantId,"dryRun":false}""",
            accessToken = token,
            tenantId = TestTenants.IDENTITY_B,
        )

        assertEquals(400, response.status, response.contentAsString)
        assertTrue(
            readString(response, "$.msg").contains("不一致"),
            "必须是「两处租户不一致」这条守卫拒掉的：${response.contentAsString}",
        )
        assertEquals(
            1,
            countRows("t_role_$tenantId", "id = $legacyAdminId AND template_code IS NULL"),
            "被拒的请求不得改动任何角色",
        )
        assertEquals(0, outboxCount(tenantId, IdentityEventTypes.ROLE_MIGRATED_TO_TEMPLATE))
    }

    // ── 辅助 ────────────────────────────────────────────────────────────────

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

    private companion object {

        const val EMPLOYEE_SEQUENCE = 31
    }
}
