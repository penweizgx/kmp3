package com.kmpc.identityaccess.domain.role

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.platform.domain.InvariantViolationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 角色**三态**（引用态 / 定制态 / 自建态）的纯单测（不启动 Spring、不连库）。
 *
 * ## 为什么这一组用例必须存在（而不只是靠 IT 覆盖）
 *
 * 三态的守卫几乎全是"拒绝"：不许把教师角色改成可定制、不许在模板缺失时定制、
 * 不许把保留码从租户管理员手里拿掉。这些拒绝路径在真实系统里**永远不会被触发**——
 * 它们正是用来在"有人写错代码/构造恶意请求"时拦住的。因此它们的正确性只能靠
 * 直接喂给聚合构造出的状态来验证。
 *
 * 覆盖：TC1 采用、TC3 定制（含确认参数、自锁守卫、模板缺失 fail-closed）、
 * PC5 恢复默认、TC4/TC5 退役重启，以及 R-INV-4/5/6/9/10 的守卫。
 */
class RoleTemplateStateTest {

    private val read = "identity:account:read"
    private val manage = "identity:role:manage"
    private val list = "staff:employee:list"

    private val bindable = BindablePermissions(
        tenantCodes = setOf(read, manage, list),
        platformCodes = setOf("tenant:onboarding:manage"),
    )

    // ── TC1 采用模板 ────────────────────────────────────────────────────────

    @Test
    fun `采用模板建出引用态角色且本地码为空`() {
        val role = Role.adoptFromTemplate(ROLE_ID, TENANT_ID, tenantAdminTemplate())

        assertEquals(tenantAdminTemplate().roleCode, role.code, "code 从模板的 roleCode 拷贝")
        assertEquals("租户管理员", role.name, "name 从模板拷贝（真业务读取，不只是展示）")
        assertEquals(RoleResourceOrigin.TEMPLATE_REF, role.resourceOrigin)
        assertTrue(role.isTemplateReferenced)
        assertEquals(emptySet(), role.localResourceCodes, "引用态不得落任何码快照（R-INV-4）")
        assertEquals(TENANT_ADMIN_TEMPLATE_CODE, role.templateCode)
        assertEquals(true, role.customizable, "租户管理员可定制（否则新增码到不了存量租户）")
        assertEquals(
            true,
            role.builtin,
            "builtin **派生自模板 source**（BUILTIN ⇒ 内置角色）：它保护的是角色本体不可退役（RC-10）",
        )

        val event = role.pendingEvents.single() as RoleDefinedEvt
        assertEquals(RoleResourceOrigin.TEMPLATE_REF, event.resourceOrigin)
        assertEquals(emptySet(), event.localResourceCodes, "事件携带的是本地码，引用态为空集")
        assertEquals(TENANT_ADMIN_TEMPLATE_CODE, event.templateCode)
        assertEquals(RoleStatus.ACTIVE, role.status)
    }

    /**
     * 教师角色：`customizable` 与 `isAssignable` 从模板拷贝，且**任何路径都改不了**。
     *
     * 这是 §4.4 的安全面：`builtin = true` 却 `customizable = true` 的教师角色
     * 等于"每个老师都能把自己改成管理员"。
     */
    /**
     * `builtin` 由模板 `source` 派生，而不是调用方给的（AD-6）。
     *
     * `BUILTIN`（代码声明的出厂模板）⇒ 内置角色（本体不可退役）；
     * `MANUAL`（总控后台维护的模板）⇒ 租户采用出来的就是普通角色，可退役。
     * 这条把"客户端不能自造内置角色"从"调用方自觉"变成**类型上的不可能**：
     * 工厂签名里根本没有这个参数可传。
     */
    @Test
    fun `builtin 派生自模板来源而不是入参`() {
        assertEquals(true, Role.adoptFromTemplate(ROLE_ID, TENANT_ID, tenantAdminTemplate()).builtin)

        val manual = RoleTemplate.define(
            templateCode = MANUAL_TEMPLATE_CODE,
            roleCode = "custom-role",
            name = "总控定义的租户角色",
            tier = PermissionTier.TENANT,
            tenantUsable = true,
            tenantCustomizable = true,
            isAssignable = true,
            source = TemplateSource.MANUAL,
            codeSet = RoleTemplateCodeSet.Explicit(setOf(manage)),
            bindable = bindable,
        )
        val adopted = Role.adoptFromTemplate(ROLE_ID, TENANT_ID, manual)
        assertEquals(false, adopted.builtin, "MANUAL 模板采用出来的是普通角色（可退役）")
        // 可退役的证明：退役不抛异常（内置角色走这条会抛）
        adopted.retire(java.time.Instant.EPOCH, activeGrants = 0)
        assertEquals(RoleStatus.RETIRED, adopted.status)
    }

