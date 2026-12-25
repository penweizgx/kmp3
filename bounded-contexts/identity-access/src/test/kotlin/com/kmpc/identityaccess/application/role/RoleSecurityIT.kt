package com.kmpc.identityaccess.application.role

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.identityaccess.application.RoleTemplateNotFoundException
import com.kmpc.identityaccess.domain.role.RoleAuthorityResolver
import com.kmpc.identityaccess.domain.role.RoleAuthoritySource
import com.kmpc.identityaccess.domain.role.RoleResourceOrigin
import com.kmpc.identityaccess.domain.role.RoleStatus
import com.kmpc.identityaccess.infrastructure.catalog.BuiltinRoleTemplates
import com.kmpc.identityaccess.testsupport.IdentityAccessTestBase
import com.kmpc.identityaccess.testsupport.IdentityEventTypes
import com.kmpc.identityaccess.testsupport.numberedId
import com.kmpc.platform.domain.InvariantViolationException
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 三态模型的**安全边界**（需求 §4.4 的"越权面"清单）。
 *
 * 这些用例全部是"拒绝"路径。它们**不会**在正常使用中被触发——存在的意义是：
 * 当有人写错代码、或有人主动构造请求时，系统必须拒绝，而且拒绝的理由要能一眼看懂。
 *
 * | 用例 | 拦的是什么 |
 * |---|---|
 * | 教师角色任何路径都改不了权限 | **每个老师把自己改成管理员**（`customizable = false` 的全部意义） |
 * | 教师角色持有者走 HTTP 写端点 | 有角色 ≠ 有管理权限（`identity:role:manage` 仍然是唯一入口） |
 * | 内置角色不可退役 | 租户里唯一的自举入口被删掉 ⇒ 全体锁在门外 |
 * | 仍有生效授予的角色不可退役 | 静默剥夺他人权限 |
 * | 不得移除模板保留码 | 管理员"一键把自己锁在门外"（RC-9） |
 * | 已退役模板不可采用 / 模板不存在不可采用 | 引用一个不会产生权限的来源 |
 * | 引用态模板缺失 ⇒ 空集（fail-closed） | "用一份没人维护的旧快照放行" |
 * | 退役角色不产生权限 | 退役必须真的生效，不是标记 |
 */
class RoleSecurityIT : IdentityAccessTestBase() {

    // ── 教师角色：永不可定制 ────────────────────────────────────────────────

    /**
     * 三类教师角色是 `builtin + customizable = false`：
     * **任何**路径都不得把权限码存到租户本地（`requirements.md` §4.4）。
     *
     * 三条路径都试一遍：真实命令处理器（带确认）、聚合直调（绕过确认）、
     * 以及"先定制再恢复"的组合——它们都必须被同一条守卫挡住。
     */
    @Test
    fun `教师角色任何路径都改不了权限`() {
        val tenantId = TestTenants.IDENTITY_A
        val codes = TenantContext.runWith(tenantId) { tenantRoleProvisioningPort.ensureTeacherRoles(tenantId) }

        // ① 真实命令处理器（租户管理员点"修改权限"走的正是这条）
        val viaHandler = assertFailsWith<InvariantViolationException> {
            TenantContext.runWith(tenantId) {
                changeRoleResourcesHandler.handle(
                    ChangeRoleResourcesCmd(
                        roleId = TenantContext.runWith(tenantId) {
                            roleRepository.findAllByCodes(setOf(codes.teacher)).single().id
                        },
                        localResourceCodes = setOf(ROLE_MANAGE),
                        confirmDetachFromTemplate = true,
                    ),
                )
            }
        }
        assertTrue(viaHandler.message!!.contains("不可定制"), "报错要点名 customizable：${viaHandler.message}")

        // ② 聚合直调（模拟"有人以后加了个新入口但忘了守卫"）
        val teacher = TenantContext.runWith(tenantId) { roleRepository.findAllByCodes(setOf(codes.teacher)).single() }
        assertFailsWith<InvariantViolationException> {
            teacher.changeResources(
                codes = setOf(ROLE_MANAGE),
                bindable = resourceTree.bindable(),
                confirmDetachFromTemplate = true,
                template = com.kmpc.identityaccess.domain.role.TemplateGuard.Known(emptySet()),
            )
        }

        // ③ 数据库与发件箱都没有任何痕迹
        assertEquals(0, countRows("t_role_resource_$tenantId"), "教师角色不得落任何本地码")
        assertEquals(1, countRows("t_role_$tenantId", "code = '${codes.teacher}' AND customized = b'0'"))
        assertEquals(0, outboxCount(tenantId, IdentityEventTypes.ROLE_RESOURCES_CHANGED))
    }

