package com.kmpc.identityaccess.infrastructure.catalog

import com.kmpc.contracts.port.TenantRoleProvisioningPort
import com.kmpc.identityaccess.application.role.AdoptRoleTemplateCmd
import com.kmpc.identityaccess.application.role.ChangeRoleResourcesCmd
import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.identityaccess.application.port.RoleRepository
import com.kmpc.identityaccess.domain.role.RoleAuthorityResolver
import com.kmpc.identityaccess.domain.role.RoleAuthoritySource
import com.kmpc.identityaccess.domain.role.RoleResourceOrigin
import com.kmpc.identityaccess.domain.role.RoleStatus
import com.kmpc.identityaccess.domain.role.TemplateGuard
import com.kmpc.identityaccess.testsupport.IdentityAccessTestBase
import com.kmpc.identityaccess.testsupport.IdentityEventTypes
import com.kmpc.platform.domain.InvariantViolationException
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 内置租户管理员开通集成测试：守护返回 code、幂等、引用态（本地 0 码）、
 * `builtin = true` 防退役及 `retainedCodes`（`identity:role:manage`）自锁守卫。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
class TenantAdminRoleProvisionerIT : IdentityAccessTestBase() {

    @Autowired
    private lateinit var provisioning: TenantRoleProvisioningPort

    @Autowired
    private lateinit var roles: RoleRepository

    /**
     * 开通内置角色：**引用态**（本地码为空）+ `builtin = true`，且返回可直接授予的 code。
     */
    @Test
    fun `开通内置角色为引用态且本地不落任何码快照`() {
        val tenantId = TestTenants.IDENTITY_A

        val code = TenantContext.runWith(tenantId) { provisioning.ensureTenantAdminRole(tenantId) }

        assertEquals(TenantAdminRoleProvisioner.TENANT_ADMIN_CODE, code, "调用方据此授予员工，code 必须可直接使用")
        assertEquals(1, countRows("t_role_$tenantId", "code = '$code'"))

        assertEquals(
            1,
            countRows(
                "t_role_$tenantId",
                "code = '$code' AND template_code = '${BuiltinRoleTemplates.TENANT_ADMIN}' " +
                    "AND customized = b'0' AND customizable = b'1' AND status = 'ACTIVE'",
            ),
            "内置管理员必须是**引用态**：template_code 指向出厂模板、未定制、可定制、在用",
        )
        assertEquals(
            0,
            countRows("t_role_resource_$tenantId"),
            "引用态**不得**落权限码快照——那份快照正是「目录新增权限码到不了存量租户」的病根（ADR-0008）",
        )
        assertEquals(1, outboxCount(tenantId, IdentityEventTypes.ROLE_DEFINED))
    }

    /**
     * 开通出来的管理员**有效权限 = 目录里全部租户层码**（数量上与改前一致，来源不同）。
     *
     * 这条是"换机制不换能力"的证据：本地一个码没落，但解析出来的权限集仍然是全集；
     * 并且**目录多一条码，下一次解析就多一条**——这就是"零数据作业到达存量租户"的机制本体
     * （端到端的 A1 验收见 `RoleTemplateAdoptionA1IT`）。
     */
    @Test
    fun `引用态管理员解析出目录里全部租户层权限码`() {
        val tenantId = TestTenants.IDENTITY_A
        TenantContext.runWith(tenantId) { provisioning.ensureTenantAdminRole(tenantId) }

        val role = TenantContext.runWith(tenantId) {
            roles.findAllByCodes(setOf(TenantAdminRoleProvisioner.TENANT_ADMIN_CODE)).single()
        }
        assertEquals(RoleResourceOrigin.TEMPLATE_REF, role.resourceOrigin)

        // 用**真实**的模板行解析（不是构造出来的替身）：这条同时验证"登记器把模板写进了表"
        val template = TenantContext.runWith(tenantId) { roleTemplates.findByCode(role.templateCode!!) }!!
        val tenantCodes = resourceTree.bindable().codesOf(PermissionTier.TENANT)

        val authority = RoleAuthorityResolver.resolveOne(role, template, tenantCodes)

        assertEquals(RoleAuthoritySource.TEMPLATE_ALL_TENANT_CODES, authority.source)
        assertEquals(tenantCodes, authority.codes, "引用态管理员的有效权限＝当次目录里的全部租户层码")
        assertEquals(
            0,
            countRows("t_role_resource_$tenantId"),
            "权限全在解析期现算：表里一行码都没有",
        )

        // 目录新增一条码 ⇒ 同一个角色（数据不动）下一次解析就拥有它
        val afterRelease = RoleAuthorityResolver.resolveOne(role, template, tenantCodes + NEW_CODE)
        assertTrue(NEW_CODE in afterRelease.codes, "目录新增的码必须在下一次解析里生效（零数据作业）")
    }

