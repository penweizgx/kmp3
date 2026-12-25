package com.kmpc.identityaccess.api

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.identityaccess.application.role.DefineRoleCmd
import com.kmpc.identityaccess.domain.role.RoleStatus
import com.kmpc.identityaccess.infrastructure.catalog.BuiltinRoleTemplates
import com.kmpc.identityaccess.testsupport.IdentityAccessTestBase
import com.kmpc.identityaccess.testsupport.numberedId
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 租户侧角色端点的 HTTP 契约（UC-Q-01/02、UC-T-01~05）。
 *
 * ## 这一层测的是"接线"，不是规则
 *
 * 规则（引用态 / 定制态、保留码、退役守卫）在领域层与应用层已经测透，这里只回答四个问题：
 *
 * 1. **路径与动词对不对**：动作语义放路径，写操作全是 POST，GET 只读；
 * 2. **权限码接对没有**：读 `identity:role:read`、写 `identity:role:manage`
 *    （这两个码真的在 `ResourceCatalog` 里声明过，另由架构守卫 `ResourceWiringRulesTest` 复查）；
 * 3. **错误是不是**以"业务码 + 真实 HTTP 状态"返回（`code` 与状态码**同时**有效，见 `ApiResponse`）；
 * 4. **读模型给前端的字段是不是全套**：`effectiveResourceCodes` 与 `localResourceCodes` **同时**存在。
 *    只给后者会让引用态角色在界面上显示成"这个角色没有权限"——那正是 ADR-0008 §3 记录的事故形态
 *    （功能上线了、菜单不显示、也没有任何报错）。
 */
class RoleApiIT : IdentityAccessTestBase() {

    // ── RM3：模板清单 ───────────────────────────────────────────────────────

    @Test
    fun `RM3 模板清单标出规则式全集的来源与采用情况`() {
        val tenantId = TestTenants.IDENTITY_A
        val token = loginAsRoleManager(tenantId)

        val response = getJson("/api/identity/role-templates", accessToken = token, tenantId = tenantId)
        assertEquals(200, response.status, response.contentAsString)
        assertEquals(0, read<Int>(response, "$.code"), "业务码 0 = 成功")

        val admin = findTemplate(response, BuiltinRoleTemplates.TENANT_ADMIN)
        assertEquals("ALL_TENANT_CODES", admin["codeSetKind"], "租户管理员模板是规则式全集")
        assertEquals("ALL_TENANT_CODES_FROM_CATALOG", admin["codeSetSource"], "码来自当次目录，不是固定清单")
        assertEquals(
            "全部租户层码（随目录变化）",
            admin["codeSetSourceNote"],
            "这条标注是 TM-8 的代价，必须原样展示给租户",
        )
        assertEquals("NOT_ADOPTED", admin["adoption"])
        assertEquals(true, admin["tenantCustomizable"])
        assertEquals(true, admin["adoptable"])
        assertEquals(null, admin["adoptBlockedReason"], "可采用 ⇒ 没有阻塞原因")

        // 教师模板：显式声明 + 不可定制 + 不可手工授予
        val teacher = findTemplate(response, BuiltinRoleTemplates.TEACHER)
        assertEquals("EXPLICIT", teacher["codeSetKind"])
        assertEquals("DECLARED", teacher["codeSetSource"])
        assertEquals(false, teacher["tenantCustomizable"], "教师角色不可定制（§4.4）")
        assertEquals(false, teacher["isAssignable"], "教师角色只能由任教关系派生")
        assertTrue((teacher["permissions"] as List<*>).isNotEmpty(), "教师模板要给出它声明的最小权限集")

        // 采用一次之后，采用情况变成引用态
        assertEquals(
            200,
            postJson("/api/identity/roles/adopt-template", adoptBody(BuiltinRoleTemplates.TENANT_ADMIN),
                accessToken = token, tenantId = tenantId).status,
        )
        val after = getJson("/api/identity/role-templates", accessToken = token, tenantId = tenantId)
        val adoptedAdmin = findTemplate(after, BuiltinRoleTemplates.TENANT_ADMIN)
        assertEquals("ADOPTED_REF", adoptedAdmin["adoption"])
        assertNotNull(adoptedAdmin["adoptedRoleId"], "界面要用它跳到角色详情")
        assertEquals(null, adoptedAdmin["adoptBlockedReason"], "已采用不是「不可采用」：再次采用是幂等命中（TC1）")

        // AD-3：同一个 roleCode 已属于**自建**角色时，采用被拦下并给出人话原因
        TenantContext.runWith(tenantId) {
            defineRoleHandler.handle(
                DefineRoleCmd(
                    name = "自建的班主任",
                    code = "teacher-head",
                    localResourceCodes = setOf("identity:role:read"),
                ),
            )
        }
        val conflicted = findTemplate(
            getJson("/api/identity/role-templates", accessToken = token, tenantId = tenantId),
            BuiltinRoleTemplates.TEACHER_HEAD,
        )
        assertEquals(false, conflicted["adoptable"], "code 冲突 ⇒ 不可采用")
        assertTrue(
            (conflicted["adoptBlockedReason"] as String).contains("teacher-head"),
            "原因里要点名冲突的 code：${conflicted["adoptBlockedReason"]}",
        )
    }

