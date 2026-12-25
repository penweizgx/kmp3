package com.kmpc.identityaccess.application.role

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.identityaccess.application.query.RoleTemplateAdoption
import com.kmpc.identityaccess.domain.role.RoleAuthorityResolver
import com.kmpc.identityaccess.domain.role.RoleAuthoritySource
import com.kmpc.identityaccess.domain.role.RoleResourceOrigin
import com.kmpc.identityaccess.domain.role.RoleStatus
import com.kmpc.identityaccess.infrastructure.catalog.BuiltinRoleTemplates
import com.kmpc.identityaccess.testsupport.IdentityAccessTestBase
import com.kmpc.identityaccess.testsupport.IdentityEventTypes
import com.kmpc.platform.domain.InvariantViolationException
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * **定制态**（`TEMPLATE_CUSTOMIZED`）的完整生命周期（需求 RC-4、UC-T-02/03、PC5）。
 *
 * ## 定制是这个模型里唯一"有代价"的动作，因此它必须被完整测
 *
 * | 阶段 | 期望 |
 * |---|---|
 * | 引用态调改码（不带确认） | **拒绝**（一次普通"改权限"不得顺手把角色从模板上摘下来） |
 * | 引用态调改码（带确认） | 通过 ⇒ 定制态；本地码落库；`localResourceCodes` 非空 |
 * | 定制态 | 有效码＝本地码；与模板的差异可读（`templateDiff`：`added` / `removed`） |
 * | 定制态恢复模板默认 | ⇒ 引用态；本地码清空；发 TE3 |
 * | 自建角色"恢复默认" | **拒绝**（没有"默认"可回） |
 *
 * 读模型（RM3/RM4）的对应字段也在本类里断言：读模型与鉴权解析必须给出**同一套结论**，
 * 否则界面会显示"有权限"而实际 403（蓝图 §1 的纪律）。
 */
class RoleCustomizationIT : IdentityAccessTestBase() {

    @Test
    fun `引用态改权限必须显式确认脱离模板`() {
        val tenantId = TestTenants.IDENTITY_A
        val adopted = adoptTenantAdmin(tenantId)

        // 不带确认 ⇒ 拒绝（这是状态迁移，不是一次普通改动）
        val failure = assertFailsWith<InvariantViolationException> {
            TenantContext.runWith(tenantId) {
                changeRoleResourcesHandler.handle(
                    ChangeRoleResourcesCmd(
                        roleId = adopted.roleId,
                        localResourceCodes = setOf(RETAINED),
                    ),
                )
            }
        }
        assertTrue(failure.message!!.contains("引用态"), "报错要说明这是一次状态迁移：${failure.message}")

        // 状态与事件都没有变化（被拒的调用不得留下痕迹）
        assertEquals(1, countRows("t_role_$tenantId", "customized = b'0'"))
        assertEquals(0, countRows("t_role_resource_$tenantId"))
        assertEquals(0, outboxCount(tenantId, IdentityEventTypes.ROLE_RESOURCES_CHANGED))
    }

    @Test
    fun `确认后转定制态并落本地码、发 E11`() {
        val tenantId = TestTenants.IDENTITY_A
        val adopted = adoptTenantAdmin(tenantId)

        TenantContext.runWith(tenantId) {
            changeRoleResourcesHandler.handle(
                ChangeRoleResourcesCmd(
                    roleId = adopted.roleId,
                    localResourceCodes = setOf(RETAINED, OTHER),
                    confirmDetachFromTemplate = true,
                ),
            )
        }

        assertEquals(1, countRows("t_role_$tenantId", "customized = b'1'"))
        assertEquals(2, countRows("t_role_resource_$tenantId"), "定制态的有效码存到租户本地")
        assertEquals(1, outboxCount(tenantId, IdentityEventTypes.ROLE_RESOURCES_CHANGED))

        val role = TenantContext.runWith(tenantId) { roleRepository.findById(adopted.roleId)!! }
        assertEquals(RoleResourceOrigin.TEMPLATE_CUSTOMIZED, role.resourceOrigin)
        assertEquals(setOf(RETAINED, OTHER), role.localResourceCodes)

        // 解析：定制态取本地码（来源标注 LOCAL），不再跟随目录
        val authority = RoleAuthorityResolver.resolveOne(role, templateOf(tenantId), directoryTenantCodes())
        assertEquals(RoleAuthoritySource.LOCAL, authority.source)
        assertEquals(setOf(RETAINED, OTHER), authority.codes)
    }

