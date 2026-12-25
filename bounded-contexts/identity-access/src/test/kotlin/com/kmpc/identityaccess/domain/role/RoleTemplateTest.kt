package com.kmpc.identityaccess.domain.role

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.platform.domain.InvariantViolationException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 角色模板聚合的纯单测（不启动 Spring）。
 *
 * 逐条钉住 `domain-aggregates.md` §2 的 T-INV-1~12。这些不变量是"租户角色不落码快照"
 * 这个模型的安全面：`AllTenantCodes` 的形态、`BUILTIN` 的不可改、`retainedCodes` 的自锁守卫
 * ——任何一条失守都不是"功能不好用"，而是**静默提权或静默锁死**。
 */
class RoleTemplateTest {

    private val employeeList = "staff:employee:list"
    private val roleManage = "identity:role:manage"
    private val platformCode = "tenant:onboarding:manage"

    /** 本用例用的可绑定权限集合：两个租户层码 + 一个平台层码（用于跨层校验）。 */
    private val bindable = BindablePermissions(
        tenantCodes = setOf(employeeList, roleManage),
        platformCodes = setOf(platformCode),
    )

    private val retiredAt = Instant.parse("2026-10-03T00:00:00Z")

    // ── 工厂与格式（T-INV-1 / T-INV-2）─────────────────────────────────────

    @Test
    fun `定义模板归一化码集合与展示字段`() {
        val template = define(
            name = "  班主任  ",
            description = "   ",
            codeSet = RoleTemplateCodeSet.Explicit(setOf(" $roleManage ", employeeList, "", roleManage)),
        )

        assertEquals("tpl.sample", template.templateCode, "模板标识是聚合的身份（自然键）")
        assertEquals("班主任", template.name, "名称应去掉首尾空白")
        assertEquals(null, template.description, "只有空白的说明等同于没有说明")
        assertEquals(
            setOf(employeeList, roleManage),
            (template.codeSet as RoleTemplateCodeSet.Explicit).codes,
            "码集合应去重去空白；其它不变量之外的顺序无关（内部按字典序归一）",
        )
        assertEquals(RoleTemplateCodeSetKind.EXPLICIT, template.codeSetKind)
        assertEquals(RoleTemplateStatus.ACTIVE, template.status, "新模板一律在架（退役是显式动作）")
    }

    @Test
    fun `模板标识必须是 tpl 开头的点分小写路径`() {
        listOf("tenant-admin", "tpl", "tpl.Tenant-Admin", "TPL.sample", "tpl_bad", "tpl.中文").forEach { code ->
            assertFailsWith<InvariantViolationException>("期望拒绝 templateCode=$code") {
                define(templateCode = code)
            }
        }
    }

    @Test
    fun `roleCode 沿用角色 code 的格式规则`() {
        listOf("1BAD", "bad code", "x", "").forEach { code ->
            assertFailsWith<InvariantViolationException>("期望拒绝 roleCode=$code") {
                define(roleCode = code)
            }
        }
    }

    @Test
    fun `模板名称不能为空`() {
        assertFailsWith<InvariantViolationException> { define(name = "   ") }
    }

    // ── tier 与 tenantUsable 的组合（T-INV-3）──────────────────────────────

    @Test
    fun `tenantUsable 与 tier 的组合受校验`() {
        val platformVisible = assertFailsWith<InvariantViolationException> {
            define(tier = PermissionTier.PLATFORM, tenantUsable = true)
        }
        assertTrue(
            platformVisible.message!!.contains("TENANT"),
            "报错要点名层级问题（不是笼统的「参数不合法」）：${platformVisible.message}",
        )

        // 合法的平台层模板：显式平台层码、对租户不可见
        val platformTemplate = define(
            tier = PermissionTier.PLATFORM,
            tenantUsable = false,
            codeSet = RoleTemplateCodeSet.Explicit(setOf(platformCode)),
        )
        assertEquals(PermissionTier.PLATFORM, platformTemplate.tier)
    }

    // ── 码集合的两种形态（T-INV-4 / T-INV-11）──────────────────────────────

