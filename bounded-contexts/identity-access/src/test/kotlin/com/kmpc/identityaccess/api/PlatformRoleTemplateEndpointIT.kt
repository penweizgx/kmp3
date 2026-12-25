package com.kmpc.identityaccess.api

import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.identityaccess.infrastructure.autoconfigure.IdentityAccessAutoConfiguration
import com.kmpc.identityaccess.testsupport.IdentityAccessTestBase
import com.kmpc.identityaccess.testsupport.numberedId
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 总控侧角色模板管理端点（PC1~PC4 + RM2）的端到端验收。
 *
 * ## 这一组用例守的三条线
 *
 * 1. **授权先于业务**：五个端点都先做平台身份判定，不是平台管理员一律 403；而且 403 发生在
 *    **参数校验之前**（用空 body 调 retire 也必须是 403，而不是 400）——否则端点就成了
 *    "未授权也能探测请求形状/数据是否存在"的探针。
 * 2. **`p_role_template` 是平台表**：端点**不读租户上下文**，因此不接收 `X-Tenant-Id`
 *    （本文件所有成功用例都不带租户头）；写操作只在平台表上发生一次，不发租户事件。
 * 3. **清单是 RM2 的完整口径**：含退役行与 `PLATFORM` 层、按 `templateCode` 升序、无分页；
 *    `EXPLICIT` 与 `ALL_TENANT_CODES` 两种形态的 `codeSetSource` / `permissions` 都要能区分。
 *
 * ## 为什么这些断言要看**落库 + 发件箱**而不只看 HTTP
 *
 * 端点的 200 只说明"聚合没抛异常"。模板是**平台级事实**，它有没有真的写进 `p_role_template`、
 * PE1~PE4 有没有真的进 `p_outbox_event`（而不是租户发件箱）、退役后行有没有被保留（T-INV-10），
 * 这三件事只有回查数据库才能证明。
 */
class PlatformRoleTemplateEndpointIT : IdentityAccessTestBase() {

    @Test
    fun `非平台账号调模板端点一律 403 且拒绝先于参数校验`() {
        val accountId = register(DEFAULT_PHONE)
        staffDirectory.employ(
            accountId = accountId,
            tenantId = TestTenants.IDENTITY_A,
            employeeId = numberedId(TestTenants.IDENTITY_A, EMPLOYEE_SEQUENCE),
            roleCodes = emptySet(),
        )
        val token = loginAccessToken(DEFAULT_PHONE)
        assertNull(platformOperatorDirectory.operatorIdOf(accountId), "前提：这个账号没有平台授权行")

        val listDenied = getJson("/api/identity/platform/role-templates", accessToken = token)
        assertEquals(403, listDenied.status, "总控端点必须 fail-closed：${listDenied.contentAsString}")
        assertEquals(ErrorCode.ACCESS_DENIED.code, read<Number>(listDenied, "$.code").toInt())

        // 用一个**不存在**的模板标识 + 无权：必须是 403（授权在业务之前），不能因为这个标识
        // 查不到而先报 10020 —— 否则未授权方就能用端点当"模板是否存在"的探针
        val retireDenied = postJson(
            "/api/identity/platform/role-templates/retire",
            """{"templateCode":"tpl.not-exist"}""",
            accessToken = token,
        )
        assertEquals(403, retireDenied.status, "授权必须先于参数校验：${retireDenied.contentAsString}")
        assertEquals(ErrorCode.ACCESS_DENIED.code, read<Number>(retireDenied, "$.code").toInt())
    }

    @Test
    fun `无令牌调模板端点返回 401`() {
        assertEquals(401, getJson("/api/identity/platform/role-templates").status)
        assertEquals(
            401,
            postJson(
                "/api/identity/platform/role-templates/define",
                """{"templateCode":"tpl.x","roleCode":"x","name":"x","tier":"TENANT",""" +
                    """"tenantUsable":true,"tenantCustomizable":false,"isAssignable":true}""",
            ).status,
            "未认证是 401，与「已认证但非平台管理员」的 403 必须能区分",
        )
    }