    /**
     * RM4：定制态的差异必须**两个方向**都读得出来，且与模板形态无关。
     *
     * `tpl.tenant-admin` 是规则式全集 ⇒ 模板码＝当次目录的全部租户层码 ⇒
     * `added` 恒为空（本地码必须都是目录里的租户层码，R-INV-3），差异只可能出现在 `removed` 一侧。
     * 这条正是"脱离跟随"最直观的展示：**这个管理员比全集少了哪些码**。
     */
    @Test
    fun `RM4 展示定制态的来源与差异且本地码与有效码同时可见`() {
        val tenantId = TestTenants.IDENTITY_A
        val adopted = adoptTenantAdmin(tenantId)
        val directory = directoryTenantCodes()
        val dropped = (directory - RETAINED).first()

        TenantContext.runWith(tenantId) {
            changeRoleResourcesHandler.handle(
                ChangeRoleResourcesCmd(
                    roleId = adopted.roleId,
                    localResourceCodes = directory - dropped,
                    confirmDetachFromTemplate = true,
                ),
            )
        }

        val view = TenantContext.runWith(tenantId) { roleCatalogQueryService.role(adopted.roleId)!! }

        assertEquals(RoleResourceOrigin.TEMPLATE_CUSTOMIZED, view.resourceOrigin)
        assertEquals(RoleAuthoritySource.LOCAL, view.effectiveCodeSource)
        assertEquals(directory - dropped, view.effectiveResourceCodes.toSet())
        assertEquals(directory - dropped, view.localResourceCodes.toSet(), "定制态下本地码＝有效码")
        assertTrue(view.templateDiff.added.isEmpty(), "全集形态下 added 恒为空：${view.templateDiff.added}")
        assertEquals(
            listOf(dropped),
            view.templateDiff.removed,
            "removed 就是「比全集少了哪些码」——界面据此展示「已脱离跟随」",
        )
        assertEquals(BuiltinRoleTemplates.TENANT_ADMIN, view.templateCode)
        assertEquals(false, view.templateMissing)
    }

    /**
     * RM3：采用情况随三态变化（未采用 → 引用态 → 定制态 → 退役后视为未采用）。
     *
     * 用 **MANUAL 模板**（总控后台维护的模板）而不是 `tpl.tenant-admin`：
     * 出厂模板采用出来的是内置角色，**不可退役**（AD-6），而"退役 ⇒ 视为未采用"这一步
     * 必须有退役这个动作。MANUAL 模板采用出来的普通角色才是这条流程的真实载体。
     */
    @Test
    fun `RM3 采用情况随状态变化`() {
        val tenantId = TestTenants.IDENTITY_A
        insertManualTemplate(MANUAL_TEMPLATE, MANUAL_ROLE_CODE, setOf(RETAINED, OTHER))

        fun adoptionOf(): RoleTemplateAdoption = TenantContext.runWith(tenantId) {
            roleTemplateQueryService.visibleTemplates()
                .single { it.templateCode == MANUAL_TEMPLATE }
                .adoption
        }

        assertEquals(RoleTemplateAdoption.NOT_ADOPTED, adoptionOf(), "未采用")

        val adopted = TenantContext.runWith(tenantId) {
            adoptRoleTemplateHandler.handle(AdoptRoleTemplateCmd(templateCode = MANUAL_TEMPLATE))
        }
        assertEquals(RoleTemplateAdoption.ADOPTED_REF, adoptionOf(), "采用后是引用态")

        TenantContext.runWith(tenantId) {
            changeRoleResourcesHandler.handle(
                ChangeRoleResourcesCmd(
                    roleId = adopted.roleId,
                    localResourceCodes = setOf(RETAINED),
                    confirmDetachFromTemplate = true,
                ),
            )
        }
        assertEquals(RoleTemplateAdoption.ADOPTED_CUSTOMIZED, adoptionOf(), "定制后是定制态")

        // 退役之后视为"未采用"：退役的角色不产生任何权限，界面不该显示"在用"
        TenantContext.runWith(tenantId) {
            retireRoleHandler.handle(RetireRoleCmd(roleId = adopted.roleId))
        }
        assertEquals(RoleTemplateAdoption.NOT_ADOPTED, adoptionOf())
    }

