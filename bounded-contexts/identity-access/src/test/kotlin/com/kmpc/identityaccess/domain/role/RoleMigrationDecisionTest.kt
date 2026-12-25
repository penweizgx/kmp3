package com.kmpc.identityaccess.domain.role

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.platform.domain.InvariantViolationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * MC1 判定的**纯域单测**（不启动 Spring、不连库）。
 *
 * ## 为什么这几条必须先用单测钉死
 *
 * IT 里的判定断言（`RoleTemplateMigrationMC1IT`）要连真实 MySQL 才能跑，跑一次十几秒；
 * 而本文件的每一条都是"分支走错就会静默撤权"的那种判据——它们值得有**最快**的回归保护：
 * 判成引用态而本地码其实超出模板 ⇒ 静默撤权；判成定制态而本地码其实被模板覆盖 ⇒
 * 该跟随模板的角色永远停在快照上（病根复发）。两者都是"没有报错"的失败。
 */
class RoleMigrationDecisionTest {

    private val roleManage = "identity:role:manage"
    private val accountRead = "identity:account:read"
    private val accountManage = "identity:account:manage"
    private val employeeList = "staff:employee:list"

    private val bindable = BindablePermissions(
        tenantCodes = setOf(roleManage, accountRead, accountManage, employeeList),
        platformCodes = setOf("tenant:onboarding:manage"),
    )

    /** `tpl.tenant-admin`：规则式全集（不存码），保留码 `identity:role:manage`。 */
    private val adminTemplate = RoleTemplate.define(
        templateCode = "tpl.tenant-admin",
        roleCode = "tenant-admin",
        name = "租户管理员",
        description = null,
        tier = PermissionTier.TENANT,
        tenantUsable = true,
        tenantCustomizable = true,
        isAssignable = true,
        source = TemplateSource.BUILTIN,
        codeSet = RoleTemplateCodeSet.AllTenantCodes,
        retainedCodes = setOf(roleManage),
        bindable = bindable,
    )

    /** `tpl.teacher`：显式最小集、**不可定制**（三类教师角色）。 */
    private val teacherTemplate = RoleTemplate.define(
        templateCode = "tpl.teacher",
        roleCode = "teacher",
        name = "老师",
        description = null,
        tier = PermissionTier.TENANT,
        tenantUsable = true,
        tenantCustomizable = false,
        isAssignable = false,
        source = TemplateSource.BUILTIN,
        codeSet = RoleTemplateCodeSet.Explicit(setOf(employeeList)),
        retainedCodes = emptySet(),
        bindable = bindable,
    )

    /** 目录里当前全部租户层码（`AllTenantCodes` 形态的"模板码"就是它）。 */
    private val tenantCodes = setOf(roleManage, accountRead, accountManage, employeeList)

    @Test
    fun `本地码是模板码的子集时判为引用态`() {
        // 存量管理员的快照少了目录新增的两条码（真实场景：ADR-0008 的 `org:node:config-*`）
        val admin = legacyRole(
            code = "tenant-admin",
            localCodes = setOf(roleManage, accountRead),
            builtin = true,
            customizable = true,
        )

        val decision = admin.migrationDecision(adminTemplate, tenantCodes)

        val migrate = assertIs<RoleMigrationDecision.Migrate>(decision)
        assertEquals("tpl.tenant-admin", migrate.templateCode)
        assertEquals(RoleResourceOrigin.TEMPLATE_REF, migrate.resultingOrigin)
        assertEquals(
            setOf(roleManage, accountRead),
            migrate.keptLocalCodes,
            "本地码必须原样保留（引用态下不参与解析，仅作回滚依据，MG-3）",
        )
        assertEquals(
            null,
            admin.templateCode,
            "migrationDecision 是**纯**判定：dry-run 走它，绝不能改状态",
        )
    }

    @Test
    fun `本地码含模板没有的码且可定制时判为定制态`() {
        val admin = legacyRole(
            code = "tenant-admin",
            // 租户手工补过码：`account:manage` 是全集形态下也在目录里的，因此换用显式模板来测
            localCodes = setOf(roleManage),
            builtin = true,
            customizable = true,
        )

        // 显式最小集模板：本地码里有一条它没有的 ⇒ ⊄ ⇒ 定制态（权限逐字不变）
        val explicit = RoleTemplate.define(
            templateCode = "tpl.teacher",
            roleCode = "tenant-admin",
            name = "老师",
            description = null,
            tier = PermissionTier.TENANT,
            tenantUsable = true,
            tenantCustomizable = true,
            isAssignable = false,
            source = TemplateSource.BUILTIN,
            codeSet = RoleTemplateCodeSet.Explicit(setOf(employeeList)),
            retainedCodes = emptySet(),
            bindable = bindable,
        )

        val decision = admin.migrationDecision(explicit, tenantCodes)

        val migrate = assertIs<RoleMigrationDecision.Migrate>(decision)
        assertEquals(RoleResourceOrigin.TEMPLATE_CUSTOMIZED, migrate.resultingOrigin)
        assertEquals(setOf(roleManage), migrate.keptLocalCodes)
    }

    @Test
    fun `不可定制的角色本地码超出模板时判为不迁移`() {
        val teacher = legacyRole(
            code = "teacher",
            localCodes = setOf(employeeList, accountRead),
            builtin = true,
            customizable = false,
        )

        val decision = teacher.migrationDecision(teacherTemplate, tenantCodes)

        val skip = assertIs<RoleMigrationDecision.Skip>(decision)
        assertEquals(RoleMigrationSkipReason.NOT_CUSTOMIZABLE_EXTRA_CODES, skip.reason)
        assertTrue(
            skip.detail.contains(accountRead),
            "理由必须点名那条超出模板的码（运维要据此决定补模板还是别的处置）：${skip.detail}",
        )
    }