    /**
     * 内置角色的保护改在**退役**上：改权限（定制）允许，但**不得移除模板保留码**。
     *
     * `tpl.tenant-admin` 的保留码是 `identity:role:manage`：移除它等于给每个租户管理员
     * 一个"一键把自己锁在门外"的按钮，而定制是自己就能做的动作、不需要任何权限即可到达。
     */
    @Test
    fun `内置角色可以定制但不得移除保留码`() {
        val tenantId = TestTenants.IDENTITY_A
        val adopted = TenantContext.runWith(tenantId) {
            adoptRoleTemplateHandler.handle(
                AdoptRoleTemplateCmd(templateCode = BuiltinRoleTemplates.TENANT_ADMIN),
            )
        }

        // ① 内置 ≠ 不可改权限：走**真实命令处理器**定制（改本地码）是允许的（保留码在）
        TenantContext.runWith(tenantId) {
            changeRoleResourcesHandler.handle(
                ChangeRoleResourcesCmd(
                    roleId = adopted.roleId,
                    localResourceCodes = setOf(ROLE_MANAGE, TENANT_TIER_SAMPLE),
                    confirmDetachFromTemplate = true,
                ),
            )
        }
        assertEquals(
            1,
            countRows("t_role_$tenantId", "code = '${adopted.code}' AND customized = b'1'"),
            "定制必须真的落库（这样下一步读到的才是定制态）",
        )
        assertEquals(2, countRows("t_role_resource_$tenantId"))

        // ② 移除保留码 ⇒ 拒绝（自锁守卫）。此时已是定制态，不需要再确认脱离模板
        val customized = TenantContext.runWith(tenantId) { roles.findById(adopted.roleId)!! }
        assertEquals(RoleResourceOrigin.TEMPLATE_CUSTOMIZED, customized.resourceOrigin)
        val failure = assertFailsWith<InvariantViolationException> {
            customized.changeResources(
                codes = setOf(TENANT_TIER_SAMPLE),
                bindable = resourceTree.bindable(),
                template = TemplateGuard.Known(setOf(ROLE_MANAGE)),
            )
        }
        assertTrue(
            failure.message!!.contains("保留权限码") && failure.message!!.contains(ROLE_MANAGE),
            "必须因「移除保留码」被拒（而不是笼统的「内置不可修改」）：${failure.message}",
        )

        // ③ 内置角色仍**不可退役**（这才是 builtin 保护的东西），④ 退役被拒后状态不变
        val retired = assertFailsWith<InvariantViolationException> {
            customized.retire(java.time.Instant.EPOCH, activeGrants = 0)
        }
        assertTrue(retired.message!!.contains("内置角色不可退役"))
        assertEquals(RoleStatus.ACTIVE, customized.status)
    }

    @Test
    fun `重复开通幂等：不新建第二个角色、不抛异常`() {
        val tenantId = TestTenants.IDENTITY_A

        val first = TenantContext.runWith(tenantId) { provisioning.ensureTenantAdminRole(tenantId) }
        val second = TenantContext.runWith(tenantId) { provisioning.ensureTenantAdminRole(tenantId) }
        val third = TenantContext.runWith(tenantId) { provisioning.ensureTenantAdminRole(tenantId) }

        assertEquals(first, second)
        assertEquals(second, third)
        assertEquals(
            1,
            countRows("t_role_$tenantId"),
            "重复投递必须命中已有角色：多建一个同名 code 的角色会直接违反 (tenantId, code) 唯一约束，" +
                "让整条入驻事件进入失败退避",
        )
        assertEquals(
            1,
            outboxCount(tenantId, IdentityEventTypes.ROLE_DEFINED),
            "幂等命中时不得重复发 E10（否则投影会按事件重建出两份角色）",
        )
    }

