package com.kmpc.identityaccess.application.query

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.identityaccess.application.port.PermissionResourceRepository
import com.kmpc.identityaccess.application.port.RoleRepository
import com.kmpc.identityaccess.application.port.RoleTemplateRepository
import com.kmpc.identityaccess.domain.role.ResourceTree
import com.kmpc.identityaccess.domain.role.Role
import com.kmpc.identityaccess.domain.role.RoleStatus
import com.kmpc.identityaccess.domain.role.RoleTemplate
import com.kmpc.identityaccess.domain.role.RoleTemplateCodeSet
import com.kmpc.identityaccess.domain.role.RoleTemplateCodeSetKind
import com.kmpc.identityaccess.domain.role.RoleTemplateStatus

/**
 * RM3 `TenantVisibleRoleTemplateView`：**租户可见的角色模板与权限资源**（UC-Q-01，需求 N3）。
 *
 * @param templateCode 模板标识（跨层引用键）
 * @param roleCode 采用时写进角色 `code` 的值（界面据此展示"采用后会叫这个名字"）
 * @param name 模板名
 * @param description 适用说明（给租户看"这个角色是干什么的"）
 * @param tenantCustomizable **"能不能改"**：决定界面的"修改"按钮是否可用；
 *   `false` 时提示"该角色由总控维护，不可定制"（三类教师角色）
 * @param isAssignable 采用后能否手工授予
 * @param permissions 模板的权限清单。`ALL_TENANT_CODES` 形态时，这份清单是**查询期从内存目录
 *   现算**的"当前全部租户层码"，不是模板表里的存量行
 * @param codeSetKind 码集合形态（界面据此决定要不要显示来源标注）
 * @param codeSetSource 码集合的来源标注（枚举）
 * @param codeSetSourceNote 来源标注的中文文案（见 [RoleTemplateQueryService.ALL_TENANT_CODES_NOTE]）
 * @param adoption 本租户的采用情况（角色已退役 ⇒ 视为 [RoleTemplateAdoption.NOT_ADOPTED]）
 * @param adoptedRoleId 本租户采用它建出的角色 id（未采用为 null）
 * @param adoptable 现在能不能采用
 * @param conflictRoleCode 占用 `roleCode` 的既有角色 code（含退役行）；无冲突为 null
 * @param adoptBlockedReason 不能采用的人话原因（[adoptable] 为 false 时非空）
 * @param templateRetired 该模板已退役（TM-5：既有引用继续有效，可以保持/定制/恢复）
 */
data class TenantVisibleRoleTemplateView(
    val templateCode: String,
    val roleCode: String,
    val name: String,
    val description: String?,
    val tenantCustomizable: Boolean,
    val isAssignable: Boolean,
    val permissions: List<ResourceDisplay>,
    val codeSetKind: RoleTemplateCodeSetKind,
    val codeSetSource: RoleTemplateCodeSetSource,
    val codeSetSourceNote: String,
    val adoption: RoleTemplateAdoption,
    val adoptedRoleId: Long?,
    val adoptable: Boolean,
    val conflictRoleCode: String?,
    val adoptBlockedReason: String?,
    val templateRetired: Boolean,
)

/** 模板码集合的来源标注（RM3 的 `codeSetSource`；与 [RoleTemplateCodeSetKind] 一一映射）。 */
enum class RoleTemplateCodeSetSource {
    /** 模板里**声明**的显式码（`p_role_template_resource`）。 */
    DECLARED,

    /**
     * **查询期从内存目录现算**的"当前全部租户层码"。
     *
     * 这份清单**明天会变**（目录多一条带权限码的菜单，它就多一条）。界面必须带上标注，
     * 否则租户会以为"总控给了我 30 个码"是一份固定清单，在定制时做出错误判断
     * （定制即脱离这条规则，此后不再跟随）。
     */
    ALL_TENANT_CODES_FROM_CATALOG,
}