    /** PC5：定制态 ⇒ 引用态（本地码**扔掉**，不是留着作回滚）。 */
    @Test
    fun `恢复模板默认清空本地码并发 TE3`() {
        val tenantId = TestTenants.IDENTITY_A
        val adopted = adoptTenantAdmin(tenantId)
        TenantContext.runWith(tenantId) {
            changeRoleResourcesHandler.handle(
                ChangeRoleResourcesCmd(
                    roleId = adopted.roleId,
                    localResourceCodes = setOf(RETAINED, OTHER),
                    confirmDetachFromTemplate = true,
                ),
            )
        }
        assertEquals(2, countRows("t_role_resource_$tenantId"))

        TenantContext.runWith(tenantId) {
            restoreTenantRoleToTemplateHandler.handle(RestoreTenantRoleToTemplateCmd(roleId = adopted.roleId))
        }

        assertEquals(1, countRows("t_role_$tenantId", "customized = b'0'"))
        assertEquals(0, countRows("t_role_resource_$tenantId"), "恢复默认要把覆盖扔掉")
        assertEquals(1, outboxCount(tenantId, IdentityEventTypes.ROLE_RESTORED_TO_TEMPLATE))

        // 恢复后重新跟随目录：有效码＝当次目录的全部租户层码
        val role = TenantContext.runWith(tenantId) { roleRepository.findById(adopted.roleId)!! }
        assertEquals(RoleResourceOrigin.TEMPLATE_REF, role.resourceOrigin)
        val authority = RoleAuthorityResolver.resolveOne(role, templateOf(tenantId), directoryTenantCodes())
        assertEquals(RoleAuthoritySource.TEMPLATE_ALL_TENANT_CODES, authority.source)
        assertEquals(directoryTenantCodes(), authority.codes)
    }

    /** 自建角色没有"默认"可回（它是租户自己建的，没有模板）。 */
    @Test
    fun `自建角色不能恢复为模板默认`() {
        val tenantId = TestTenants.IDENTITY_A
        val roleId = TenantContext.runWith(tenantId) {
            defineRoleHandler.handle(
                DefineRoleCmd(name = "自建角色", code = "SELF_MADE", localResourceCodes = setOf(OTHER)),
            ).roleId
        }

        val failure = assertFailsWith<InvariantViolationException> {
            TenantContext.runWith(tenantId) {
                restoreTenantRoleToTemplateHandler.handle(RestoreTenantRoleToTemplateCmd(roleId = roleId))
            }
        }
        assertTrue(failure.message!!.contains("自建"), "报错要点明「自建角色没有默认可回」：${failure.message}")
    }

    /** 已是引用态 ⇒ "未发生变化"（R-INV-9：不记录无意义的事件）。 */
    @Test
    fun `已是引用态时恢复默认被拒`() {
        val tenantId = TestTenants.IDENTITY_A
        val adopted = adoptTenantAdmin(tenantId)

        val failure = assertFailsWith<InvariantViolationException> {
            TenantContext.runWith(tenantId) {
                restoreTenantRoleToTemplateHandler.handle(RestoreTenantRoleToTemplateCmd(roleId = adopted.roleId))
            }
        }
        assertTrue(failure.message!!.contains("未发生变化"))
        assertEquals(0, outboxCount(tenantId, IdentityEventTypes.ROLE_RESTORED_TO_TEMPLATE))
    }