    // ── 采用（TC1） ─────────────────────────────────────────────────────────

    @Test
    fun `采用模板是幂等的且重复采用返回既有角色`() {
        val tenantId = TestTenants.IDENTITY_A
        val token = loginAsRoleManager(tenantId)

        val first = postJson("/api/identity/roles/adopt-template", adoptBody(BuiltinRoleTemplates.TENANT_ADMIN),
            accessToken = token, tenantId = tenantId)
        assertEquals(200, first.status, first.contentAsString)
        assertEquals(true, read<Boolean>(first, "$.data.adopted"))
        val roleId = readString(first, "$.data.roleId")
        assertEquals("tenant-admin", readString(first, "$.data.roleCode"))

        // 幂等：不新建、不报错（入驻事件重复投递 / 界面重复点击都是常态）
        val second = postJson("/api/identity/roles/adopt-template", adoptBody(BuiltinRoleTemplates.TENANT_ADMIN),
            accessToken = token, tenantId = tenantId)
        assertEquals(200, second.status)
        assertEquals(false, read<Boolean>(second, "$.data.adopted"))
        assertEquals(roleId, readString(second, "$.data.roleId"))
        assertEquals(1, countRows("t_role_$tenantId", "code = 'tenant-admin'"))
        assertEquals(
            0,
            countRows("t_role_resource_$tenantId", "role_id = $roleId"),
            "引用态不落码快照（本表另有本类前置数据 ROLE_MANAGER 的本地码，因此按角色行过滤）",
        )
    }

    @Test
    fun `采用不存在的模板返回可区分的业务码`() {
        val tenantId = TestTenants.IDENTITY_A
        val token = loginAsRoleManager(tenantId)

        val response = postJson("/api/identity/roles/adopt-template", adoptBody("tpl.does-not-exist"),
            accessToken = token, tenantId = tenantId)
        assertEquals(400, response.status)
        assertEquals(10020, read<Int>(response, "$.code"), "ROLE_TEMPLATE_NOT_FOUND（与「角色不存在」刻意分开）")
        assertTrue(readString(response, "$.msg").contains("tpl.does-not-exist"))
    }

    // ── RM4：角色目录 ───────────────────────────────────────────────────────

