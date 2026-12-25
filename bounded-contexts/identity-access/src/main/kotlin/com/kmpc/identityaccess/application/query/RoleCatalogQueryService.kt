package com.kmpc.identityaccess.application.query

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.identityaccess.application.port.PermissionResourceRepository
import com.kmpc.identityaccess.application.port.RoleRepository
import com.kmpc.identityaccess.application.port.RoleTemplateRepository
import com.kmpc.identityaccess.domain.role.ResourceTree
import com.kmpc.identityaccess.domain.role.Role
import com.kmpc.identityaccess.domain.role.RoleAuthorityResolver
import com.kmpc.identityaccess.domain.role.RoleAuthoritySource
import com.kmpc.identityaccess.domain.role.RoleResourceOrigin
import com.kmpc.identityaccess.domain.role.RoleStatus
import com.kmpc.identityaccess.domain.role.RoleTemplate
import com.kmpc.identityaccess.domain.role.RoleTemplateCodeSet
import com.kmpc.identityaccess.domain.role.RoleTemplateStatus

/**
 * RM4 `TenantRoleCatalogView`：**租户角色目录与有效权限**（UC-Q-02）。
 *
 * @param roleId 角色 id
 * @param roleCode 角色 code（跨上下文自然键）
 * @param name 角色名
 * @param status 启停状态
 * @param builtin 内置（角色本体不可退役/改 code）
 * @param customizable 是否允许定制（界面按钮可用性）
 * @param isAssignable 是否可手工授予
 * @param resourceOrigin 来源态（**派生**自 `templateCode` + `customized`）
 * @param templateCode 引用的模板；自建为 null
 * @param templateStatus 模板状态；`null` 有两种含义，由 [templateMissing] 区分
 * @param templateMissing 引用的模板行**不存在**（fail-closed 提示：该角色当前解析出空权限集）
 * @param effectiveResourceCodes **有效权限码**（引用态＝模板当前码现算；定制态/自建态＝本地码；
 *   退役角色＝∅）
 * @param effectiveCodeSource 有效码的来源标注（见 [RoleAuthoritySource]）
 * @param effectiveCodeSourceNote 来源标注的中文文案（全集形态必须让界面显示它）
 * @param localResourceCodes 本地码。**必须与 [effectiveResourceCodes] 同时展示**：
 *   引用态下它为空集，只看它的人会以为"这个角色没有权限"
 * @param templateDiff 与模板的差异（仅定制态非空）
 * @param retiredNote 退役提示（退役角色非空）
 * @param permissions 有效码的展示信息（码 → 功能名/路径）
 */
data class TenantRoleCatalogView(
    val roleId: Long,
    val roleCode: String,
    val name: String,
    val status: RoleStatus,
    val builtin: Boolean,
    val customizable: Boolean,
    val isAssignable: Boolean,
    val resourceOrigin: RoleResourceOrigin,
    val templateCode: String?,
    val templateStatus: RoleTemplateStatus?,
    val templateMissing: Boolean,
    val effectiveResourceCodes: List<String>,
    val effectiveCodeSource: RoleAuthoritySource,
    val effectiveCodeSourceNote: String,
    val localResourceCodes: List<String>,
    val templateDiff: RoleResourceDiff,
    val retiredNote: String?,
    val permissions: List<ResourceDisplay>,
)

/**
 * 本地码与模板码集合的差异（RM4 的 `templateDiff`）。
 *
 * 只在**定制态**非空：引用态按定义没有差异（有效码就是模板码），
 * 自建态没有可比对象（没有模板）。两个字段都按码排序，便于前端稳定渲染与测试断言。
 *
 * @param added 本地有、模板没有的码
 * @param removed 模板有、本地没有的码
 */
data class RoleResourceDiff(
    val added: List<String>,
    val removed: List<String>,
) {
    /** 是否与模板完全一致（两个方向都为空）。 */
    val empty: Boolean get() = added.isEmpty() && removed.isEmpty()

    companion object {
        /** 不适用（引用态 / 自建态 / 退役角色）。 */
        val NOT_APPLICABLE: RoleResourceDiff = RoleResourceDiff(emptyList(), emptyList())
    }
}

/**
 * RM4 查询服务（蓝图 `query-readmodels.md` §5.2）。
 *
 * ## 一个租户一次查询就够
 *
 * 本租户角色数预计 < 50，因此 `roles.findAll()` 一次全量 + 一次模板批查即可，
 * 不做分页（蓝图 §2.3 的口径：若将来角色数上到千级，改 `role_code` 升序游标分页）。
 *
 * ## 有效码与差异都是**现算**
 *
 * `effectiveResourceCodes` / `templateDiff` 是"模板码集合 × 本地码"的函数，落库就是在读侧
 * 重新引入一份会过期的快照——而全集形态下模板码集合本身还是**目录的函数**，
 * 冻住它意味着"第二天新增一条码，界面就与实际鉴权结果不一致"。
 */