    @Test
    fun `平台管理员定义模板后清单里能读到完整字段且只发一条 PE1`() {
        val before = platformOutboxCount(IdentityAccessAutoConfiguration.ROLE_TEMPLATE_DEFINED_TYPE)
        val token = platformOperatorToken()

        val defined = postJson(
            "/api/identity/platform/role-templates/define",
            """{"templateCode":"tpl.ops.reader","roleCode":"ops-reader","name":"运营只读",
               "description":"总控定义的只读模板","tier":"TENANT",
               "tenantUsable":true,"tenantCustomizable":false,"isAssignable":true,
               "resourceCodes":["identity:role:read"],"retainedCodes":[]}""",
            accessToken = token,
        )
        assertEquals(200, defined.status, defined.contentAsString)
        assertEquals(0, read<Number>(defined, "$.code").toInt())
        assertEquals("ok", readString(defined, "$.msg"))
        assertNull(read<Any?>(defined, "$.data"), "写端点返回 data = null（与 RoleController 同形）")

        assertEquals(
            before + 1,
            platformOutboxCount(IdentityAccessAutoConfiguration.ROLE_TEMPLATE_DEFINED_TYPE),
            "一次 define 只发一条 PE1",
        )
        assertEquals(1L, countRows("p_role_template", "template_code = 'tpl.ops.reader' AND source = 'MANUAL'"))

        val list = listTemplates(token)
        val base = entryOf(list, "tpl.ops.reader")
        assertEquals("ops-reader", readString(list, "$base.roleCode"))
        assertEquals("运营只读", readString(list, "$base.name"))
        assertEquals("总控定义的只读模板", readString(list, "$base.description"))
        assertEquals("TENANT", readString(list, "$base.tier"))
        assertEquals(true, read<Boolean>(list, "$base.tenantUsable"))
        assertEquals(false, read<Boolean>(list, "$base.tenantCustomizable"))
        assertEquals(true, read<Boolean>(list, "$base.isAssignable"))
        assertEquals("MANUAL", readString(list, "$base.source"))
        assertEquals("ACTIVE", readString(list, "$base.status"))
        assertEquals("EXPLICIT", readString(list, "$base.codeSetKind"))
        assertEquals("DECLARED", readString(list, "$base.codeSetSource"))
        assertEquals("总控声明的一份固定清单", readString(list, "$base.codeSetSourceNote"))
        assertEquals(listOf("identity:role:read"), readList(list, "$base.permissions[*].permissionCode"))
        assertFalse(read<Boolean>(list, "$base.permissions[0].missingInCatalog"), "identity:role:read 在目录里")
        assertTrue(readString(list, "$base.permissions[0].nodeName").isNotBlank(), "渲染需要节点名")
        assertTrue(readString(list, "$base.permissions[0].nodePath").isNotBlank(), "渲染需要节点路径")
    }

    @Test
    fun `清单包含出厂规则式模板且权限码是目录里全部租户层码`() {
        val token = platformOperatorToken()
        val list = listTemplates(token)

        val base = entryOf(list, BUILTIN_TENANT_ADMIN)
        assertEquals("ALL_TENANT_CODES", readString(list, "$base.codeSetKind"))
        assertEquals("ALL_TENANT_CODES_FROM_CATALOG", readString(list, "$base.codeSetSource"))
        assertEquals("全部租户层码（随目录变化）", readString(list, "$base.codeSetSourceNote"))
        assertEquals("BUILTIN", readString(list, "$base.source"))
        assertEquals(
            resourceTree.permissionCodesOfTier(PermissionTier.TENANT).sorted(),
            readList(list, "$base.permissions[*].permissionCode").sorted(),
            "规则式全集的码必须查询期现算：等于目录里 tier = TENANT 的全部码",
        )

        // 清单顺序是契约的一部分（前端不做二次排序也能稳定渲染）
        val codes = readList(list, "$.data[*].templateCode")
        assertEquals(codes.sorted(), codes, "RM2 按 templateCode 升序、无分页")
    }