    @Test
    fun `开通的角色在租户内可查、跨租户不可见`() {
        val tenantA = TestTenants.IDENTITY_A
        val tenantB = TestTenants.IDENTITY_B

        TenantContext.runWith(tenantA) { provisioning.ensureTenantAdminRole(tenantA) }

        assertTrue(
            TenantContext.runWith(tenantA) {
                roles.findAllByCodes(setOf(TenantAdminRoleProvisioner.TENANT_ADMIN_CODE))
            }.isNotEmpty(),
            "开通后必须能按 code 查到——staffing 授权前会用 RoleCatalogPort 校验 code 存在",
        )
        assertTrue(
            TenantContext.runWith(tenantB) {
                roles.findAllByCodes(setOf(TenantAdminRoleProvisioner.TENANT_ADMIN_CODE))
            }.isEmpty(),
            "角色是租户级的：A 的内置角色不得出现在 B 的分表里",
        )
    }

    /**
     * 三类教师角色：`builtin + customizable = false`，且**任何路径都不得定制**。
     *
     * 这是 §4.4 的安全面：允许教师角色定制等于**每个老师都能把自己改成管理员**。
     */
    @Test
    fun `教师角色开通为不可定制且任何路径都改不了权限`() {
        val tenantId = TestTenants.IDENTITY_A

        val codes = TenantContext.runWith(tenantId) { provisioning.ensureTeacherRoles(tenantId) }

        assertEquals(3, countRows("t_role_$tenantId"), "三类教师角色 + 无（本用例未开通管理员）")
        codes.all.forEach { code ->
            assertEquals(
                1,
                countRows(
                    "t_role_$tenantId",
                    "code = '$code' AND builtin = b'1' AND is_assignable = b'0' " +
                        "AND customizable = b'0' AND customized = b'0' AND template_code IS NOT NULL",
                ),
                "教师角色必须是 builtin + 不可手工授予 + **不可定制** + 引用态：$code",
            )
        }

        val teacher = TenantContext.runWith(tenantId) { roles.findAllByCodes(setOf(codes.teacher)).single() }
        val failure = assertFailsWith<InvariantViolationException> {
            teacher.changeResources(
                codes = setOf(ROLE_MANAGE),
                bindable = resourceTree.bindable(),
                confirmDetachFromTemplate = true,
                template = TemplateGuard.Known(emptySet()),
            )
        }
        assertTrue(
            failure.message!!.contains("不可定制"),
            "教师角色改权限必须被拒，且报错要点名 customizable：${failure.message}",
        )
        assertEquals(RoleResourceOrigin.TEMPLATE_REF, teacher.resourceOrigin)
    }

    /**
     * 教师角色的有效权限来自**教师模板**（最小集），不是目录全集。
     *
     * 用真实登记进表的模板解析：这条同时验证"模板登记"与"解析器"的接缝。
     */
    @Test
    fun `教师角色解析出模板声明的最小权限集而不是目录全集`() {
        val tenantId = TestTenants.IDENTITY_A
        val codes = TenantContext.runWith(tenantId) { provisioning.ensureTeacherRoles(tenantId) }

        val teacher = TenantContext.runWith(tenantId) { roles.findAllByCodes(setOf(codes.teacher)).single() }
        val template = TenantContext.runWith(tenantId) { roleTemplates.findByCode(teacher.templateCode!!) }!!

        val tenantCodes = resourceTree.bindable().codesOf(PermissionTier.TENANT)
        val authority = RoleAuthorityResolver.resolveOne(teacher, template, tenantCodes)

        assertEquals(RoleAuthoritySource.TEMPLATE_DECLARED, authority.source)
        assertEquals(
            (template.codeSet as com.kmpc.identityaccess.domain.role.RoleTemplateCodeSet.Explicit).codes,
            authority.codes,
            "教师角色的有效权限＝模板显式声明的码",
        )
        assertTrue(
            authority.codes.size < tenantCodes.size,
            "教师角色的权限必须是**最小集**：等于全集意味着每个老师都是管理员（实际：${authority.codes}）",
        )
    }

    private companion object {

        /** `identity:role:manage`：`tpl.tenant-admin` 的保留码（RC-9 的自锁守卫）。 */
        const val ROLE_MANAGE = "identity:role:manage"

        /** 任意一条租户层码（用于"定制时换成别的码"的场景）。 */
        const val TENANT_TIER_SAMPLE = "identity:account:read"

        /** 模拟"发布后目录里多出来的一条租户层权限码"（A1 机制的最小验证）。 */
        const val NEW_CODE = "org:node:config-read"
    }
}