    @Test
    fun `采用教师模板得到 builtin 且不可定制的角色`() {
        val role = Role.adoptFromTemplate(ROLE_ID, TENANT_ID, teacherTemplate())

        assertEquals(true, role.builtin)
        assertEquals(false, role.customizable)
        assertEquals(false, role.isAssignable, "教师角色只能通过加入班级获得")
        assertEquals(RoleResourceOrigin.TEMPLATE_REF, role.resourceOrigin)
    }

    @Test
    fun `已退役的模板不可再采用但已引用的不受影响`() {
        val template = tenantAdminTemplate()
        template.retire(java.time.Instant.EPOCH)

        val failure = assertFailsWith<InvariantViolationException> {
            Role.adoptFromTemplate(ROLE_ID, TENANT_ID, template)
        }
        assertTrue(failure.message!!.contains("已退役"))
    }

    @Test
    fun `不面向租户的模板不可采用`() {
        val template = RoleTemplate.define(
            templateCode = "tpl.platform-ops",
            roleCode = "PLATFORM_OPS",
            name = "平台运营",
            tier = PermissionTier.PLATFORM,
            tenantUsable = false,
            tenantCustomizable = false,
            isAssignable = false,
            source = TemplateSource.BUILTIN,
            codeSet = RoleTemplateCodeSet.Explicit(setOf("tenant:onboarding:manage")),
            bindable = bindable,
        )

        val failure = assertFailsWith<InvariantViolationException> {
            Role.adoptFromTemplate(ROLE_ID, TENANT_ID, template)
        }
        assertTrue(failure.message!!.contains("不面向租户"), "报错要点名 tenantUsable：${failure.message}")
    }

    // ── TC3 定制（引用态 → 定制态）──────────────────────────────────────────

    @Test
    fun `引用态改码必须显式确认脱离模板`() {
        val role = Role.adoptFromTemplate(ROLE_ID, TENANT_ID, tenantAdminTemplate())
        role.pullPendingEvents()

        val failure = assertFailsWith<InvariantViolationException> {
            role.changeResources(setOf(read, manage), bindable, template = known(manage))
        }
        assertTrue(
            failure.message!!.contains("引用态"),
            "报错要说明这是一次状态迁移而不是普通改码：${failure.message}",
        )
        assertEquals(RoleResourceOrigin.TEMPLATE_REF, role.resourceOrigin, "被拒的调用不得改动状态")
        assertTrue(role.pendingEvents.isEmpty())
    }

    @Test
    fun `确认后引用态转定制态并发 TE2`() {
        val role = Role.adoptFromTemplate(ROLE_ID, TENANT_ID, tenantAdminTemplate())
        role.pullPendingEvents()

        role.changeResources(
            codes = setOf(read, manage),
            bindable = bindable,
            confirmDetachFromTemplate = true,
            template = known(manage),
        )

        assertEquals(RoleResourceOrigin.TEMPLATE_CUSTOMIZED, role.resourceOrigin)
        assertEquals(setOf(manage, read), role.localResourceCodes)
        assertEquals(true, role.customized)

        val event = role.pendingEvents.single() as RoleResourcesChangedEvt
        assertEquals(RoleResourceOrigin.TEMPLATE_CUSTOMIZED, event.resourceOrigin)
        assertEquals(true, event.customized)
        assertEquals(TENANT_ADMIN_TEMPLATE_CODE, event.templateCode, "定制后仍记得自己来自哪个模板（可回退）")
    }