/** 本租户对某模板的采用情况（RM3 的 `adoption`）。 */
enum class RoleTemplateAdoption {
    /** 未采用（含"曾采用但角色已退役"——退役的角色不再出现在角色目录里）。 */
    NOT_ADOPTED,

    /** 已采用且处于**引用态**（跟随模板）。 */
    ADOPTED_REF,

    /** 已采用且处于**定制态**（本地码生效，此后不跟随模板）。 */
    ADOPTED_CUSTOMIZED,
}

/**
 * RM3 查询服务（蓝图 `query-readmodels.md` §5.1）。
 *
 * ## 现算、不落库
 *
 * 本读模型**没有投影表**：模板清单与采用情况来自两张权威表（`p_role_template` + `t_role`），
 * 那个"全集形态的码清单"来自**内存目录**。落库就会在读侧再引入一份会过期的快照——
 * 正是本设计要消灭的根因。
 *
 * ## 只列租户用得上的模板
 *
 * `tier = PLATFORM` 的总控角色模板**不出现**（它们是总控自己的角色），
 * `tenantUsable = false` 的也不出现。例外只有一种：**本租户已经引用**的模板——
 * 即使它已退役（`templateRetired = true`）也列出来，否则界面会"看不到自己在用的角色从哪来"。
 */