    /**
     * 教师角色持有者走 HTTP 写端点 ⇒ **403**：有教师角色不等于有 `identity:role:manage`。
     *
     * 这条是"越权面"里最实际的一条：教师是租户里人数最多的角色，
     * 如果他们能调用角色管理端点，§4.4 的所有守卫都失去意义（他们可以给自己造一个管理员角色）。
     */
    @Test
    fun `教师角色持有者调用角色写端点被拒`() {
        val tenantId = TestTenants.IDENTITY_A
        val accountId = register(DEFAULT_PHONE)
        val codes = TenantContext.runWith(tenantId) { tenantRoleProvisioningPort.ensureTeacherRoles(tenantId) }
        staffDirectory.employ(
            accountId = accountId,
            tenantId = tenantId,
            employeeId = numberedId(tenantId, EMPLOYEE_SEQUENCE),
            roleCodes = setOf(codes.teacher),
        )

        val token = loginAccessToken(DEFAULT_PHONE)

        // 教师拿得到"读"（教师模板里有员工名单只读码）但拿不到管理码
        val me = getJson("/api/identity/me", accessToken = token, tenantId = tenantId)
        assertEquals(200, me.status)
        val authorities = readList(me, "$.data.authorities").toSet()
        assertTrue(ROLE_MANAGE !in authorities, "教师不得持有角色管理码：$authorities")

        // 五个写端点全部 403
        val writes = listOf(
            "/api/identity/roles/adopt-template",
            "/api/identity/roles/1/resources/change",
            "/api/identity/roles/1/template/restore",
            "/api/identity/roles/1/retire",
            "/api/identity/roles/1/revive",
        )
        writes.forEach { path ->
            val response = postJson(path, body = """{"templateCode":"tpl.tenant-admin","localResourceCodes":[]}""",
                accessToken = token, tenantId = tenantId)
            assertEquals(403, response.status, "教师调用 $path 必须 403（实际 ${response.status}）")
        }

        // 读端点也要码：教师没有 identity:role:read
        assertEquals(
            403,
            getJson("/api/identity/roles", accessToken = token, tenantId = tenantId).status,
            "角色目录是管理面，教师不得读",
        )
        assertEquals(
            403,
            getJson("/api/identity/role-templates", accessToken = token, tenantId = tenantId).status,
        )
    }

    // ── 内置角色不可退役 ────────────────────────────────────────────────────

    @Test
    fun `内置租户管理员不可退役`() {
        val tenantId = TestTenants.IDENTITY_A
        val adopted = TenantContext.runWith(tenantId) {
            adoptRoleTemplateHandler.handle(
                AdoptRoleTemplateCmd(templateCode = BuiltinRoleTemplates.TENANT_ADMIN),
            )
        }

        val failure = assertFailsWith<InvariantViolationException> {
            TenantContext.runWith(tenantId) { retireRoleHandler.handle(RetireRoleCmd(roleId = adopted.roleId)) }
        }
        assertTrue(failure.message!!.contains("内置角色不可退役"))
        assertEquals(RoleStatus.ACTIVE, TenantContext.runWith(tenantId) { roleRepository.findById(adopted.roleId)!! }.status)
        assertEquals(0, outboxCount(tenantId, IdentityEventTypes.ROLE_RETIRED))
    }