    /**
     * **自锁守卫**（R-INV-10 / RC-9）：内置的引用态角色不得移除模板的保留码。
     *
     * 没有这条，租户管理员可以给自己定制一份"没有 `identity:role:manage`"的权限集——
     * 一次点击把自己（和所有人）锁在门外，而这条路径**不需要任何权限**即可到达。
     */
    @Test
    fun `内置引用态角色不得移除模板保留码`() {
        val role = Role.adoptFromTemplate(ROLE_ID, TENANT_ID, tenantAdminTemplate())
        role.pullPendingEvents()

        val failure = assertFailsWith<InvariantViolationException> {
            role.changeResources(
                codes = setOf(read),
                bindable = bindable,
                confirmDetachFromTemplate = true,
                template = known(manage),
            )
        }
        assertTrue(failure.message!!.contains("保留权限码"), "报错要点名自锁守卫：${failure.message}")
        assertTrue(failure.message!!.contains(manage), "报错要列出被移除的码：${failure.message}")
        assertEquals(RoleResourceOrigin.TEMPLATE_REF, role.resourceOrigin)
    }

    /** 保留码**仍在**时定制应当通过（守卫只拦"移除"，不拦"改动的自由"）。 */
    @Test
    fun `保留码仍在时内置角色可以定制`() {
        val role = Role.adoptFromTemplate(ROLE_ID, TENANT_ID, tenantAdminTemplate())
        role.pullPendingEvents()

        role.changeResources(
            codes = setOf(manage, list),
            bindable = bindable,
            confirmDetachFromTemplate = true,
            template = known(manage),
        )

        assertEquals(RoleResourceOrigin.TEMPLATE_CUSTOMIZED, role.resourceOrigin)
        assertEquals(setOf(manage, list), role.localResourceCodes)
    }

    /**
     * **模板缺失 ⇒ 拒绝定制**（fail-closed）。
     *
     * 拿不到模板就不知道它的保留码，也就无法判定这次改动会不会把本租户锁在门外。
     * "信息不足时拒绝"与解析路径的 fail-closed 同向。
     */
    @Test
    fun `模板行缺失时拒绝定制`() {
        val role = Role.adoptFromTemplate(ROLE_ID, TENANT_ID, tenantAdminTemplate())
        role.pullPendingEvents()

        val failure = assertFailsWith<InvariantViolationException> {
            role.changeResources(
                codes = setOf(read, manage),
                bindable = bindable,
                confirmDetachFromTemplate = true,
                template = TemplateGuard.Missing,
            )
        }
        assertTrue(failure.message!!.contains("fail-closed"))
        assertEquals(RoleResourceOrigin.TEMPLATE_REF, role.resourceOrigin)
    }

    /** 反向一致性：自建态拿到模板事实 ⇒ 拒绝（说明调用方把角色认错了）。 */
    @Test
    fun `自建态不得携带模板事实`() {
        val role = Role.define(ROLE_ID, TENANT_ID, "自定义角色", "CUSTOM_ROLE", setOf(read), bindable)

        assertFailsWith<InvariantViolationException> {
            role.changeResources(setOf(read, manage), bindable, template = known(manage))
        }
    }

    /** 引用态角色拿到默认的 `NotReferenced` ⇒ 拒绝（忘了查模板会让自锁守卫整体失效）。 */
    @Test
    fun `引用态角色未提供模板事实时拒绝定制`() {
        val role = Role.adoptFromTemplate(ROLE_ID, TENANT_ID, tenantAdminTemplate())

        assertFailsWith<InvariantViolationException> {
            role.changeResources(setOf(read, manage), bindable, confirmDetachFromTemplate = true)
        }
    }

    /** 定制态的码集合与现值相同 ⇒ 拒绝（R-INV-9："有变化"守卫对定制态同样生效）。 */
    @Test
    fun `定制态权限未变化时拒绝`() {
        val role = Role.adoptFromTemplate(ROLE_ID, TENANT_ID, tenantAdminTemplate())
        role.changeResources(setOf(manage), bindable, confirmDetachFromTemplate = true, template = known(manage))
        role.pullPendingEvents()

        assertFailsWith<InvariantViolationException> {
            role.changeResources(setOf(manage), bindable, template = known(manage))
        }
        assertTrue(role.pendingEvents.isEmpty())
    }

    // ── PC5 恢复模板默认（定制态 → 引用态）──────────────────────────────────