    @Test
    fun `修订模板后清单反映新名称且整条命令只发一条 PE2`() {
        val token = platformOperatorToken()
        defineOpsReader(token)
        val before = platformOutboxCount(IdentityAccessAutoConfiguration.ROLE_TEMPLATE_REVISED_TYPE)

        val revised = postJson(
            "/api/identity/platform/role-templates/revise",
            """{"templateCode":"tpl.ops.reader","name":"运营只读（新）","description":null,
               "tenantUsable":true,"tenantCustomizable":false,"isAssignable":true,
               "resourceCodes":["identity:role:read","identity:role:manage"]}""",
            accessToken = token,
        )
        assertEquals(200, revised.status, revised.contentAsString)
        assertEquals(
            before + 1,
            platformOutboxCount(IdentityAccessAutoConfiguration.ROLE_TEMPLATE_REVISED_TYPE),
            "组合命令（展示字段 + 码集合）只发一条 PE2",
        )

        val list = listTemplates(token)
        val base = entryOf(list, "tpl.ops.reader")
        assertEquals("运营只读（新）", readString(list, "$base.name"))
        assertEquals(
            listOf("identity:role:manage", "identity:role:read"),
            readList(list, "$base.permissions[*].permissionCode"),
            "码集合已整体替换（升序）",
        )
    }

    @Test
    fun `退役与重启走完整三态且行不被物理删除`() {
        val token = platformOperatorToken()
        defineOpsReader(token)
        val retiredBefore = platformOutboxCount(IdentityAccessAutoConfiguration.ROLE_TEMPLATE_RETIRED_TYPE)

        val retired = postJson(
            "/api/identity/platform/role-templates/retire",
            """{"templateCode":"tpl.ops.reader"}""",
            accessToken = token,
        )
        assertEquals(200, retired.status, retired.contentAsString)
        assertEquals(1L, countRows("p_role_template", "template_code = 'tpl.ops.reader' AND status = 'RETIRED'"))
        assertEquals(
            "RETIRED",
            readString(listTemplates(token), "${entryOf(listTemplates(token), "tpl.ops.reader")}.status"),
            "退役模板仍留在清单里（TM-5：既有引用要继续解析）",
        )
        assertEquals(
            retiredBefore + 1,
            platformOutboxCount(IdentityAccessAutoConfiguration.ROLE_TEMPLATE_RETIRED_TYPE),
            "一次 retire 只发一条 PE3",
        )

        // 重复退役不静默成功：90008（T-INV-9）
        val retireAgain = postJson(
            "/api/identity/platform/role-templates/retire",
            """{"templateCode":"tpl.ops.reader"}""",
            accessToken = token,
        )
        assertEquals(400, retireAgain.status)
        assertEquals(ErrorCode.INVARIANT_VIOLATED.code, read<Number>(retireAgain, "$.code").toInt())

        val revived = postJson(
            "/api/identity/platform/role-templates/revive",
            """{"templateCode":"tpl.ops.reader"}""",
            accessToken = token,
        )
        assertEquals(200, revived.status, revived.contentAsString)
        assertEquals(1L, countRows("p_role_template", "template_code = 'tpl.ops.reader' AND status = 'ACTIVE'"))
        assertEquals(
            "ACTIVE",
            readString(listTemplates(token), "${entryOf(listTemplates(token), "tpl.ops.reader")}.status"),
        )
    }

    @Test
    fun `唯一性冲突按标识与 roleCode 分开报 10021 与 10012`() {
        val token = platformOperatorToken()
        defineOpsReader(token)
        // 先退役再重复定义：退役不是删除，标识与 roleCode 都不能复用（T-INV-10）
        postJson(
            "/api/identity/platform/role-templates/retire",
            """{"templateCode":"tpl.ops.reader"}""",
            accessToken = token,
        )

        val duplicatedCode = postJson(
            "/api/identity/platform/role-templates/define",
            """{"templateCode":"tpl.ops.reader","roleCode":"ops-reader-2","name":"重复标识","tier":"TENANT",
               "tenantUsable":true,"tenantCustomizable":false,"isAssignable":true,"resourceCodes":[]}""",
            accessToken = token,
        )
        assertEquals(400, duplicatedCode.status)
        assertEquals(ErrorCode.ROLE_TEMPLATE_CODE_ALREADY_EXISTS.code, read<Number>(duplicatedCode, "$.code").toInt())

        val duplicatedRoleCode = postJson(
            "/api/identity/platform/role-templates/define",
            """{"templateCode":"tpl.ops.other","roleCode":"ops-reader","name":"重复角色码","tier":"TENANT",
               "tenantUsable":true,"tenantCustomizable":false,"isAssignable":true,"resourceCodes":[]}""",
            accessToken = token,
        )
        assertEquals(400, duplicatedRoleCode.status)
        assertEquals(ErrorCode.ROLE_CODE_ALREADY_EXISTS.code, read<Number>(duplicatedRoleCode, "$.code").toInt())
    }

