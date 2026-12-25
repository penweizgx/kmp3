package com.kmpc.identityaccess.application.role

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.contracts.vo.ResourceType
import com.kmpc.identityaccess.application.platform.PlatformAccessService
import com.kmpc.identityaccess.application.auth.TenantAccessService
import com.kmpc.identityaccess.domain.role.ResourceTree
import com.kmpc.identityaccess.domain.role.RoleAuthorityResolver
import com.kmpc.identityaccess.domain.role.RoleAuthoritySource
import com.kmpc.identityaccess.domain.role.RoleResourceOrigin
import com.kmpc.identityaccess.infrastructure.catalog.BuiltinRoleTemplates
import com.kmpc.identityaccess.testsupport.IdentityAccessTestBase
import com.kmpc.identityaccess.testsupport.numberedId
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A1 验收测试（ADR-0008）：目录新增 `tier = TENANT` 码后，存量引用态租户管理员
 * 零数据动作即在下一次请求拥有该码（三段断言：增量精确、`t_role_resource` 为空、`/me` 出口一致）。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
class RoleTemplateAdoptionA1IT : IdentityAccessTestBase() {

    @Autowired
    private lateinit var realTenantAccessService: TenantAccessService

    /**
     * 平台身份服务（**真实 Bean**，2026-10-04 起 `TenantAccessService` 的第七个依赖）。
     *
     * 这里刻意注入真实实现而不是造替身：本用例构造一个 `TenantAccessService` 只为断言
     * "它和容器里那个是同一个类"，因此依赖必须与真实 Bean **逐个对齐**——
     * 换成替身会让"两边依赖不同"这件事被掩盖，而那正是这条断言要防的（有人给 bean 换了实现）。
     * 平台上没有该账号的平台授权行时它恒答"不是平台管理员"，因此不影响本用例的员工关系路径。
     */
    @Autowired
    private lateinit var platformAccess: PlatformAccessService

    /**
     * 模拟"发布新增一条带权限码的菜单"。
     *
     * 节点形态完全合法（挂在 identity 根目录下、菜单必须有 route+component、带租户层权限码），
     * 它只是**只存在于这一次解析用的树里**。
     */
    private val releasedNode = ResourceNode(
        code = "identity.org-config",
        type = ResourceType.MENU,
        parentCode = "identity",
        name = "组织配置",
        route = "/identity/org-config",
        component = "identity/OrgConfig",
        sort = 90,
        permissionCode = NEW_CODE,
        tier = PermissionTier.TENANT,
    )