    @Test
    fun `恢复模板默认清空本地码并发 TE3`() {
        val role = Role.adoptFromTemplate(ROLE_ID, TENANT_ID, tenantAdminTemplate())
        role.changeResources(setOf(manage, list), bindable, confirmDetachFromTemplate = true, template = known(manage))
        role.pullPendingEvents()

        role.restoreToTemplate()

        assertEquals(RoleResourceOrigin.TEMPLATE_REF, role.resourceOrigin)
        assertEquals(emptySet(), role.localResourceCodes, "恢复默认要把覆盖**扔掉**（不是留着作回滚）")

        val event = role.pendingEvents.single() as RoleRestoredToTemplateEvt
        assertEquals(TENANT_ADMIN_TEMPLATE_CODE, event.templateCode)
        assertEquals(role.code, event.code)
    }

    @Test
    fun `自建角色没有默认可回`() {
        val role = Role.define(ROLE_ID, TENANT_ID, "自定义角色", "CUSTOM_ROLE", setOf(read), bindable)

        val failure = assertFailsWith<InvariantViolationException> { role.restoreToTemplate() }
        assertTrue(failure.message!!.contains("自建"))
    }

    @Test
    fun `已是引用态时恢复默认被拒`() {
        val role = Role.adoptFromTemplate(ROLE_ID, TENANT_ID, tenantAdminTemplate())

        val failure = assertFailsWith<InvariantViolationException> { role.restoreToTemplate() }
        assertTrue(failure.message!!.contains("未发生变化"))
    }

    // ── TC4 / TC5 退役与重启 ────────────────────────────────────────────────

    @Test
    fun `退役发 TE4 且解析时被跳过`() {
        val role = Role.define(ROLE_ID, TENANT_ID, "自定义角色", "CUSTOM_ROLE", setOf(read), bindable)
        role.pullPendingEvents()

        role.retire(java.time.Instant.EPOCH, activeGrants = 0)

        assertEquals(RoleStatus.RETIRED, role.status)
        val event = role.pendingEvents.single() as RoleRetiredEvt
        assertEquals(RoleResourceOrigin.LOCAL, event.resourceOrigin)
        assertEquals(RoleAuthoritySource.RETIRED, resolveSourceOf(role), "退役角色不产生权限（R-INV-12）")
    }

    @Test
    fun `重启发 TE5 且重新参与解析`() {
        val role = Role.define(ROLE_ID, TENANT_ID, "自定义角色", "CUSTOM_ROLE", setOf(read), bindable)
        role.retire(java.time.Instant.EPOCH, activeGrants = 0)
        role.pullPendingEvents()

        role.revive()

        assertEquals(RoleStatus.ACTIVE, role.status)
        val event = role.pendingEvents.single() as RoleRevivedEvt
        assertEquals(RoleResourceOrigin.LOCAL, event.resourceOrigin)
        assertEquals(RoleAuthoritySource.LOCAL, resolveSourceOf(role))

        // 重复重启：不静默成功
        assertFailsWith<InvariantViolationException> { role.revive() }
    }

    // ── 引用态解析（三态与解析器的一致性）──────────────────────────────────

    /**
     * 引用态的**有效码来自模板**，即使行里还留着本地码（MC1 迁移后的形态）。
     *
     * 这条同时守住两件事：① 解析不读本地码（否则迁移后的角色会"按旧快照授权"）；
     * ② `rehydrate` 不校验 R-INV-4（否则迁移后的行**读不出来**）。
     */
    @Test
    fun `引用态即使行里留有本地码也按模板解析`() {
        val role = Role.rehydrate(
            roleId = ROLE_ID,
            tenantId = TENANT_ID,
            name = "租户管理员",
            code = "TENANT_ADMIN",
            localResourceCodes = setOf(list),
            builtin = true,
            isAssignable = true,
            customizable = true,
            templateCode = TENANT_ADMIN_TEMPLATE_CODE,
            customized = false,
            status = RoleStatus.ACTIVE,
            createdAt = java.time.Instant.EPOCH,
        )

        val authority = RoleAuthorityResolver.resolveOne(role, tenantAdminTemplate(), setOf(read, manage))
        assertEquals(setOf(read, manage), authority.codes, "引用态的有效码＝模板码，不是遗留的本地码")
        assertEquals(RoleAuthoritySource.TEMPLATE_ALL_TENANT_CODES, authority.source)
    }

    // ── 夹具 ────────────────────────────────────────────────────────────────