    /**
     * 引用态角色的**有效码与本地码必须同时给出**。
     *
     * 这是 ADR-0008 §3 的直接产物：事故的表现就是"界面上这个管理员没有任何权限"，
     * 而真实情况是"权限不在库里，在解析期现算"。
     */
    @Test
    fun `RM4 引用态角色同时给出有效码与空本地码`() {
        val tenantId = TestTenants.IDENTITY_A
        val token = loginAsRoleManager(tenantId)
        val adopted = postJson("/api/identity/roles/adopt-template", adoptBody(BuiltinRoleTemplates.TENANT_ADMIN),
            accessToken = token, tenantId = tenantId)
        val roleId = readString(adopted, "$.data.roleId")

        val response = getJson("/api/identity/roles/$roleId", accessToken = token, tenantId = tenantId)
        assertEquals(200, response.status, response.contentAsString)

        val directory = resourceTree.bindable().codesOf(PermissionTier.TENANT)
        assertEquals("TEMPLATE_REF", readString(response, "$.data.resourceOrigin"))
        assertEquals(BuiltinRoleTemplates.TENANT_ADMIN, readString(response, "$.data.templateCode"))
        assertEquals(false, read<Boolean>(response, "$.data.templateMissing"))
        assertEquals(directory.sorted(), readList(response, "$.data.effectiveResourceCodes").sorted())
        assertEquals(emptyList(), readList(response, "$.data.localResourceCodes"), "引用态不落任何码快照")
        assertEquals("TEMPLATE_ALL_TENANT_CODES", readString(response, "$.data.effectiveCodeSource"))
        assertTrue(
            readString(response, "$.data.effectiveCodeSourceNote").contains("全部租户层码"),
            "来源标注要让前端能原样展示：${readString(response, "$.data.effectiveCodeSourceNote")}",
        )
        assertTrue(readList(response, "$.data.permissions").isNotEmpty(), "权限清单要带节点路径与名称给人看")

        // 列表接口与详情接口必须给出同一套结论（否则界面在不同页面上自相矛盾）。
        // 按 code 定位而不是取 data[0]：本类的前置数据里有别的角色，顺序不该进断言。
        val list = getJson("/api/identity/roles", accessToken = token, tenantId = tenantId)
        assertEquals(200, list.status)
        val listed = findRole(list, "tenant-admin")
        assertEquals(directory.sorted(), (listed["effectiveResourceCodes"] as List<*>).map { it.toString() }.sorted())
        assertEquals(emptyList<String>(), listed["localResourceCodes"])
        assertEquals("TEMPLATE_REF", listed["resourceOrigin"])
    }

    @Test
    fun `未知角色返回 ROLE_NOT_FOUND`() {
        val tenantId = TestTenants.IDENTITY_A
        val token = loginAsRoleManager(tenantId)
        val missing = numberedId(tenantId, 777)

        val read = getJson("/api/identity/roles/$missing", accessToken = token, tenantId = tenantId)
        assertEquals(400, read.status)
        assertEquals(10011, read<Int>(read, "$.code"))

        val write = postJson("/api/identity/roles/$missing/retire", "{}", accessToken = token, tenantId = tenantId)
        assertEquals(400, write.status)
        assertEquals(10011, read<Int>(write, "$.code"))
    }

    // ── 定制 / 恢复（TC3 / PC5） ─────────────────────────────────────────────

    @Test
    fun `改引用态角色的权限必须确认否则 400`() {
        val tenantId = TestTenants.IDENTITY_A
        val token = loginAsRoleManager(tenantId)
        val roleId = readString(
            postJson("/api/identity/roles/adopt-template", adoptBody(BuiltinRoleTemplates.TENANT_ADMIN),
                accessToken = token, tenantId = tenantId),
            "$.data.roleId",
        )

        // 不带确认：400 + 说明这是一次"脱离模板"的状态迁移（不是笼统的"参数错误"）
        val refused = postJson(
            "/api/identity/roles/$roleId/resources/change",
            """{"localResourceCodes":["identity:role:manage"]}""",
            accessToken = token,
            tenantId = tenantId,
        )
        assertEquals(400, refused.status)
        assertEquals(90008, read<Int>(refused, "$.code"), "INVARIANT_VIOLATED")
        assertTrue(readString(refused, "$.msg").contains("引用态"))

        // 带确认：转定制态，本地码落库
        val changed = postJson(
            "/api/identity/roles/$roleId/resources/change",
            """{"localResourceCodes":["identity:role:manage","identity:role:read"],"confirmDetachFromTemplate":true}""",
            accessToken = token,
            tenantId = tenantId,
        )
        assertEquals(200, changed.status, changed.contentAsString)
        assertEquals(null, read<Any?>(changed, "$.data"), "无载荷的成功 data 为 null（不是空对象）")

        val view = getJson("/api/identity/roles/$roleId", accessToken = token, tenantId = tenantId)
        assertEquals("TEMPLATE_CUSTOMIZED", readString(view, "$.data.resourceOrigin"))
        assertEquals(
            listOf("identity:role:manage", "identity:role:read").sorted(),
            readList(view, "$.data.localResourceCodes").sorted(),
        )
        assertEquals("LOCAL", readString(view, "$.data.effectiveCodeSource"))
        assertEquals(
            resourceTree.bindable().codesOf(PermissionTier.TENANT).size - 2,
            readList(view, "$.data.templateDiff.removed").size,
            "定制后「比全集少了哪些码」必须算得出来（界面据此展示已脱离跟随）",
        )

        // 恢复默认：回到引用态、覆盖被丢弃
        val restored = postJson("/api/identity/roles/$roleId/template/restore", "{}",
            accessToken = token, tenantId = tenantId)
        assertEquals(200, restored.status, restored.contentAsString)
        val after = getJson("/api/identity/roles/$roleId", accessToken = token, tenantId = tenantId)
        assertEquals("TEMPLATE_REF", readString(after, "$.data.resourceOrigin"))
        assertEquals(emptyList(), readList(after, "$.data.localResourceCodes"))
        assertEquals(0, countRows("t_role_resource_$tenantId", "role_id = $roleId"), "恢复默认要把覆盖扔掉")
    }