    @Test
    fun `发布新增租户层权限码后存量引用态管理员在下一次请求即拥有它且零数据动作`() {
        val tenantId = TestTenants.IDENTITY_A

        // ── ① 开通（真实路径：与入驻订阅方走同一套 handler）──
        val adopted = TenantContext.runWith(tenantId) {
            adoptRoleTemplateHandler.handle(
                AdoptRoleTemplateCmd(templateCode = BuiltinRoleTemplates.TENANT_ADMIN),
            )
        }
        assertTrue(adopted.adopted, "首次开通应当新建角色")
        assertEquals(
            0,
            countRows("t_role_resource_$tenantId"),
            "引用态角色不得落任何码快照（这是本片要消灭的病根）",
        )
        val fingerprintBefore = roleRowFingerprint(tenantId, adopted.roleId)

        // ── ② 发布前：按当次目录解析（不含新码）──
        val codesBefore = resolveThroughRealService(tenantId, adopted.code, resourceTree)
        assertTrue(NEW_CODE !in codesBefore, "发布前不该有这条码：$codesBefore")

        // ── ③ 发布：目录里多一条 tier = TENANT 的权限码 ──
        //    这一段**没有**任何写库动作、没有重跑开通、没有迁移命令。
        val afterRelease = ResourceTree(resourceTree.nodes + releasedNode)

        // ── ④ 存量角色的下一次请求 ──
        val codesAfter = resolveThroughRealService(tenantId, adopted.code, afterRelease)

        assertTrue(
            NEW_CODE in codesAfter,
            "目录新增的码必须在**下一次请求**到达存量引用态租户管理员（A1 核心）：$codesAfter",
        )
        assertEquals(
            codesBefore + NEW_CODE,
            codesAfter,
            "增量必须**只**是那一条新码：其余权限不得因发布而变化",
        )

        // ── ⑤ 数据零动作（字面断言）──
        assertEquals(
            0,
            countRows("t_role_resource_$tenantId"),
            "整条链路里 t_role_resource 必须始终 0 行：权限不在库里，而在解析期现算",
        )
        assertEquals(
            fingerprintBefore,
            roleRowFingerprint(tenantId, adopted.roleId),
            "角色行（template_code / customized / customizable / status / opt_version / opt_modified_at）不得有任何变化",
        )

        // ── ⑥ 来源标注（RM4 会把它展示给租户：这是"随目录变化"而不是"固定清单"的证据）──
        val authority = TenantContext.runWith(tenantId) {
            RoleAuthorityResolver.resolveOne(
                roleRepository.findById(adopted.roleId)!!,
                roleTemplates.findByCode(BuiltinRoleTemplates.TENANT_ADMIN),
                afterRelease.bindable().codesOf(PermissionTier.TENANT),
            )
        }
        assertEquals(RoleAuthoritySource.TEMPLATE_ALL_TENANT_CODES, authority.source)
        assertEquals(codesAfter, authority.codes, "读模型与鉴权解析必须给出同一套码")
    }

    /**
     * 链路的**出口**：真实 HTTP `GET /api/identity/me`。
     *
     * 断言"引用态管理员的 authorities **逐条等于**当次目录里的全部租户层码"，
     * 且过程中 `t_role_resource` 一行都没有。这条把
     * `JwtAuthenticationFilter → TenantAccessService → RoleAuthorityResolver → principal.authorities`
     * 整条链接起来：任何一处忘了把模板接进去（例如把引用态当成本地码解析），
     * 这里都会立刻变成"权限为空"而变红。
     */
    @Test
    fun `引用态管理员经真实 HTTP 链路拿到目录里的全部租户层码`() {
        val tenantId = TestTenants.IDENTITY_A
        val accountId = register(DEFAULT_PHONE)

        val adopted = TenantContext.runWith(tenantId) {
            adoptRoleTemplateHandler.handle(
                AdoptRoleTemplateCmd(templateCode = BuiltinRoleTemplates.TENANT_ADMIN),
            )
        }
        staffDirectory.employ(
            accountId = accountId,
            tenantId = tenantId,
            employeeId = numberedId(tenantId, EMPLOYEE_SEQUENCE),
            roleCodes = setOf(adopted.code),
        )

        val token = loginAccessToken(DEFAULT_PHONE)
        val response = getJson("/api/identity/me", accessToken = token, tenantId = tenantId)

        assertEquals(200, response.status, "带租户头的请求应当通过准入：${response.contentAsString}")
        val authorities = readList(response, "$.data.authorities").toSet()
        val expected = resourceTree.bindable().codesOf(PermissionTier.TENANT)

        assertEquals(expected, authorities, "引用态管理员的 authorities 必须＝当次目录的全部租户层码")
        assertTrue(expected.isNotEmpty(), "测试目录本身不能是空的，否则这条断言是空转")
        assertEquals(
            0,
            countRows("t_role_resource_$tenantId"),
            "HTTP 链路上也不得产生任何本地码",
        )
    }