    /** 出厂租户管理员模板的等价物：规则式全集 + 保留码 `identity:role:manage`。 */
    private fun tenantAdminTemplate(): RoleTemplate = RoleTemplate.define(
        templateCode = TENANT_ADMIN_TEMPLATE_CODE,
        roleCode = "TENANT_ADMIN",
        name = "租户管理员",
        description = "租户内的全部租户层权限",
        tier = PermissionTier.TENANT,
        tenantUsable = true,
        tenantCustomizable = true,
        isAssignable = true,
        source = TemplateSource.BUILTIN,
        codeSet = RoleTemplateCodeSet.AllTenantCodes,
        retainedCodes = setOf(manage),
        bindable = bindable,
    )

    /** 教师模板的等价物：显式最小码 + 不可定制 + 不可手工授予。 */
    private fun teacherTemplate(): RoleTemplate = RoleTemplate.define(
        templateCode = TEACHER_TEMPLATE_CODE,
        roleCode = "TEACHER",
        name = "教师",
        tier = PermissionTier.TENANT,
        tenantUsable = true,
        tenantCustomizable = false,
        isAssignable = false,
        source = TemplateSource.BUILTIN,
        codeSet = RoleTemplateCodeSet.Explicit(setOf(list)),
        bindable = bindable,
    )

    private fun known(vararg retained: String) = TemplateGuard.Known(retained.toSet())

    private fun resolveSourceOf(role: Role): RoleAuthoritySource =
        RoleAuthorityResolver.resolveOne(role, null, emptySet()).source

    private companion object {

        /**
         * 出厂模板标识：**在领域层单测里写字符串字面量**（不引用 `BuiltinRoleTemplates`）。
         *
         * 那个对象在 infrastructure 包：领域层单测引用它会把
         * domain → infrastructure 的依赖写进测试字节码，而架构守卫守的正是这个方向。
         * 字面量的漂移风险由 `RoleTemplateRegistrarIT`（它读真实登记结果）兜住。
         */
        const val TENANT_ADMIN_TEMPLATE_CODE = "tpl.tenant-admin"

        /** 测试用的 MANUAL 模板标识（总控后台维护的模板，采用出来的是可退役的普通角色）。 */
        const val MANUAL_TEMPLATE_CODE = "tpl.custom-tenant-role"

        /** 见 [TENANT_ADMIN_TEMPLATE_CODE]。 */
        const val TEACHER_TEMPLATE_CODE = "tpl.teacher"

        /** 角色 id：保留号段内的普通正整数（本用例不落库，取号只为可读）。 */
        const val ROLE_ID = 2101L

        /** 租户 id 与 `docs/TESTING.md` 的保留号段一致（`90006xx`）。 */
        const val TENANT_ID = 9000601L
    }
}

/**
 * `RoleAuthorityResolver` 的纯单测（蓝图 §四 的四条分支 + fail-closed）。
 *
 * 它是**鉴权路径的核心**：这里判错的后果不是"某个界面显示不对"，
 * 而是"权限给多了"或"权限静默消失"。因此四条分支逐条测，且用**断言来源枚举**的方式
 * 让"走了哪条分支"变成可观测事实（否则"两个分支都返回同一个集合"时用例会假绿）。
 */
class RoleAuthorityResolverTest {

    private val read = "identity:account:read"
    private val manage = "identity:role:manage"
    private val list = "staff:employee:list"
    private val extra = "org:node:config-read"

    private val bindable = BindablePermissions(
        tenantCodes = setOf(read, manage, list, extra),
        platformCodes = emptySet(),
    )

    /** 目录里当前全部租户层码（应用层每请求从内存 `ResourceTree` 现取）。 */
    private val tenantCodes = setOf(read, manage, list, extra)

    /** 分支 1：退役角色被跳过——即使它带着码、即使模板也存在。 */
    @Test
    fun `分支一 退役角色不产生任何权限`() {
        val role = retired(selfBuilt(setOf(read, manage)))
        val authority = RoleAuthorityResolver.resolveOne(role, null, tenantCodes)

        assertEquals(emptySet(), authority.codes)
        assertEquals(RoleAuthoritySource.RETIRED, authority.source)
    }

    /** 分支 2：自建态（含未迁移的旧内置角色）继续按本地码解析＝升级前的行为。 */
    @Test
    fun `分支二 自建态按本地码解析`() {
        val role = selfBuilt(setOf(read, manage))
        val authority = RoleAuthorityResolver.resolveOne(role, null, tenantCodes)

        assertEquals(setOf(manage, read), authority.codes)
        assertEquals(RoleAuthoritySource.LOCAL, authority.source)
    }