class RoleTemplateQueryService(
    private val templates: RoleTemplateRepository,
    private val roles: RoleRepository,
    private val permissionResources: PermissionResourceRepository,
    private val resourceTree: ResourceTree,
) {

    fun visibleTemplates(): List<TenantVisibleRoleTemplateView> {
        val all = templates.findAll()
        if (all.isEmpty()) return emptyList()

        // 本租户对这些模板的采用情况：**一次**批查（不得按模板逐个点查）
        val adoptedByTemplate = roles
            .findAllByTemplateCodes(all.map { it.templateCode })
            .groupBy { it.templateCode }

        // 本租户的全部角色 code（含退役行）：AD-3 的冲突判定要看全部行，
        // 因为 `uk_t_role_tenant_code` 的唯一性也覆盖退役行
        val roleCodeOwners = roles.findAll().associateBy { it.code }

        val display = ResourceDisplayIndex(permissionResources.findAll())

        val visible = all.filter { view ->
            view.tier == PermissionTier.TENANT && view.tenantUsable &&
                (view.status == RoleTemplateStatus.ACTIVE || adoptedByTemplate.containsKey(view.templateCode))
        }

        return visible.map { template ->
            toView(template, adoptedByTemplate[template.templateCode].orEmpty(), roleCodeOwners, display)
        }
    }

    /** 单个模板的视图（不存在返回 null；总控模板与不可租用模板按"不存在"处理，与列表口径一致）。 */
    fun visibleTemplate(templateCode: String): TenantVisibleRoleTemplateView? =
        visibleTemplates().firstOrNull { it.templateCode == templateCode }

    private fun toView(
        template: RoleTemplate,
        adopted: List<Role>,
        roleCodeOwners: Map<String, Role>,
        display: ResourceDisplayIndex,
    ): TenantVisibleRoleTemplateView {
        // "角色已退役 ⇒ 视为未采用"：退役的角色不产生任何权限，界面把它当作"没在用"
        val activeAdopted = adopted.filter { it.status == RoleStatus.ACTIVE }

        val adoption = when {
            activeAdopted.isEmpty() -> RoleTemplateAdoption.NOT_ADOPTED
            activeAdopted.any { it.customized } -> RoleTemplateAdoption.ADOPTED_CUSTOMIZED
            else -> RoleTemplateAdoption.ADOPTED_REF
        }

        // AD-3 冲突：这个 roleCode 已属于本租户的**别的来源**（自建角色、另一个模板的角色）
        val owner = roleCodeOwners[template.roleCode]
        val conflictRoleCode = if (owner != null && owner.templateCode != template.templateCode) {
            owner.code
        } else {
            null
        }

        val blockedReason = when {
            template.status != RoleTemplateStatus.ACTIVE ->
                "该模板已退役，不能再采用（已引用的租户不受影响）"

            conflictRoleCode != null ->
                "本租户已有一个 code 为 $conflictRoleCode 的角色（来源：" +
                    "${roleCodeOwners[conflictRoleCode]?.templateCode ?: "自建"}），" +
                    "采用会产生两个同 code 的角色，因此被拒"

            adoption != RoleTemplateAdoption.NOT_ADOPTED -> null

            // 同模板的角色存在但已退役：采用会幂等命中那个退役角色（发件箱重复投递是常态），
            // 因此这里明确提示"先重启它"，而不是让界面给出一个点了没反应的按钮
            adopted.any { it.status == RoleStatus.RETIRED } ->
                "本租户采用过它，但那一个角色已退役：先重启该角色（或改名后再采用）"

            else -> null
        }

        return TenantVisibleRoleTemplateView(
            templateCode = template.templateCode,
            roleCode = template.roleCode,
            name = template.name,
            description = template.description,
            tenantCustomizable = template.tenantCustomizable,
            isAssignable = template.isAssignable,
            permissions = permissionCodesOf(template).map { display.of(it) },
            codeSetKind = template.codeSet.kind,
            codeSetSource = codeSetSourceOf(template),
            codeSetSourceNote = codeSetSourceNoteOf(template),
            adoption = adoption,
            adoptedRoleId = activeAdopted.firstOrNull()?.id,
            adoptable = blockedReason == null,
            conflictRoleCode = conflictRoleCode,
            adoptBlockedReason = blockedReason,
            templateRetired = template.status == RoleTemplateStatus.RETIRED,
        )
    }

    /**
     * 模板的**码清单**（现算）。
     *
     * `EXPLICIT` 形态 = 声明里的码；`ALL_TENANT_CODES` 形态 = **内存目录**里全部
     * `tier = TENANT` 的码（0 次 DB，与鉴权解析取**同一份**目录——两处取不同来源会出现
     * "界面有权限、实际 403"这类最难排查的不一致）。
     */
    private fun permissionCodesOf(template: RoleTemplate): List<String> = when (val codeSet = template.codeSet) {
        is RoleTemplateCodeSet.Explicit -> codeSet.codes.toSortedSet().toList()
        RoleTemplateCodeSet.AllTenantCodes -> tenantPermissionCodes().toList()
    }

    private fun tenantPermissionCodes(): Set<String> =
        resourceTree.bindable().codesOf(PermissionTier.TENANT).toSortedSet()

    private fun codeSetSourceOf(template: RoleTemplate): RoleTemplateCodeSetSource =
        when (template.codeSet.kind) {
            RoleTemplateCodeSetKind.EXPLICIT -> RoleTemplateCodeSetSource.DECLARED
            RoleTemplateCodeSetKind.ALL_TENANT_CODES -> RoleTemplateCodeSetSource.ALL_TENANT_CODES_FROM_CATALOG
        }

    private fun codeSetSourceNoteOf(template: RoleTemplate): String =
        when (template.codeSet.kind) {
            RoleTemplateCodeSetKind.EXPLICIT -> DECLARED_NOTE
            RoleTemplateCodeSetKind.ALL_TENANT_CODES -> ALL_TENANT_CODES_NOTE
        }

    companion object {

        /** `EXPLICIT` 形态的来源标注文案。 */
        const val DECLARED_NOTE: String = "总控声明的一份固定清单"

        /**
         * `ALL_TENANT_CODES` 形态的来源标注文案（维护者要求的原话，界面必须原样展示）。
         *
         * 内容是**必须让租户看得见**的代价：这份清单会随目录增长，定制即脱离这条规则。
         */
        const val ALL_TENANT_CODES_NOTE: String = "全部租户层码（随目录变化）"
    }
}