    @Test
    fun `落定只改两列且本地码逐字保留`() {
        val admin = legacyRole(
            code = "tenant-admin",
            localCodes = setOf(roleManage, accountRead),
            builtin = true,
            customizable = true,
        )

        val decision = admin.migrateToTemplate(adminTemplate, tenantCodes)

        assertEquals(RoleMigrationDecision.Migrate::class, decision::class)
        assertEquals("tpl.tenant-admin", admin.templateCode)
        assertEquals(false, admin.customized)
        assertEquals(RoleResourceOrigin.TEMPLATE_REF, admin.resourceOrigin)
        assertEquals(
            setOf(roleManage, accountRead),
            admin.localResourceCodes,
            "迁移不得删本地码：它们是回滚依据（MG-3）",
        )
    }

    @Test
    fun `已带模板引用的角色不是 MC1 的候选`() {
        val adopted = Role.adoptFromTemplate(
            roleId = 1L,
            tenantId = 9000601L,
            template = adminTemplate,
        )
        assertEquals(RoleResourceOrigin.TEMPLATE_REF, adopted.resourceOrigin, "前提：确实是引用态角色")

        val failure = assertFailsWith<InvariantViolationException> {
            adopted.migrationDecision(adminTemplate, tenantCodes)
        }
        assertTrue(failure.message!!.contains("已带模板引用"), "报错要点明是幂等前置：${failure.message}")
    }

    @Test
    fun `非内置角色不是 MC1 的候选`() {
        val selfMade = legacyRole(
            code = "tenant-admin",
            localCodes = setOf(accountRead),
            builtin = false,
            customizable = true,
        )

        val failure = assertFailsWith<InvariantViolationException> {
            selfMade.migrationDecision(adminTemplate, tenantCodes)
        }
        assertTrue(failure.message!!.contains("内置"), "报错要点明判据是 builtin：${failure.message}")
    }

    /**
     * 传错模板必须**响亮拒绝**（UC-M-01 异常流程的"不猜测"）。
     *
     * 把 `tpl.tenant-admin` 硬塞给教师角色，等于让这个老师**立刻拥有全部租户层码**——
     * 一次静默的提权；反过来把它塞给一个不相关的角色则是一次静默的撤权。
     */
    @Test
    fun `模板与角色 code 不一致时拒绝迁移`() {
        val teacher = legacyRole(
            code = "teacher",
            localCodes = setOf(employeeList),
            builtin = true,
            customizable = false,
        )

        val failure = assertFailsWith<InvariantViolationException> {
            teacher.migrationDecision(adminTemplate, tenantCodes)
        }
        assertTrue(failure.message!!.contains("不一致"), "报错要点名 roleCode 不一致：${failure.message}")
    }

    @Test
    fun `不迁移时聚合状态一字未动`() {
        val teacher = legacyRole(
            code = "teacher",
            localCodes = setOf(employeeList, accountRead),
            builtin = true,
            customizable = false,
        )

        teacher.migrateToTemplate(teacherTemplate, tenantCodes)

        assertEquals(null, teacher.templateCode, "跳过的角色必须保持自建态（＝今天的行为，MG-1）")
        assertEquals(false, teacher.customized)
        assertEquals(RoleResourceOrigin.LOCAL, teacher.resourceOrigin)
        assertEquals(setOf(employeeList, accountRead), teacher.localResourceCodes)
    }

    /**
     * **两个消费方必须给出同一套码**（`RoleTemplate.currentCodes` 是唯一表达）。
     *
     * 解析路径取的是"当前有效权限"，MC1 取的是"判定引用态/定制态的依据"。
     * 两处一旦分叉，表现是**迁移报告说"权限没变"而实际变了**（或反过来静默撤权），
     * 而且不会有任何报错——所以这条断言是这套设计的守卫，不是重复。
     */
    @Test
    fun `模板当前码集合与解析路径逐条一致`() {
        val role = legacyRole(
            code = "tenant-admin",
            localCodes = setOf(roleManage),
            builtin = true,
            customizable = true,
        ).also { it.migrateToTemplate(adminTemplate, tenantCodes) }

        val resolved = RoleAuthorityResolver.resolveOne(role, adminTemplate, tenantCodes)

        assertEquals(tenantCodes, adminTemplate.currentCodes(tenantCodes))
        assertEquals(resolved.codes, adminTemplate.currentCodes(tenantCodes))
        assertEquals(RoleAuthoritySource.TEMPLATE_ALL_TENANT_CODES, resolved.source)

        val teacher = legacyRole(
            code = "teacher",
            localCodes = setOf(employeeList),
            builtin = true,
            customizable = false,
        ).also { it.migrateToTemplate(teacherTemplate, tenantCodes) }
        val teacherResolved = RoleAuthorityResolver.resolveOne(teacher, teacherTemplate, tenantCodes)

        assertEquals(setOf(employeeList), teacherTemplate.currentCodes(tenantCodes))
        assertEquals(teacherResolved.codes, teacherTemplate.currentCodes(tenantCodes))
        assertEquals(RoleAuthoritySource.TEMPLATE_DECLARED, teacherResolved.source)
    }

    /** 造一个"存量快照式内置角色"：`builtin = true` ∧ `templateCode = null`（迁移前形态）。 */
    private fun legacyRole(
        code: String,
        localCodes: Set<String>,
        builtin: Boolean,
        customizable: Boolean,
    ): Role = Role.define(
        roleId = 1L,
        tenantId = 9000601L,
        name = "存量角色",
        code = code,
        localResourceCodes = localCodes,
        bindable = bindable,
        builtin = builtin,
        customizable = customizable,
    )
}