    @Test
    fun `显式码必须在目录内且层级与模板一致`() {
        val unknown = assertFailsWith<InvariantViolationException> {
            define(codeSet = RoleTemplateCodeSet.Explicit(setOf("does:not:exist")))
        }
        assertTrue(unknown.message!!.contains("不在资源目录内"), unknown.message!!)

        // 平台层的码不能出现在租户层模板上（跨层提权：租户管理员绑上它就是开租户的权限）
        assertFailsWith<InvariantViolationException> {
            define(tier = PermissionTier.TENANT, codeSet = RoleTemplateCodeSet.Explicit(setOf(platformCode)))
        }
    }

    @Test
    fun `显式空集是合法的`() {
        val template = define(codeSet = RoleTemplateCodeSet.Explicit(emptySet()))

        assertEquals(emptySet(), (template.codeSet as RoleTemplateCodeSet.Explicit).codes, "TM-3 允许空集")
    }

    @Test
    fun `规则式全天集不携带任何码`() {
        val template = define(source = TemplateSource.BUILTIN, codeSet = RoleTemplateCodeSet.AllTenantCodes)

        assertEquals(RoleTemplateCodeSet.AllTenantCodes, template.codeSet)
        assertEquals(emptySet(), template.codeSet.declaredCodes, "它没有任何码：存了就是一份会过期的快照")
        assertEquals(RoleTemplateCodeSetKind.ALL_TENANT_CODES, template.codeSetKind)
    }

    @Test
    fun `规则式全集只允许出厂声明且必须面向租户`() {
        // 总控手滑造出"永不可收缩"的模板 ⇒ 拒绝（MANUAL 只能选显式码集合）
        assertFailsWith<InvariantViolationException> {
            define(source = TemplateSource.MANUAL, codeSet = RoleTemplateCodeSet.AllTenantCodes)
        }
        assertFailsWith<InvariantViolationException> {
            define(tier = PermissionTier.PLATFORM, tenantUsable = false, codeSet = RoleTemplateCodeSet.AllTenantCodes)
        }
    }

    // ── 保留码（T-INV-5 / T-INV-12）────────────────────────────────────────

    @Test
    fun `保留码必须是目录里存在的租户层码`() {
        val unknown = assertFailsWith<InvariantViolationException> {
            define(source = TemplateSource.BUILTIN, codeSet = RoleTemplateCodeSet.AllTenantCodes, retainedCodes = setOf("does:not:exist"))
        }
        assertTrue(unknown.message!!.contains("保留码"), unknown.message!!)

        // 平台层的码不能当保留码：它不是租户角色能持有的东西
        assertFailsWith<InvariantViolationException> {
            define(source = TemplateSource.BUILTIN, codeSet = RoleTemplateCodeSet.AllTenantCodes, retainedCodes = setOf(platformCode))
        }
    }

    @Test
    fun `显式形态下保留码必须是模板自己声明的码`() {
        val failure = assertFailsWith<InvariantViolationException> {
            define(
                codeSet = RoleTemplateCodeSet.Explicit(setOf(employeeList)),
                retainedCodes = setOf(roleManage),
            )
        }
        assertTrue(failure.message!!.contains("保留码"), failure.message!!)

        // 同一条保留码放在显式码集合里就是合法的（这才是"必须保留"的可表达形态）
        assertEquals(
            setOf(roleManage),
            define(
                codeSet = RoleTemplateCodeSet.Explicit(setOf(employeeList, roleManage)),
                retainedCodes = setOf(roleManage),
            ).retainedCodes,
        )
    }

    @Test
    fun `规则式全集形态的保留码不受子集关系约束`() {
        val template = define(
            source = TemplateSource.BUILTIN,
            codeSet = RoleTemplateCodeSet.AllTenantCodes,
            retainedCodes = setOf(roleManage),
        )

        assertEquals(setOf(roleManage), template.retainedCodes)
    }

    // ── 修订守卫（T-INV-6 / T-INV-7 / T-INV-8 / T-INV-11）──────────────────