    @Test
    fun `出厂模板改码集合被拒（BUILTIN 与 ALL_TENANT_CODES 两种形态）`() {
        val token = platformOperatorToken()

        // EXPLICIT 形态的出厂模板：source=BUILTIN ⇒ 码集合不可改（T-INV-8）
        val builtinDenied = postJson(
            "/api/identity/platform/role-templates/revise",
            """{"templateCode":"$BUILTIN_TEACHER","name":"教师","description":null,
               "tenantUsable":true,"tenantCustomizable":false,"isAssignable":false,
               "resourceCodes":["identity:role:read"]}""",
            accessToken = token,
        )
        assertEquals(400, builtinDenied.status, builtinDenied.contentAsString)
        assertEquals(ErrorCode.INVARIANT_VIOLATED.code, read<Number>(builtinDenied, "$.code").toInt())
        assertTrue(
            readString(builtinDenied, "$.msg").contains("出厂模板"),
            "报错要点名 source=BUILTIN：${builtinDenied.contentAsString}",
        )

        // 规则式全集形态：根本没有"可改的码"（T-INV-11）
        val allTenantDenied = postJson(
            "/api/identity/platform/role-templates/revise",
            """{"templateCode":"$BUILTIN_TENANT_ADMIN","name":"租户管理员","description":null,
               "tenantUsable":true,"tenantCustomizable":true,"isAssignable":true,
               "resourceCodes":["identity:role:read"]}""",
            accessToken = token,
        )
        assertEquals(400, allTenantDenied.status, allTenantDenied.contentAsString)
        assertEquals(ErrorCode.INVARIANT_VIOLATED.code, read<Number>(allTenantDenied, "$.code").toInt())
        assertTrue(
            readString(allTenantDenied, "$.msg").contains("ALL_TENANT_CODES"),
            "报错要点名形态：${allTenantDenied.contentAsString}",
        )
    }

    @Test
    fun `操作不存在的模板返回 10020`() {
        val token = platformOperatorToken()

        val missing = postJson(
            "/api/identity/platform/role-templates/retire",
            """{"templateCode":"tpl.not-exist"}""",
            accessToken = token,
        )
        assertEquals(400, missing.status)
        assertEquals(ErrorCode.ROLE_TEMPLATE_NOT_FOUND.code, read<Number>(missing, "$.code").toInt())
    }

    // ── 夹具 ────────────────────────────────────────────────────────────────

    /** 登记 + 授予平台管理员 + 登录，返回访问令牌（**不带** `X-Tenant-Id`）。 */
    private fun platformOperatorToken(): String {
        val accountId = register(DEFAULT_PHONE)
        grantPlatformOperator(accountId)
        return loginAccessToken(DEFAULT_PHONE)
    }

    private fun listTemplates(token: String): org.springframework.mock.web.MockHttpServletResponse {
        val list = getJson("/api/identity/platform/role-templates", accessToken = token)
        assertEquals(200, list.status, list.contentAsString)
        return list
    }

    /** 在清单里定位某个模板，返回它的 JsonPath 前缀（`$.data[3]`）。 */
    private fun entryOf(
        response: org.springframework.mock.web.MockHttpServletResponse,
        templateCode: String,
    ): String {
        val codes = readList(response, "$.data[*].templateCode")
        val index = codes.indexOf(templateCode)
        assertTrue(index >= 0, "清单里必须有 $templateCode（实际：$codes）")
        return "$.data[$index]"
    }

    private fun defineOpsReader(token: String) {
        val defined = postJson(
            "/api/identity/platform/role-templates/define",
            """{"templateCode":"tpl.ops.reader","roleCode":"ops-reader","name":"运营只读",
               "tier":"TENANT","tenantUsable":true,"tenantCustomizable":false,"isAssignable":true,
               "resourceCodes":["identity:role:read"]}""",
            accessToken = token,
        )
        assertEquals(200, defined.status, defined.contentAsString)
    }

    private companion object {

        const val EMPLOYEE_SEQUENCE = 41

        /** 出厂模板：规则式全集形态（`AllTenantCodes`）。 */
        const val BUILTIN_TENANT_ADMIN = "tpl.tenant-admin"

        /** 出厂模板：显式最小集形态（`source = BUILTIN`）。 */
        const val BUILTIN_TEACHER = "tpl.teacher"
    }
}