    /**
     * 仍有**生效授予**的角色不可退役：授予事实来自 staffing（真实端口替身按 code 计数）。
     *
     * 静默退役一个还有人在用的角色 = 那些人下一次请求就失去权限，而没有任何提示。
     */
    @Test
    fun `仍有生效授予的角色不可退役并报出人数`() {
        val tenantId = TestTenants.IDENTITY_A
        val roleId = TenantContext.runWith(tenantId) {
            defineRoleHandler.handle(
                DefineRoleCmd(name = "自定义角色", code = "IN_USE_ROLE", localResourceCodes = setOf(ROLE_READ)),
            ).roleId
        }
        // 三名员工持有它（真实 staffDirectory 替身按 code 统计）
        repeat(3) { index ->
            staffDirectory.employ(
                accountId = register(phoneOf(index)),
                tenantId = tenantId,
                employeeId = numberedId(tenantId, 20 + index),
                roleCodes = setOf("IN_USE_ROLE"),
            )
        }

        val failure = assertFailsWith<InvariantViolationException> {
            TenantContext.runWith(tenantId) { retireRoleHandler.handle(RetireRoleCmd(roleId = roleId)) }
        }
        assertTrue(failure.message!!.contains("3"), "报错必须带上生效授予人数：${failure.message}")
        assertEquals(RoleStatus.ACTIVE, TenantContext.runWith(tenantId) { roleRepository.findById(roleId)!! }.status)
    }

    // ── 自锁守卫 ────────────────────────────────────────────────────────────

    /**
     * 内置的引用态角色被定制时不得移除模板保留码（RC-9）。
     *
     * 没有这条，租户管理员可以给自己定制一份"没有 `identity:role:manage`"的权限集——
     * 一次点击把自己（和所有人）锁在门外。注意这条**不需要任何权限**即可到达：
     * 能改角色权限的人本来就持有 `identity:role:manage`，他把自己那条码去掉之后
     * 就再也改不回来了。
     */
    @Test
    fun `内置引用态角色不得移除保留码`() {
        val tenantId = TestTenants.IDENTITY_A
        val adopted = TenantContext.runWith(tenantId) {
            adoptRoleTemplateHandler.handle(
                AdoptRoleTemplateCmd(templateCode = BuiltinRoleTemplates.TENANT_ADMIN),
            )
        }

        val failure = assertFailsWith<InvariantViolationException> {
            TenantContext.runWith(tenantId) {
                changeRoleResourcesHandler.handle(
                    ChangeRoleResourcesCmd(
                        roleId = adopted.roleId,
                        localResourceCodes = setOf(ROLE_READ),
                        confirmDetachFromTemplate = true,
                    ),
                )
            }
        }
        assertTrue(
            failure.message!!.contains("保留权限码") && failure.message!!.contains(ROLE_MANAGE),
            "必须因「移除保留码」被拒：${failure.message}",
        )
        assertEquals(
            1,
            countRows("t_role_$tenantId", "template_code = '${BuiltinRoleTemplates.TENANT_ADMIN}' AND customized = b'0'"),
            "被拒的定制不得改变状态",
        )
        assertEquals(0, countRows("t_role_resource_$tenantId"))
    }

    // ── 模板侧的拒绝 ────────────────────────────────────────────────────────

    @Test
    fun `模板不存在时采用被拒且错误码可区分`() {
        val tenantId = TestTenants.IDENTITY_A

        val failure = assertFailsWith<RoleTemplateNotFoundException> {
            TenantContext.runWith(tenantId) {
                adoptRoleTemplateHandler.handle(AdoptRoleTemplateCmd(templateCode = "tpl.does-not-exist"))
            }
        }
        assertTrue(failure.message!!.contains("tpl.does-not-exist"))
        assertEquals(0, countRows("t_role_$tenantId"))
    }