    /** 分支 3：定制态按本地码解析（模板在不在都不影响）。 */
    @Test
    fun `分支三 定制态按本地码解析`() {
        val role = customized(setOf(read, list))
        val authority = RoleAuthorityResolver.resolveOne(role, explicitTemplate(setOf(read, manage, extra)), tenantCodes)

        assertEquals(setOf(list, read), authority.codes)
        assertEquals(RoleAuthoritySource.LOCAL, authority.source)
    }

    /** 分支 4a：引用态 + `Explicit` ⇒ 模板**声明的**码（与传入的目录全集无关）。 */
    @Test
    fun `分支四 引用态且显式码集合时取模板声明的码`() {
        val role = referenced()
        val authority = RoleAuthorityResolver.resolveOne(role, explicitTemplate(setOf(read, manage)), tenantCodes)

        assertEquals(setOf(manage, read), authority.codes, "不得混入目录里的其它码")
        assertEquals(RoleAuthoritySource.TEMPLATE_DECLARED, authority.source)
    }

    /**
     * 分支 4b：引用态 + `AllTenantCodes` ⇒ **传入的**目录全集。
     *
     * 与 4a 的对照是本用例的重点：两种形态必须走不同的来源，
     * 而"新码立刻生效"（A1）只对 4b 成立——它取的就是当次目录，而不是任何存量清单。
     */
    @Test
    fun `分支四 引用态且规则式全集时取当次目录的全部租户层码`() {
        val role = referenced()
        val allTenant = RoleTemplate.define(
            templateCode = "tpl.tenant-admin",
            roleCode = "TENANT_ADMIN",
            name = "租户管理员",
            tier = PermissionTier.TENANT,
            tenantUsable = true,
            tenantCustomizable = true,
            isAssignable = true,
            source = TemplateSource.BUILTIN,
            codeSet = RoleTemplateCodeSet.AllTenantCodes,
            retainedCodes = setOf(manage),
            bindable = bindable,
        )

        // 目录里**新加**了一条码（模拟"发布后多了一条带权限码的菜单"）
        val authority = RoleAuthorityResolver.resolveOne(role, allTenant, tenantCodes + "org:node:config-update")

        assertEquals(tenantCodes + "org:node:config-update", authority.codes)
        assertEquals(RoleAuthoritySource.TEMPLATE_ALL_TENANT_CODES, authority.source)
    }

    /**
     * fail-closed：引用态**模板缺失** ⇒ 空集 + WARN，**不回退读本地遗留码**。
     *
     * 这条是刻意的：MC1 迁移保留的旧码可能是一份几年前的快照，
     * 静默按它授权等于"用一份没人维护的旧权限放行"。
     */
    @Test
    fun `引用态模板缺失时返回空集且不回退本地码`() {
        // 行里留着 MC1 迁移的旧本地码，但 customized = false（引用态）
        val role = Role.rehydrate(
            roleId = 3001L,
            tenantId = 9000601L,
            name = "租户管理员",
            code = "TENANT_ADMIN",
            localResourceCodes = setOf(read, manage),
            builtin = true,
            isAssignable = true,
            customizable = true,
            templateCode = "tpl.tenant-admin",
            customized = false,
            status = RoleStatus.ACTIVE,
            createdAt = java.time.Instant.EPOCH,
        )

        val authority = RoleAuthorityResolver.resolveOne(role, template = null, tenantPermissionCodes = tenantCodes)

        assertEquals(emptySet(), authority.codes, "模板读不到 ⇒ 空集（不得回退读本地遗留码）")
        assertEquals(RoleAuthoritySource.EMPTY_TEMPLATE_MISSING, authority.source)
    }

    /**
     * 退役模板**仍可解析**（TM-5）：退役只关闭"新的采用"，不静默撤掉既有引用租户的权限。
     *
     * 这条守的是一个很隐蔽的破坏：如果解析看 `template.status`，
     * 一次模板退役就会让所有引用它的租户**瞬间零权限**，而模板退役本身是个管理动作。
     */
    @Test
    fun `引用态模板已退役时仍按模板码解析`() {
        val role = referenced()
        val template = explicitTemplate(setOf(read, manage))
        template.retire(java.time.Instant.EPOCH)

        val authority = RoleAuthorityResolver.resolveOne(role, template, tenantCodes)

        assertEquals(setOf(manage, read), authority.codes)
        assertEquals(RoleAuthoritySource.TEMPLATE_DECLARED, authority.source)
    }

