package com.kmpc.identityaccess.application.query

import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.identityaccess.application.port.PermissionResourceRepository
import com.kmpc.identityaccess.application.port.RoleTemplateRepository
import com.kmpc.identityaccess.domain.role.ResourceTree
import com.kmpc.identityaccess.domain.role.RoleTemplate
import com.kmpc.identityaccess.domain.role.RoleTemplateCodeSet
import com.kmpc.identityaccess.domain.role.RoleTemplateCodeSetKind
import com.kmpc.identityaccess.domain.role.RoleTemplateStatus
import com.kmpc.identityaccess.domain.role.TemplateSource

/**
 * RM2 `PlatformRoleTemplateView`：**总控角色模板管理视图**（`query-readmodels.md` §4）。
 *
 * @param templateCode 模板标识（跨层引用键，列表按它升序）
 * @param roleCode 采用时写进租户角色的 `code`
 * @param name 模板名
 * @param description 适用说明
 * @param tier 归属层（`TENANT` / `PLATFORM`）
 * @param tenantUsable 是否允许被租户采用
 * @param tenantCustomizable 采用后租户能否定制
 * @param isAssignable 采用后能否手工授予
 * @param source 来源（`BUILTIN` 出厂声明 / `MANUAL` 总控创建）
 * @param status 生命周期状态（`ACTIVE` / `RETIRED`）
 * @param codeSetKind 码集合形态（`EXPLICIT` / `ALL_TENANT_CODES`）
 * @param codeSetSource 码集合来源标注（枚举；`ALL_TENANT_CODES` 时是"查询期从目录现算"）
 * @param codeSetSourceNote 来源标注的中文文案
 * @param permissions 模板**当前**的权限清单。`ALL_TENANT_CODES` 形态时这份清单是查询期现算的
 *   "当前全部租户层码"，不是模板表里的存量行；`EXPLICIT` 形态时来自 `p_role_template_resource`
 */
data class PlatformRoleTemplateView(
    val templateCode: String,
    val roleCode: String,
    val name: String,
    val description: String?,
    val tier: PermissionTier,
    val tenantUsable: Boolean,
    val tenantCustomizable: Boolean,
    val isAssignable: Boolean,
    val source: TemplateSource,
    val status: RoleTemplateStatus,
    val codeSetKind: RoleTemplateCodeSetKind,
    val codeSetSource: RoleTemplateCodeSetSource,
    val codeSetSourceNote: String,
    val permissions: List<ResourceDisplay>,
)

/**
 * RM2 查询服务：**全量**模板清单（含退役与 `PLATFORM` 层），无分页，按 `templateCode` 升序。
 *
 * ## 为什么没有任何投影表
 *
 * `query-readmodels.md` §4.4 的结论：RM2 的字段全部来自 `p_role_template` 一行 + 码集合
 * （`p_role_template_resource` 或内存目录），一次全量读 + 一次权限码目录读就能算完；
 * 多一张投影表只会多一份会过期的副本。模板数量是"几个到几十个"的量级（每个模板对应一个
 * 产品角色），不构成查询预算问题。
 *
 * ## 与 RM3 的关系
 *
 * 两者共用 [ResourceDisplayIndex] 与"码集合怎么取"的口径，但**过滤条件不同**：
 * RM3 只给租户看 `tier = TENANT && tenantUsable` 的**在架**模板，RM2 是总控视角，看全部。
 * 因此这里不复用 `RoleTemplateQueryService` 的过滤，只复用展示映射。
 */
class RoleTemplateAdminQueryService(
    private val templates: RoleTemplateRepository,
    private val permissionResources: PermissionResourceRepository,
    private val resourceTree: ResourceTree,
) {

    fun allTemplates(): List<PlatformRoleTemplateView> {
        val display = ResourceDisplayIndex(permissionResources.findAll())
        return templates.findAll().map { template -> toView(template, display) }
    }

    private fun toView(template: RoleTemplate, display: ResourceDisplayIndex): PlatformRoleTemplateView =
        PlatformRoleTemplateView(
            templateCode = template.templateCode,
            roleCode = template.roleCode,
            name = template.name,
            description = template.description,
            tier = template.tier,
            tenantUsable = template.tenantUsable,
            tenantCustomizable = template.tenantCustomizable,
            isAssignable = template.isAssignable,
            source = template.source,
            status = template.status,
            codeSetKind = template.codeSetKind,
            codeSetSource = codeSetSourceOf(template.codeSetKind),
            codeSetSourceNote = codeSetSourceNoteOf(template.codeSetKind),
            permissions = codesOf(template).map { display.of(it) },
        )

    /**
     * 模板**当前**的码集合（与解析路径同源，见 `RoleTemplate.currentCodes`）。
     *
     * `ALL_TENANT_CODES` 形态取内存目录（0 次 DB）：这是刻意的——存快照就会出现
     * "目录新增的码到不了模板/存量角色"的老问题。
     */
    private fun codesOf(template: RoleTemplate): List<String> = when (val codeSet = template.codeSet) {
        is RoleTemplateCodeSet.Explicit -> codeSet.codes.toSortedSet().toList()
        RoleTemplateCodeSet.AllTenantCodes -> tenantPermissionCodes().toList()
    }

    private fun tenantPermissionCodes(): Set<String> =
        resourceTree.bindable().codesOf(PermissionTier.TENANT).toSortedSet()

    private fun codeSetSourceOf(kind: RoleTemplateCodeSetKind): RoleTemplateCodeSetSource = when (kind) {
        RoleTemplateCodeSetKind.EXPLICIT -> RoleTemplateCodeSetSource.DECLARED
        RoleTemplateCodeSetKind.ALL_TENANT_CODES -> RoleTemplateCodeSetSource.ALL_TENANT_CODES_FROM_CATALOG
    }

    private fun codeSetSourceNoteOf(kind: RoleTemplateCodeSetKind): String = when (kind) {
        RoleTemplateCodeSetKind.EXPLICIT -> RoleTemplateQueryService.DECLARED_NOTE
        RoleTemplateCodeSetKind.ALL_TENANT_CODES -> RoleTemplateQueryService.ALL_TENANT_CODES_NOTE
    }
}