class RoleCatalogQueryService(
    private val roles: RoleRepository,
    private val templates: RoleTemplateRepository,
    private val permissionResources: PermissionResourceRepository,
    private val resourceTree: ResourceTree,
) {

    fun catalog(): List<TenantRoleCatalogView> {
        val all = roles.findAll()
        if (all.isEmpty()) return emptyList()

        // 一次批查覆盖全部引用态角色（与鉴权解析同口径：不得 N+1）
        val referenced = RoleAuthorityResolver.referencedTemplateCodes(all)
        val templatesByCode = if (referenced.isEmpty()) {
            emptyMap()
        } else {
            templates.findByCodes(referenced).associateBy { it.templateCode }
        }

        val tenantCodes = tenantPermissionCodes()
        val display = ResourceDisplayIndex(permissionResources.findAll())

        return all.map { role -> toView(role, templatesByCode, tenantCodes, display) }
    }

    /** 单个角色的视图（不存在返回 null；界面"角色详情/编辑"用）。 */
    fun role(roleId: Long): TenantRoleCatalogView? {
        val role = roles.findById(roleId) ?: return null
        val template = role.templateCode?.let { templates.findByCode(it) }
        val templateMap = if (template == null) emptyMap() else mapOf(template.templateCode to template)
        return toView(role, templateMap, tenantPermissionCodes(), ResourceDisplayIndex(permissionResources.findAll()))
    }

    private fun toView(
        role: Role,
        templatesByCode: Map<String, RoleTemplate>,
        tenantCodes: Set<String>,
        display: ResourceDisplayIndex,
    ): TenantRoleCatalogView {
        // 与鉴权解析**同一个**解析器：界面上的"有效权限"就是 filter 里判定的那套码。
        // 两处各写一份判据的后果是"界面显示有权限、实际 403"（蓝图 §1 的纪律）。
        val authority = RoleAuthorityResolver.resolveOne(role, templatesByCode[role.templateCode], tenantCodes)
        val effective = authority.codes.toSortedSet().toList()

        val template = templatesByCode[role.templateCode]

        return TenantRoleCatalogView(
            roleId = role.id,
            roleCode = role.code,
            name = role.name,
            status = role.status,
            builtin = role.builtin,
            customizable = role.customizable,
            isAssignable = role.isAssignable,
            resourceOrigin = role.resourceOrigin,
            templateCode = role.templateCode,
            templateStatus = template?.status,
            templateMissing = role.templateCode != null && template == null,
            effectiveResourceCodes = effective,
            effectiveCodeSource = authority.source,
            effectiveCodeSourceNote = sourceNoteOf(authority.source, template),
            localResourceCodes = role.localResourceCodes.toSortedSet().toList(),
            templateDiff = diffOf(role, template, tenantCodes),
            retiredNote = if (role.status == RoleStatus.RETIRED) {
                "该角色已退役：不参与权限解析（重启后恢复；已撤销的授予不会自动回来）"
            } else {
                null
            },
            permissions = effective.map { display.of(it) },
        )
    }

    /**
     * 与模板的差异（**仅定制态**非空）。
     *
     * 全集形态（`tpl.tenant-admin` 被定制过）下"模板码"＝查询期现算的目录全集，
     * 因此 `added` **恒为空**（本地码必须都是目录里的租户层码，R-INV-3）——
     * 差异只可能出现在 `removed` 一侧：展示出来就是"这个管理员比全集少了哪些码"，
     * 正是"脱离跟随"最直观的表现。
     */
    private fun diffOf(role: Role, template: RoleTemplate?, tenantCodes: Set<String>): RoleResourceDiff {
        if (role.resourceOrigin != RoleResourceOrigin.TEMPLATE_CUSTOMIZED || template == null) {
            return RoleResourceDiff.NOT_APPLICABLE
        }
        val templateCodes = when (val codeSet = template.codeSet) {
            is RoleTemplateCodeSet.Explicit -> codeSet.codes
            RoleTemplateCodeSet.AllTenantCodes -> tenantCodes
        }
        return RoleResourceDiff(
            added = (role.localResourceCodes - templateCodes).toSortedSet().toList(),
            removed = (templateCodes - role.localResourceCodes).toSortedSet().toList(),
        )
    }

    private fun sourceNoteOf(source: RoleAuthoritySource, template: RoleTemplate?): String = when (source) {
        RoleAuthoritySource.LOCAL -> "本角色自己的权限码（本地码）"
        RoleAuthoritySource.TEMPLATE_DECLARED -> "跟随模板 ${template?.templateCode} 声明的清单"
        RoleAuthoritySource.TEMPLATE_ALL_TENANT_CODES ->
            "跟随模板 ${template?.templateCode}：${RoleTemplateQueryService.ALL_TENANT_CODES_NOTE}"
        RoleAuthoritySource.EMPTY_TEMPLATE_MISSING ->
            "所引用模板不存在：权限为空（fail-closed，请联系平台侧核对模板登记）"
        RoleAuthoritySource.RETIRED -> "角色已退役：不产生权限"
    }

    private fun tenantPermissionCodes(): Set<String> =
        resourceTree.bindable().codesOf(PermissionTier.TENANT)
}