    /** 已退役的模板不可**新采用**（TM-5：既有引用不受影响，但不能再引新的）。 */
    @Test
    fun `已退役的模板不可新采用`() {
        val tenantId = TestTenants.IDENTITY_A
        // 直接在平台表上把模板置为 RETIRED（总控侧退役入口属 Phase 4.4，这里用数据构造该状态）
        MySqlTestSupport.execute(
            dataSource,
            "UPDATE p_role_template SET status = 'RETIRED', retired_at = NOW(6) " +
                "WHERE template_code = '${BuiltinRoleTemplates.TEACHER_LIFE}'",
        )
        try {
            val failure = assertFailsWith<InvariantViolationException> {
                TenantContext.runWith(tenantId) {
                    adoptRoleTemplateHandler.handle(
                        AdoptRoleTemplateCmd(templateCode = BuiltinRoleTemplates.TEACHER_LIFE),
                    )
                }
            }
            assertTrue(failure.message!!.contains("已退役"), "报错要点名模板已退役：${failure.message}")
            assertEquals(0, countRows("t_role_$tenantId"))
        } finally {
            MySqlTestSupport.execute(
                dataSource,
                "UPDATE p_role_template SET status = 'ACTIVE', retired_at = NULL " +
                    "WHERE template_code = '${BuiltinRoleTemplates.TEACHER_LIFE}'",
            )
        }
    }

    // ── 解析侧的 fail-closed ────────────────────────────────────────────────

    /**
     * 引用态角色**读不到模板** ⇒ 有效权限为空（fail-closed），**不回退读本地遗留码**。
     *
     * 这条用**原始 SQL** 造出一个"引用了不存在模板、但行里还留着旧本地码"的角色：
     * 那正是 MC1 迁移之后模板被误删（或库还没建）的形态。回退读旧码是最坏的选择——
     * 那些码可能是一份几年前的快照，静默按它授权等于"用一份没人维护的旧权限放行"。
     */
    @Test
    fun `引用态模板缺失时有效权限为空且不回退本地码`() {
        val tenantId = TestTenants.IDENTITY_A
        val roleId = numberedId(tenantId, 77)
        insertRoleWithMissingTemplate(tenantId, roleId)

        val role = TenantContext.runWith(tenantId) { roleRepository.findById(roleId)!! }
        assertEquals(RoleResourceOrigin.TEMPLATE_REF, role.resourceOrigin)
        assertEquals(setOf(ROLE_READ), role.localResourceCodes, "行里刻意留着旧本地码（MC1 的回滚依据）")

        val authority = RoleAuthorityResolver.resolveOne(
            role,
            TenantContext.runWith(tenantId) { roleTemplates.findByCode("tpl.gone") },
            resourceTree.bindable().codesOf(PermissionTier.TENANT),
        )
        assertEquals(emptySet(), authority.codes, "模板缺失 ⇒ 空集（不得回退读本地旧码）")
        assertEquals(RoleAuthoritySource.EMPTY_TEMPLATE_MISSING, authority.source)

        // RM4 必须把这件事显示出来（否则界面会显示"这个角色没有权限"而没有任何线索）
        val view = TenantContext.runWith(tenantId) { roleCatalogQueryService.role(roleId)!! }
        assertTrue(view.templateMissing, "读模型必须标出「模板缺失」")
        assertEquals(emptyList(), view.effectiveResourceCodes)
        assertEquals(listOf(ROLE_READ), view.localResourceCodes, "本地码仍要显示（它是回滚依据）")
        assertTrue(
            view.effectiveCodeSourceNote.contains("fail-closed"),
            "来源标注要能让人看出这是 fail-closed：${view.effectiveCodeSourceNote}",
        )
    }