    @Test
    fun `修订返回实际变化的字段名，且不改变 tier 与形态`() {
        val template = define(
            codeSet = RoleTemplateCodeSet.Explicit(setOf(employeeList)),
            tenantCustomizable = false,
        )

        val changed = template.revise(
            name = "新名字",
            description = "新说明",
            tenantUsable = true,
            tenantCustomizable = true,
            isAssignable = template.isAssignable,
        )

        assertEquals(
            setOf(
                RoleTemplate.FIELD_NAME,
                RoleTemplate.FIELD_DESCRIPTION,
                RoleTemplate.FIELD_TENANT_CUSTOMIZABLE,
            ),
            changed,
            "tenantUsable 传的是现值，不应出现在变化集合里",
        )
        assertEquals(PermissionTier.TENANT, template.tier, "tier 不可变（TM-6）")
        assertEquals(RoleTemplateCodeSetKind.EXPLICIT, template.codeSetKind, "码集合形态不可变")
    }

    @Test
    fun `修订要求至少一处变化`() {
        val template = define(codeSet = RoleTemplateCodeSet.Explicit(setOf(employeeList)))

        val failure = assertFailsWith<InvariantViolationException> {
            template.revise(
                name = template.name,
                description = template.description,
                tenantUsable = template.tenantUsable,
                tenantCustomizable = template.tenantCustomizable,
                isAssignable = template.isAssignable,
            )
        }
        assertTrue(failure.message!!.contains("未发生任何变化"), failure.message!!)
    }

    @Test
    fun `出厂模板的码集合与保留码不可后台修改`() {
        val template = define(
            source = TemplateSource.BUILTIN,
            codeSet = RoleTemplateCodeSet.Explicit(setOf(employeeList)),
        )

        val codes = assertFailsWith<InvariantViolationException> {
            template.changeResourceCodes(setOf(roleManage), bindable)
        }
        assertTrue(codes.message!!.contains("出厂模板"), codes.message!!)

        val retained = assertFailsWith<InvariantViolationException> {
            template.changeRetainedCodes(setOf(roleManage), bindable)
        }
        assertTrue(retained.message!!.contains("出厂模板"), retained.message!!)
    }

    @Test
    fun `规则式全集形态没有可改的码`() {
        val template = define(source = TemplateSource.BUILTIN, codeSet = RoleTemplateCodeSet.AllTenantCodes)

        val failure = assertFailsWith<InvariantViolationException> {
            template.changeResourceCodes(setOf(employeeList), bindable)
        }
        assertTrue(
            failure.message!!.contains("规则式全集"),
            "报错要说清是形态问题（不是权限不足或码不合法）：${failure.message}",
        )
    }

    @Test
    fun `后台模板可以全量替换码集合与保留码`() {
        val template = define(
            source = TemplateSource.MANUAL,
            codeSet = RoleTemplateCodeSet.Explicit(setOf(employeeList, roleManage)),
            retainedCodes = setOf(roleManage),
        )

        assertEquals(
            setOf(RoleTemplate.FIELD_RETAINED_CODES),
            template.changeRetainedCodes(emptySet(), bindable),
        )
        assertEquals(
            setOf(RoleTemplate.FIELD_RESOURCE_CODES),
            template.changeResourceCodes(setOf(employeeList), bindable),
        )
        assertEquals(setOf(employeeList), (template.codeSet as RoleTemplateCodeSet.Explicit).codes)
        assertEquals(emptySet(), template.retainedCodes)
    }

    @Test
    fun `码集合未变化时拒绝`() {
        val template = define(
            source = TemplateSource.MANUAL,
            codeSet = RoleTemplateCodeSet.Explicit(setOf(employeeList)),
        )

        assertFailsWith<InvariantViolationException> {
            template.changeResourceCodes(setOf(employeeList), bindable)
        }
        assertFailsWith<InvariantViolationException> {
            template.changeRetainedCodes(emptySet(), bindable)
        }
    }

