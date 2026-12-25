package com.kmpc.identityaccess.api

import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.identityaccess.application.role.AdoptRoleTemplateCmd
import com.kmpc.identityaccess.application.role.DefineRoleCmd
import com.kmpc.identityaccess.domain.role.RoleResourceOrigin
import com.kmpc.identityaccess.infrastructure.catalog.BuiltinRoleTemplates
import com.kmpc.identityaccess.testsupport.IdentityAccessTestBase
import com.kmpc.identityaccess.testsupport.IdentityEventTypes
import com.kmpc.identityaccess.testsupport.numberedId
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 总控侧迁移端点（`POST /api/identity/platform/roles/migrate-to-templates`）的**fail-closed** 验收。
 *
 * ## 它必须对**任何没有平台授权行**的账号 403（这是特性，不是缺陷）
 *
 * 端点的授权**不走权限码**，而走 `PlatformOperatorDirectoryPort` 的**身份判定**——
 * 因为模板 CRUD 那一组平台层码（`platform:role-template:manage` 等）**还没进资源目录**（SD-3），
 * 租户角色更是永远绑不上平台层码（`10015`），于是"有权限码就放行"在这条路径上根本表达不出来。
 * 本用例的账号没有 `p_platform_operator` 授权行 ⇒ `operatorIdOf` 恒 `null` ⇒ 一律 403。
 * （**注意**：这不是"平台管理员还没做"——平台管理员已于 2026-10-04 落地；
 *   平台管理员今天能进的是**入驻/租户清单**那六个端点，不是这里，见 [PlatformAdminAccessIT]。）
 * 这条用例把三件事钉死：
 *
 * 1. **一个权限齐全的租户管理员也进不去**：不是"有权限码就放行"，而是"必须是平台运营"；
 * 2. **拒绝时绝不产生任何副作用**：403 之前**没有**任何写库动作（存量角色仍是自建态、
 *    没有 TE6）——否则"被拒绝的请求改了一半数据"会成为最糟的一类缺陷；
 * 3. **无令牌 ⇒ 401**（与 403 区分）：端点不能被用来探测"我有没有资格"。
 */
class PlatformRoleMigrationEndpointIT : IdentityAccessTestBase() {

    @Test
    fun `权限齐全的租户管理员调总控迁移端点仍是 403 且无任何副作用`() {
        val tenantId = TestTenants.IDENTITY_A
        val tenantCodes = resourceTree.bindable().codesOf(PermissionTier.TENANT)
        // 一个"权限最全"的账号：引用态租户管理员（全部租户层码）
        val accountId = register(DEFAULT_PHONE)
        val admin = TenantContext.runWith(tenantId) {
            adoptRoleTemplateHandler.handle(
                AdoptRoleTemplateCmd(templateCode = BuiltinRoleTemplates.TENANT_ADMIN),
            )
        }
        staffDirectory.employ(
            accountId = accountId,
            tenantId = tenantId,
            employeeId = numberedId(tenantId, EMPLOYEE_SEQUENCE),
            roleCodes = setOf(admin.code),
        )
        // 另有一个存量（自建态）内置角色：如果端点偷偷跑了迁移，它会被改掉
        val legacyAdminId = TenantContext.runWith(tenantId) {
            defineRoleHandler.handle(
                DefineRoleCmd(
                    name = "存量管理员",
                    code = "legacy-tenant-admin",
                    localResourceCodes = tenantCodes,
                    builtin = true,
                ),
            ).roleId
        }
        val token = loginAccessToken(DEFAULT_PHONE)

        // 前提：这个账号确实权限齐全（引用态管理员的 authorities＝全部租户层码）
        val me = getJson("/api/identity/me", accessToken = token, tenantId = tenantId)
        assertEquals(200, me.status)
        assertEquals(tenantCodes, readList(me, "$.data.authorities").toSet(), "前提：这是个权限齐全的账号")

        // 前提：这个账号**没有平台授权行** ⇒ 目录（真实实现，按 `p_platform_operator` 判定）答"不是运营"。
        // 平台管理员的存在不会顺带把这里打开：`p_platform_operator` 的 `role_code` 今天只有
        // `platform-admin`，而它与模板 CRUD 能力不是同一件事（那组码尚未进目录）。
        assertNull(
            platformOperatorDirectory.operatorIdOf(accountId),
            "没有授权行 ⇒ 不是运营（fail-closed）；若这里非 null，说明平台身份判定被放宽成了'任何账号'",
        )
        assertTrue(!platformOperatorDirectory.hasPlatformRole(accountId, "platform:role-template:manage"))

        // ── 调用总控端点 ──
        val denied = postJson(
            "/api/identity/platform/roles/migrate-to-templates",
            """{"tenantId":$tenantId,"dryRun":false}""",
            accessToken = token,
            tenantId = tenantId,
        )

        assertEquals(403, denied.status, "总控端点必须拒绝非平台运营（fail-closed）：${denied.contentAsString}")
        assertEquals(
            ErrorCode.ACCESS_DENIED.code,
            read<Number>(denied, "$.code").toInt(),
            "拒绝理由必须是「无权限」（而不是 500 或笼统的错误）",
        )

        // ── 拒绝时零副作用（最重要的一条）──
        assertEquals(
            1,
            countRows("t_role_$tenantId", "id = $legacyAdminId AND template_code IS NULL"),
            "被拒的请求不得改动任何角色（仍是自建态）",
        )
        assertEquals(RoleResourceOrigin.LOCAL, origin(tenantId, legacyAdminId))
        assertEquals(0, outboxCount(tenantId, IdentityEventTypes.ROLE_MIGRATED_TO_TEMPLATE), "被拒的请求不得发事件")
    }

    @Test
    fun `无令牌调总控迁移端点返回 401`() {
        assertEquals(
            401,
            postJson(
                "/api/identity/platform/roles/migrate-to-templates",
                """{"tenantId":${TestTenants.IDENTITY_A},"dryRun":false}""",
            ).status,
            "未认证是 401（不能与「已认证但非运营」的 403 混为一谈）",
        )
        assertEquals(0, outboxCount(TestTenants.IDENTITY_A, IdentityEventTypes.ROLE_MIGRATED_TO_TEMPLATE))
    }

    /** `dryRun = true` 同样 403：授权在**任何**分支之前（不存在"只读就放行"）。 */
    @Test
    fun `dry-run 请求同样 403`() {
        val tenantId = TestTenants.IDENTITY_B
        val accountId = register(DEFAULT_PHONE)
        staffDirectory.employ(
            accountId = accountId,
            tenantId = tenantId,
            employeeId = numberedId(tenantId, EMPLOYEE_SEQUENCE),
            roleCodes = emptySet(),
        )
        val token = loginAccessToken(DEFAULT_PHONE)

        val denied = postJson(
            "/api/identity/platform/roles/migrate-to-templates",
            """{"tenantId":$tenantId}""",
            accessToken = token,
            tenantId = tenantId,
        )

        assertEquals(403, denied.status, "dry-run 也不能绕过授权（拒绝发生在判定之前）")
    }

    private fun origin(tenantId: Long, roleId: Long): RoleResourceOrigin =
        TenantContext.runWith(tenantId) { roleRepository.findById(roleId)!!.resourceOrigin }

    private companion object {

        const val EMPLOYEE_SEQUENCE = 21
    }
}