    // ── 退役 / 重启（TC4 / TC5） ────────────────────────────────────────────

    @Test
    fun `自建角色可退役重启而内置角色被拒`() {
        val tenantId = TestTenants.IDENTITY_A
        val token = loginAsRoleManager(tenantId)

        // 自建角色（无生效授予）可以退役
        val roleId = TenantContext.runWith(tenantId) {
            defineRoleHandler.handle(
                DefineRoleCmd(name = "临时角色", code = "TEMP_ROLE", localResourceCodes = setOf("identity:role:read")),
            ).roleId
        }
        val retired = postJson("/api/identity/roles/$roleId/retire", "{}", accessToken = token, tenantId = tenantId)
        assertEquals(200, retired.status, retired.contentAsString)

        val retiredView = getJson("/api/identity/roles/$roleId", accessToken = token, tenantId = tenantId)
        assertEquals(RoleStatus.RETIRED.name, readString(retiredView, "$.data.status"))
        assertEquals(emptyList(), readList(retiredView, "$.data.effectiveResourceCodes"), "退役角色不产生权限")
        assertNotNull(readString(retiredView, "$.data.retiredNote"), "退役要在读模型里说清楚")

        val revived = postJson("/api/identity/roles/$roleId/revive", "{}", accessToken = token, tenantId = tenantId)
        assertEquals(200, revived.status)
        assertEquals(
            RoleStatus.ACTIVE.name,
            readString(getJson("/api/identity/roles/$roleId", accessToken = token, tenantId = tenantId), "$.data.status"),
        )

        // 内置角色不可退役（它是租户里唯一的自举入口）
        val adminId = readString(
            postJson("/api/identity/roles/adopt-template", adoptBody(BuiltinRoleTemplates.TENANT_ADMIN),
                accessToken = token, tenantId = tenantId),
            "$.data.roleId",
        )
        val refused = postJson("/api/identity/roles/$adminId/retire", "{}", accessToken = token, tenantId = tenantId)
        assertEquals(400, refused.status)
        assertEquals(90008, read<Int>(refused, "$.code"))
        assertTrue(readString(refused, "$.msg").contains("内置角色不可退役"))
    }

    // ── 权限接线 ────────────────────────────────────────────────────────────