    /**
     * **不做目录过滤**（刻意）：模板里一条已经不在目录里的码仍然产生 authority。
     *
     * 反过来（解析期过滤）会让权限**静默消失**，而多给一个没有 `@PreAuthorize` 消费点的码
     * 是无害的。这条用例把"别顺手加校验"钉在测试里。
     */
    @Test
    fun `模板里的码不做目录过滤`() {
        val role = referenced()
        // 让这条"目录里已消失的码"能通过模板定义的目录校验（那条校验发生在**定义期**，
        // 而解析期刻意不校验——本用例比的正是这两个时点的差别）
        val gone = "legacy:gone:code"
        val widerCatalog = BindablePermissions(tenantCodes = setOf(read, manage, gone), platformCodes = emptySet())
        val template = explicitTemplate(setOf(gone), bindable = widerCatalog)

        val authority = RoleAuthorityResolver.resolveOne(role, template, tenantCodes)

        assertEquals(setOf(gone), authority.codes)
    }

    /** 多个角色取并集，并且**有序**（稳定输出让审计与快照可比较）。 */
    @Test
    fun `多个角色取并集且有序`() {
        val resolved = RoleAuthorityResolver.resolve(
            roles = listOf(selfBuilt(setOf(list)), referenced(), customized(setOf(read))),
            templates = mapOf("tpl.tenant-admin" to explicitTemplate(setOf(manage))),
            tenantPermissionCodes = tenantCodes,
        )

        assertEquals(listOf(list, manage, read).sorted(), resolved.toList())
    }

    /** `referencedTemplateCodes` 只挑"参与解析的引用态角色"——多读与少读都是 bug。 */
    @Test
    fun `只有参与解析的引用态角色才需要模板行`() {
        val needed = RoleAuthorityResolver.referencedTemplateCodes(
            listOf(
                referenced(),                                      // 要
                customized(setOf(read)),                           // 不要（定制态）
                selfBuilt(setOf(read)),                            // 不要（自建态）
                retired(referenced()),                             // 不要（退役被跳过）
            ),
        )

        assertEquals(setOf("tpl.tenant-admin"), needed)
    }

    // ── 夹具 ────────────────────────────────────────────────────────────────

    private fun selfBuilt(codes: Set<String>): Role = Role.define(
        roleId = 3002L,
        tenantId = 9000601L,
        name = "自定义角色",
        code = "CUSTOM_ROLE",
        localResourceCodes = codes,
        bindable = bindable,
    )

    private fun referenced(): Role = Role.adoptFromTemplate(3003L, 9000601L, explicitTemplate(setOf(read)))

    private fun customized(codes: Set<String>): Role = Role.rehydrate(
        roleId = 3004L,
        tenantId = 9000601L,
        name = "租户管理员",
        code = "TENANT_ADMIN",
        localResourceCodes = codes,
        builtin = true,
        isAssignable = true,
        customizable = true,
        templateCode = "tpl.tenant-admin",
        customized = true,
        status = RoleStatus.ACTIVE,
        createdAt = java.time.Instant.EPOCH,
    )

    private fun retired(role: Role): Role = Role.rehydrate(
        roleId = role.id,
        tenantId = role.tenantId,
        name = role.name,
        code = role.code,
        localResourceCodes = role.localResourceCodes,
        builtin = role.builtin,
        isAssignable = role.isAssignable,
        customizable = role.customizable,
        templateCode = role.templateCode,
        customized = role.customized,
        status = RoleStatus.RETIRED,
        createdAt = java.time.Instant.EPOCH,
    )

    private fun explicitTemplate(
        codes: Set<String>,
        bindable: BindablePermissions = this.bindable,
    ): RoleTemplate = RoleTemplate.define(
        templateCode = "tpl.tenant-admin",
        roleCode = "TENANT_ADMIN",
        name = "租户管理员",
        tier = PermissionTier.TENANT,
        tenantUsable = true,
        tenantCustomizable = true,
        isAssignable = true,
        source = TemplateSource.BUILTIN,
        codeSet = RoleTemplateCodeSet.Explicit(codes),
        bindable = bindable,
    )
}