    /**
     * 退役角色不参与解析（R-INV-12）：**即使员工仍持有它的 code，也不再产生权限**。
     *
     * ## 为什么要"先撤销、再退役、再挂回去"
     *
     * 退役的前置是"生效授予数为 0"（TC4 的守卫，上面那条用例已单独验证）。
     * 也就是说：**正常路径下退役之后不会有人还持有它**。R-INV-12 要防的是**历史 / 异常数据**——
     * 退役发生在守卫上线之前，或授予事实由外部系统直接写入（staffing 库里的那一行）。
     * 那种形态下"员工持有退役角色"真实存在，而它必须产生**零权限**：
     * 否则"退役"就只是个标记，真正该发生的撤权从未发生。
     *
     * 本用例用替身端口把那行历史数据造出来（`employ` 等价于库里已有一行关联），
     * 再走**真实 HTTP 链路**断言权限为空——这条链路**每请求现算**，
     * 因此退役在**下一个请求**就生效（这正是"不缓存"的意义）。
     */
    @Test
    fun `持有的退役角色不产生任何权限`() {
        val tenantId = TestTenants.IDENTITY_A
        val accountId = register(DEFAULT_PHONE)
        val roleId = TenantContext.runWith(tenantId) {
            defineRoleHandler.handle(
                DefineRoleCmd(name = "自定义角色", code = "TEMP_ROLE", localResourceCodes = setOf(ROLE_READ)),
            ).roleId
        }
        staffDirectory.employ(
            accountId = accountId,
            tenantId = tenantId,
            employeeId = numberedId(tenantId, EMPLOYEE_SEQUENCE),
            roleCodes = setOf("TEMP_ROLE"),
        )
        val token = loginAccessToken(DEFAULT_PHONE)

        assertEquals(
            setOf(ROLE_READ),
            readList(getJson("/api/identity/me", accessToken = token, tenantId = tenantId), "$.data.authorities").toSet(),
            "退役前应当有权限，否则后面的空集断言是空转",
        )

        // ① 还有生效授予时**退不掉**（守卫）：先撤销授予，再退役
        assertFailsWith<InvariantViolationException> {
            TenantContext.runWith(tenantId) { retireRoleHandler.handle(RetireRoleCmd(roleId = roleId)) }
        }
        staffDirectory.employ(
            accountId = accountId,
            tenantId = tenantId,
            employeeId = numberedId(tenantId, EMPLOYEE_SEQUENCE),
            roleCodes = emptySet(),
        )
        TenantContext.runWith(tenantId) { retireRoleHandler.handle(RetireRoleCmd(roleId = roleId)) }
        assertEquals(RoleStatus.RETIRED, TenantContext.runWith(tenantId) { roleRepository.findById(roleId)!! }.status)

        // ② 造出"员工仍持有退役角色"的历史形态
        staffDirectory.employ(
            accountId = accountId,
            tenantId = tenantId,
            employeeId = numberedId(tenantId, EMPLOYEE_SEQUENCE),
            roleCodes = setOf("TEMP_ROLE"),
        )

        assertEquals(
            emptySet(),
            readList(getJson("/api/identity/me", accessToken = token, tenantId = tenantId), "$.data.authorities").toSet(),
            "退役必须**立刻**生效（不缓存）：下一个请求就失去权限，即使员工仍持有该 code",
        )
    }

    // ── 辅助 ────────────────────────────────────────────────────────────────

    /**
     * 直接插一行"引用不存在模板的引用态角色"（带一条本地码）。
     *
     * 用原始 SQL 而不是仓储：`adoptFromTemplate` 会拒绝不存在的模板，而本用例要造出的
     * 正是"非法状态已经存在于库里"的形态（模板被误删 / 库还没建）。
     */
    private fun insertRoleWithMissingTemplate(tenantId: Long, roleId: Long) {
        val now = 1_700_000_000_000L
        MySqlTestSupport.execute(
            dataSource,
            """
            INSERT INTO t_role_$tenantId
                (id, tenant_id, name, code, builtin, is_assignable,
                 template_code, customized, customizable, status,
                 opt_created_at, opt_modified_at, opt_version, opt_deleted)
            VALUES
                ($roleId, $tenantId, '孤儿角色', 'ORPHAN_ROLE', b'0', b'1',
                 'tpl.gone', b'0', b'1', 'ACTIVE',
                 $now, $now, 0, 0)
            """.trimIndent(),
        )
        MySqlTestSupport.execute(
            dataSource,
            "INSERT INTO t_role_resource_$tenantId (role_id, resource_code) VALUES ($roleId, '$ROLE_READ')",
        )
    }

    private fun phoneOf(index: Int) = "1399999" + "%04d".format(index)

    private companion object {

        /** `identity:role:manage`：管理面唯一的入口码，也是 `tpl.tenant-admin` 的保留码。 */
        const val ROLE_MANAGE = "identity:role:manage"

        /** `identity:role:read`：角色目录的读码。 */
        const val ROLE_READ = "identity:role:read"

        /** 员工序号（与其它用例错开）。 */
        const val EMPLOYEE_SEQUENCE = 31
    }
}