    /** 退役的角色不得再定制/恢复（它的权限已经全部失效，"改一个失效对象"没有意义）。 */
    @Test
    fun `退役角色不得定制也不得恢复模板默认`() {
        val tenantId = TestTenants.IDENTITY_A
        // MANUAL 模板：采用出来的是**可退役**的普通角色（出厂模板的角色本体不可退役）
        val adopted = adoptManual(tenantId)
        TenantContext.runWith(tenantId) { retireRoleHandler.handle(RetireRoleCmd(roleId = adopted.roleId)) }

        assertFailsWith<InvariantViolationException> {
            TenantContext.runWith(tenantId) {
                changeRoleResourcesHandler.handle(
                    ChangeRoleResourcesCmd(
                        roleId = adopted.roleId,
                        localResourceCodes = setOf(RETAINED),
                        confirmDetachFromTemplate = true,
                    ),
                )
            }
        }
        assertFailsWith<InvariantViolationException> {
            TenantContext.runWith(tenantId) {
                restoreTenantRoleToTemplateHandler.handle(RestoreTenantRoleToTemplateCmd(roleId = adopted.roleId))
            }
        }
        assertEquals(1, countRows("t_role_$tenantId", "status = 'RETIRED'"))
        assertEquals(RoleStatus.RETIRED, TenantContext.runWith(tenantId) { roleRepository.findById(adopted.roleId)!! }.status)
    }

    /** 重启：回到引用态继续解析，**不**恢复已撤销的授予（授予事实在 staffing）。 */
    @Test
    fun `重启角色后重新参与解析且发 TE5`() {
        val tenantId = TestTenants.IDENTITY_A
        val adopted = adoptManual(tenantId)

        TenantContext.runWith(tenantId) { retireRoleHandler.handle(RetireRoleCmd(roleId = adopted.roleId)) }
        TenantContext.runWith(tenantId) { reviveRoleHandler.handle(ReviveRoleCmd(roleId = adopted.roleId)) }

        assertEquals(1, countRows("t_role_$tenantId", "status = 'ACTIVE'"))
        assertEquals(1, outboxCount(tenantId, IdentityEventTypes.ROLE_RETIRED))
        assertEquals(1, outboxCount(tenantId, IdentityEventTypes.ROLE_REVIVED))

        val role = TenantContext.runWith(tenantId) { roleRepository.findById(adopted.roleId)!! }
        val authority = RoleAuthorityResolver.resolveOne(role, templateOf(tenantId), directoryTenantCodes())
        assertEquals(directoryTenantCodes(), authority.codes, "重启后权限回来（授予关系另议）")
    }

    // ── 辅助 ────────────────────────────────────────────────────────────────

    private fun adoptTenantAdmin(tenantId: Long): AdoptRoleTemplateResult {
        val result = TenantContext.runWith(tenantId) {
            adoptRoleTemplateHandler.handle(
                AdoptRoleTemplateCmd(templateCode = BuiltinRoleTemplates.TENANT_ADMIN),
            )
        }
        assertTrue(result.adopted)
        return result
    }

    /**
     * 采用测试用的 **MANUAL 模板**，得到一个**可退役**的引用态角色。
     *
     * 出厂模板（`tpl.tenant-admin` / 三类教师）采用出来的角色 `builtin = true`：本体不可退役
     * （AD-6 / RC-10）。要测"退役 → 重启"这条路就必须有一个非内置的引用态角色，
     * 而它只能来自 MANUAL 模板（总控后台维护的模板）。
     */
    private fun adoptManual(tenantId: Long): AdoptRoleTemplateResult {
        insertManualTemplate(MANUAL_TEMPLATE, MANUAL_ROLE_CODE, setOf(RETAINED, OTHER))
        val result = TenantContext.runWith(tenantId) {
            adoptRoleTemplateHandler.handle(AdoptRoleTemplateCmd(templateCode = MANUAL_TEMPLATE))
        }
        assertTrue(result.adopted)
        return result
    }

    private fun templateOf(tenantId: Long) =
        TenantContext.runWith(tenantId) { roleTemplates.findByCode(BuiltinRoleTemplates.TENANT_ADMIN)!! }

    private fun directoryTenantCodes(): Set<String> =
        resourceTree.bindable().codesOf(PermissionTier.TENANT)

    private companion object {

        /** `tpl.tenant-admin` 的保留码（RC-9 自锁守卫）：定制时**必须**留着。 */
        const val RETAINED = "identity:role:manage"

        /** 另一条租户层码（用于"多一个/少一个"的差异断言）。 */
        const val OTHER = "identity:account:read"

        /** 测试用的 MANUAL 模板标识与它声明的角色 code。 */
        const val MANUAL_TEMPLATE = "tpl.custom-tenant-role"
        const val MANUAL_ROLE_CODE = "custom-tenant-role"
    }
}