    /**
     * `identity:role:read` 与 `identity:role:manage` 是**两个**码：只有读码能读、不能写。
     *
     * 同时验证"别的模块的码不是万能通行证"：只持有 `identity:account:read` 的员工
     * 连读角色目录都不行（权限码之间不存在隐含关系）。
     */
    @Test
    fun `读码与写码是分开的`() {
        val tenantId = TestTenants.IDENTITY_A
        val accountId = register(DEFAULT_PHONE)
        TenantContext.runWith(tenantId) {
            defineRoleHandler.handle(
                DefineRoleCmd(name = "只读者", code = "ROLE_READER", localResourceCodes = setOf("identity:role:read")),
            )
        }
        staffDirectory.employ(
            accountId = accountId,
            tenantId = tenantId,
            employeeId = numberedId(tenantId, EMPLOYEE_SEQUENCE),
            roleCodes = setOf("ROLE_READER"),
        )
        val token = loginAccessToken(DEFAULT_PHONE)

        assertEquals(200, getJson("/api/identity/roles", accessToken = token, tenantId = tenantId).status)
        assertEquals(200, getJson("/api/identity/role-templates", accessToken = token, tenantId = tenantId).status)

        val denied = postJson("/api/identity/roles/adopt-template", adoptBody(BuiltinRoleTemplates.TENANT_ADMIN),
            accessToken = token, tenantId = tenantId)
        assertEquals(403, denied.status, "写端点要 identity:role:manage")

        // 另一个码（账号只读）不是通行证
        val other = register(SECOND_PHONE)
        TenantContext.runWith(tenantId) {
            defineRoleHandler.handle(
                DefineRoleCmd(name = "账号只读", code = "ACCOUNT_READER", localResourceCodes = setOf("identity:account:read")),
            )
        }
        staffDirectory.employ(
            accountId = other,
            tenantId = tenantId,
            employeeId = numberedId(tenantId, EMPLOYEE_SEQUENCE + 1),
            roleCodes = setOf("ACCOUNT_READER"),
        )
        val otherToken = loginAccessToken(SECOND_PHONE)
        assertEquals(
            403,
            getJson("/api/identity/roles", accessToken = otherToken, tenantId = tenantId).status,
            "identity:account:read 不是角色目录的读码",
        )
    }

    /** 无令牌 ⇒ 401（端点不得是"未登录也能探测到存在"的形态）。 */
    @Test
    fun `无令牌访问读端点返回 401`() {
        assertEquals(401, getJson("/api/identity/roles", tenantId = TestTenants.IDENTITY_A).status)
        assertEquals(401, getJson("/api/identity/role-templates", tenantId = TestTenants.IDENTITY_A).status)
    }

    // ── 辅助 ────────────────────────────────────────────────────────────────

    /**
     * 造一个"在租户里持有 `identity:role:read` + `identity:role:manage` 的员工"并返回令牌。
     *
     * 刻意用**自建角色**而不是采用 `tpl.tenant-admin`：本类是端点契约测试，
     * 造数据越少牵动被测对象越好（否则"采用幂等"用例会因为前置数据已经采用过而失真）。
     */
    private fun loginAsRoleManager(tenantId: Long): String {
        val accountId = register(DEFAULT_PHONE)
        TenantContext.runWith(tenantId) {
            defineRoleHandler.handle(
                DefineRoleCmd(
                    name = "角色管理员",
                    code = "ROLE_MANAGER",
                    localResourceCodes = setOf("identity:role:read", "identity:role:manage"),
                ),
            )
        }
        staffDirectory.employ(
            accountId = accountId,
            tenantId = tenantId,
            employeeId = numberedId(tenantId, EMPLOYEE_SEQUENCE),
            roleCodes = setOf("ROLE_MANAGER"),
        )
        return loginAccessToken(DEFAULT_PHONE)
    }

    private fun adoptBody(templateCode: String) = """{"templateCode":"$templateCode"}"""

    /** 在 RM4 列表里按 `roleCode` 取一个角色（展平成 field → value）。 */
    private fun findRole(response: MockHttpServletResponse, roleCode: String): Map<String, Any?> {
        val all: List<Map<String, Any?>> = read(response, "$.data")
        return all.single { it["roleCode"] == roleCode }
    }

    /** 在 RM3 响应里按 `templateCode` 取一条模板，展平成 field → value 便于逐字段断言。 */
    private fun findTemplate(response: MockHttpServletResponse, templateCode: String): Map<String, Any?> {
        val all: List<Map<String, Any?>> = read(response, "$.data")
        return all.single { it["templateCode"] == templateCode }
    }

    private companion object {

        /** 员工序号（与其它用例错开，避免"同名员工"互撞）。 */
        const val EMPLOYEE_SEQUENCE = 41

        /** 第二个测试手机号（保留号段内）。 */
        const val SECOND_PHONE = "13999990042"
    }
}