    /**
     * 定制态**不再跟随**目录：这是 RC-4 的另一半，也是"引用态"这个概念必须存在的理由。
     *
     * 同一个租户、同一个角色，一旦定制（哪怕只是原样确认一次），新增码就不再自动到达它——
     * 租户必须自己把它加回去。把这条与上一条放在同一个类里，是为了让"跟随 / 不跟随"的差别
     * 在一个文件里可读：**定制即脱离**，不是"定制之后还能自动拿新码"。
     */
    @Test
    fun `定制态角色不再自动获得目录新增的权限码`() {
        val tenantId = TestTenants.IDENTITY_A
        val adopted = TenantContext.runWith(tenantId) {
            adoptRoleTemplateHandler.handle(
                AdoptRoleTemplateCmd(templateCode = BuiltinRoleTemplates.TENANT_ADMIN),
            )
        }

        // 定制：保留模板的保留码（自锁守卫），其余自己管
        TenantContext.runWith(tenantId) {
            changeRoleResourcesHandler.handle(
                ChangeRoleResourcesCmd(
                    roleId = adopted.roleId,
                    localResourceCodes = setOf(RETAINED_CODE),
                    confirmDetachFromTemplate = true,
                ),
            )
        }

        val afterRelease = ResourceTree(resourceTree.nodes + releasedNode)
        val codes = resolveThroughRealService(tenantId, adopted.code, afterRelease)

        assertEquals(
            setOf(RETAINED_CODE),
            codes,
            "定制态的有效码＝本地码：目录再怎么变也不会自动到达它（RC-4 的代价，界面必须展示出来）",
        )
        assertEquals(
            1,
            countRows("t_role_resource_$tenantId"),
            "定制态才落本地码（且是租户显式选择的那一份）",
        )
    }

    // ── 辅助 ────────────────────────────────────────────────────────────────

    /**
     * 走**真实的** [TenantAccessService]（不是替身）。
     *
     * 用真实服务而不是直接调解析器，是为了让"某处忘了把模板接进来"这类**接线**错误
     * 一定让本用例变红——只测解析器的用例测不到接线。
     *
     * 用组合根里那个 bean 会把树固定成启动期那一棵，因此这里用同一个依赖手工构造一个服务实例
     * （仅替换树这一个入参，其余全是真实依赖）。
     */
    private fun resolveThroughRealService(tenantId: Long, roleCode: String, tree: ResourceTree): Set<String> {
        val accountId = accountWith(tenantId, roleCode)
        val service = TenantAccessService(
            staffDirectory = staffDirectory,
            tenantView = tenantView,
            roles = roleRepository,
            templates = roleTemplates,
            resourceTree = tree,
            platformAccess = platformAccess,
        )
        assertEquals(
            realTenantAccessService.javaClass,
            service.javaClass,
            "两者必须是同一个实现（防止将来有人给 bean 换实现而用例还在测旧的）",
        )
        return service.authorize(accountId, tenantId).authorities
    }

    private val accountCache = mutableMapOf<String, Long>()

    /** 造一个"在本租户持有该角色"的账号（员工关系是替身，其余全真实）。 */
    private fun accountWith(tenantId: Long, roleCode: String): Long {
        val key = "$tenantId/$roleCode"
        return accountCache.getOrPut(key) {
            val accountId = register(DEFAULT_PHONE)
            staffDirectory.employ(
                accountId = accountId,
                tenantId = tenantId,
                employeeId = numberedId(tenantId, EMPLOYEE_SEQUENCE),
                roleCodes = setOf(roleCode),
            )
            accountId
        }
    }

    /** 角色行的"指纹"：本条用例要证明它在整条链路里**逐字未变**。 */
    private fun roleRowFingerprint(tenantId: Long, roleId: Long): String =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT CONCAT_WS('|', template_code, customized, customizable, status, opt_version, opt_modified_at) " +
                "FROM t_role_$tenantId WHERE id = $roleId",
        ).single()

    private companion object {

        /** "发布新增"的那条权限码；与 ADR-0008 记录的真实事故同形（`org:node:config-read`）。 */
        const val NEW_CODE = "org:node:config-read"

        /** `tpl.tenant-admin` 的保留码（RC-9）：定制时必须留下它，否则会自锁。 */
        const val RETAINED_CODE = "identity:role:manage"

        /** 员工序号（租户内第一名员工固定为 1，这里换一个序号避免与其它断言互相干扰）。 */
        const val EMPLOYEE_SEQUENCE = 9
    }
}