    @Test
    fun `替换码集合不得挤掉保留码`() {
        val template = define(
            source = TemplateSource.MANUAL,
            codeSet = RoleTemplateCodeSet.Explicit(setOf(employeeList, roleManage)),
            retainedCodes = setOf(roleManage),
        )

        val failure = assertFailsWith<InvariantViolationException> {
            template.changeResourceCodes(setOf(employeeList), bindable)
        }
        assertTrue(failure.message!!.contains("保留码"), failure.message!!)
    }

    // ── 生命周期（T-INV-9 / T-INV-10）──────────────────────────────────────

    @Test
    fun `退役与重启是显式动作，重复执行不静默成功`() {
        val template = define(source = TemplateSource.BUILTIN, codeSet = RoleTemplateCodeSet.AllTenantCodes)

        template.retire(retiredAt)
        assertEquals(RoleTemplateStatus.RETIRED, template.status)

        val twice = assertFailsWith<InvariantViolationException> { template.retire(retiredAt) }
        assertTrue(twice.message!!.contains("重复退役"), twice.message!!)

        val revivedBeforeRetire = define(templateCode = "tpl.other", source = TemplateSource.BUILTIN, codeSet = RoleTemplateCodeSet.AllTenantCodes)
        val reviveFailure = assertFailsWith<InvariantViolationException> { revivedBeforeRetire.revive() }
        assertTrue(reviveFailure.message!!.contains("重复重启"), reviveFailure.message!!)

        template.revive()
        assertEquals(RoleTemplateStatus.ACTIVE, template.status)
        assertFailsWith<InvariantViolationException> { template.revive() }
    }

    @Test
    fun `退役的模板不可修订`() {
        val template = define(codeSet = RoleTemplateCodeSet.Explicit(setOf(employeeList)))
        template.retire(retiredAt)

        assertFailsWith<InvariantViolationException> {
            template.revise("新名字", null, true, true, true)
        }
    }

    // ── 重建 ───────────────────────────────────────────────────────────────

    @Test
    fun `重建保真：库里的行回到同一个聚合状态`() {
        val original = define(
            source = TemplateSource.MANUAL,
            codeSet = RoleTemplateCodeSet.Explicit(setOf(employeeList)),
            tenantCustomizable = false,
        )
        original.retire(retiredAt)

        val rebuilt = RoleTemplate.rehydrate(
            templateCode = original.templateCode,
            roleCode = original.roleCode,
            name = original.name,
            description = original.description,
            tier = original.tier,
            codeSet = original.codeSet,
            source = original.source,
            tenantUsable = original.tenantUsable,
            tenantCustomizable = original.tenantCustomizable,
            isAssignable = original.isAssignable,
            retainedCodes = original.retainedCodes,
            status = original.status,
        )

        assertEquals(original.templateCode, rebuilt.templateCode)
        assertEquals(RoleTemplateStatus.RETIRED, rebuilt.status)
        assertEquals(original.codeSet, rebuilt.codeSet)
        assertEquals(original.retainedCodes, rebuilt.retainedCodes)
        assertEquals(original.tenantCustomizable, rebuilt.tenantCustomizable)
    }

    /** 默认声明一个"合法的 MANUAL 模板"，用例只覆盖自己关心的那一个参数。 */
    private fun define(
        templateCode: String = "tpl.sample",
        roleCode: String = "sample",
        name: String = "示例模板",
        description: String? = "说明",
        tier: PermissionTier = PermissionTier.TENANT,
        tenantUsable: Boolean = true,
        tenantCustomizable: Boolean = true,
        isAssignable: Boolean = true,
        source: TemplateSource = TemplateSource.MANUAL,
        codeSet: RoleTemplateCodeSet = RoleTemplateCodeSet.Explicit(setOf(employeeList)),
        retainedCodes: Collection<String> = emptySet(),
    ): RoleTemplate = RoleTemplate.define(
        templateCode = templateCode,
        roleCode = roleCode,
        name = name,
        description = description,
        tier = tier,
        tenantUsable = tenantUsable,
        tenantCustomizable = tenantCustomizable,
        isAssignable = isAssignable,
        source = source,
        codeSet = codeSet,
        retainedCodes = retainedCodes,
        bindable = bindable,
    )
}
