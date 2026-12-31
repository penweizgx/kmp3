package com.kmpc.identityaccess.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.identityaccess.application.query.ResourceDisplay
import com.kmpc.identityaccess.application.query.RoleCatalogQueryService
import com.kmpc.identityaccess.application.query.RoleResourceDiff
import com.kmpc.identityaccess.application.query.RoleTemplateAdoption
import com.kmpc.identityaccess.application.query.RoleTemplateCodeSetSource
import com.kmpc.identityaccess.application.query.RoleTemplateQueryService
import com.kmpc.identityaccess.application.query.TenantRoleCatalogView
import com.kmpc.identityaccess.application.query.TenantVisibleRoleTemplateView
import com.kmpc.identityaccess.application.role.AdoptRoleTemplateCmd
import com.kmpc.identityaccess.application.role.AdoptRoleTemplateHandler
import com.kmpc.identityaccess.application.role.ChangeRoleResourcesCmd
import com.kmpc.identityaccess.application.role.ChangeRoleResourcesHandler
import com.kmpc.identityaccess.application.role.DefineRoleCmd
import com.kmpc.identityaccess.application.role.DefineRoleHandler
import com.kmpc.identityaccess.application.role.RestoreTenantRoleToTemplateCmd
import com.kmpc.identityaccess.application.role.RestoreTenantRoleToTemplateHandler
import com.kmpc.identityaccess.application.role.RetireRoleCmd
import com.kmpc.identityaccess.application.role.RetireRoleHandler
import com.kmpc.identityaccess.application.role.ReviveRoleCmd
import com.kmpc.identityaccess.application.role.ReviveRoleHandler
import com.kmpc.identityaccess.domain.role.RoleAuthoritySource
import com.kmpc.identityaccess.domain.role.RoleResourceOrigin
import com.kmpc.identityaccess.domain.role.RoleStatus
import com.kmpc.identityaccess.domain.role.RoleTemplateCodeSetKind
import com.kmpc.identityaccess.domain.role.RoleTemplateStatus
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * 租户侧角色模板读与租户角色管理端点（复用 `identity:role:read` / `identity:role:manage`）。
 * 仅 GET/POST 且动作语义放路径，租户一律取自 `X-Tenant-Id`（总控模板 CRUD 不在此控制器）。
 * 详见 `docs/backend/design-notes/identity-access.md` 与 `docs/backend/api/identity.md`。
 */
@RestController
@RequestMapping("/api/identity")
class RoleController(
    private val templates: RoleTemplateQueryService,
    private val roles: RoleCatalogQueryService,
    private val adoptRoleTemplate: AdoptRoleTemplateHandler,
    private val defineRole: DefineRoleHandler,
    private val changeRoleResources: ChangeRoleResourcesHandler,
    private val restoreToTemplate: RestoreTenantRoleToTemplateHandler,
    private val retireRole: RetireRoleHandler,
    private val reviveRole: ReviveRoleHandler,
) {

    /**
     * RM3：本租户**可见**的角色模板与各自的权限清单（UC-Q-01）。
     *
     * `codeSetSource = ALL_TENANT_CODES_FROM_CATALOG` + `codeSetSourceNote = "全部租户层码（随目录变化）"`
     * 的模板（`tpl.tenant-admin`），其 `permissions` 是**查询期现算**的目录全集而不是固定清单：
     * 前端**必须**把这条标注展示出来（`requirements.md` TM-8 的代价要让租户看得见）。
     */
    @GetMapping("/role-templates")
    @PreAuthorize("hasAuthority('identity:role:read')")
    fun roleTemplates(): ApiResponse<List<RoleTemplateViewResponse>> =
        ApiResponse.ok(templates.visibleTemplates().map { RoleTemplateViewResponse.of(it) })

    /**
     * RM4：本租户角色目录与**有效权限**（UC-Q-02）。
     *
     * 响应同时给出 `effectiveResourceCodes` 与 `localResourceCodes`：
     * 引用态下后者是空集，只看它会得出"这个角色没有权限"的错误结论（ADR-0008 要求写清的一处）。
     */
    @GetMapping("/roles")
    @PreAuthorize("hasAuthority('identity:role:read')")
    fun roles(): ApiResponse<List<TenantRoleViewResponse>> =
        ApiResponse.ok(roles.catalog().map { TenantRoleViewResponse.of(it) })

    /** 单个角色的 RM4 视图（编辑页用它拿差异与有效码）。 */
    @GetMapping("/roles/{roleId}")
    @PreAuthorize("hasAuthority('identity:role:read')")
    fun role(@PathVariable roleId: Long): ApiResponse<TenantRoleViewResponse> =
        ApiResponse.ok(
            TenantRoleViewResponse.of(
                roles.role(roleId) ?: throw BizException(ErrorCode.ROLE_NOT_FOUND, "角色不存在：$roleId"),
            ),
        )

    /**
     * TC2：自建租户角色（`LOCAL` 态，不引用模板）。
     *
     * 刻意不暴露 `builtin` 与 `customizable`：客户端不得自造内置角色（内置角色不可退役）
     * 或不可改码角色（自建角色本无模板可跟随）。
     */
    @PostMapping("/roles")
    @PreAuthorize("hasAuthority('identity:role:manage')")
    fun defineRole(@RequestBody request: DefineRoleRequest): ApiResponse<DefineRoleResponse> {
        val result = defineRole.handle(
            DefineRoleCmd(
                name = request.name,
                code = request.code,
                localResourceCodes = request.localResourceCodes.toSet(),
                builtin = false,
                isAssignable = request.isAssignable,
                customizable = true,
            ),
        )
        return ApiResponse.ok(DefineRoleResponse(roleId = result.roleId, roleCode = result.code))
    }

    /**
     * TC1：采用角色模板（建引用态角色）。
     *
     * 幂等：同一模板重复采用返回既有角色（`adopted = false`），不新建、不报错
     * （入驻事件重复投递是常态，界面重复点击也是常态）。同 code 的**异来源**角色存在则拒绝（AD-3）。
     */
    @PostMapping("/roles/adopt-template")
    @PreAuthorize("hasAuthority('identity:role:manage')")
    fun adoptTemplate(@RequestBody request: AdoptRoleTemplateRequest): ApiResponse<AdoptRoleTemplateResponse> {
        val result = adoptRoleTemplate.handle(AdoptRoleTemplateCmd(templateCode = request.templateCode))
        return ApiResponse.ok(
            AdoptRoleTemplateResponse(roleId = result.roleId, roleCode = result.code, adopted = result.adopted),
        )
    }

    /**
     * TC3：全量替换角色的本地权限码。
     *
     * 引用态角色**必须**带 `confirmDetachFromTemplate = true`：改它的权限码等于"脱离跟随模板"，
     * 这是状态迁移而不是一次普通改动（不带则 400，fail-closed）。
     */
    @PostMapping("/roles/{roleId}/resources/change")
    @PreAuthorize("hasAuthority('identity:role:manage')")
    fun changeResources(
        @PathVariable roleId: Long,
        @RequestBody request: ChangeRoleResourcesRequest,
    ): ApiResponse<Nothing?> {
        changeRoleResources.handle(
            ChangeRoleResourcesCmd(
                roleId = roleId,
                localResourceCodes = request.localResourceCodes.toSet(),
                confirmDetachFromTemplate = request.confirmDetachFromTemplate,
            ),
        )
        return ApiResponse.ok()
    }

    /** PC5（租户侧）：定制态 ⇒ 引用态（丢弃本地码，恢复跟随模板）。 */
    @PostMapping("/roles/{roleId}/template/restore")
    @PreAuthorize("hasAuthority('identity:role:manage')")
    fun restoreTemplate(@PathVariable roleId: Long): ApiResponse<Nothing?> {
        restoreToTemplate.handle(RestoreTenantRoleToTemplateCmd(roleId = roleId))
        return ApiResponse.ok()
    }

    /**
     * TC4：退役角色。
     *
     * 三条前置由聚合把关：内置角色不可退役、必须 `ACTIVE`、**生效授予数为 0**。
     * 生效授予数由 staffing 提供（`StaffDirectoryPort.countActiveGrants`）——
     * 拿不到这个事实就不能退役（"用户名下还挂着这个角色"时退役等于静默剥夺他的权限）。
     */
    @PostMapping("/roles/{roleId}/retire")
    @PreAuthorize("hasAuthority('identity:role:manage')")
    fun retire(@PathVariable roleId: Long): ApiResponse<Nothing?> {
        retireRole.handle(RetireRoleCmd(roleId = roleId))
        return ApiResponse.ok()
    }

    /** TC5：重启角色（不恢复已撤销的授予关系）。 */
    @PostMapping("/roles/{roleId}/revive")
    @PreAuthorize("hasAuthority('identity:role:manage')")
    fun revive(@PathVariable roleId: Long): ApiResponse<Nothing?> {
        reviveRole.handle(ReviveRoleCmd(roleId = roleId))
        return ApiResponse.ok()
    }
}

/** 自建租户角色请求（TC2）。刻意不开放 `builtin` / `customizable`。 */
data class DefineRoleRequest(
    /** 角色名称。 */
    val name: String,
    /** 角色 code（租户内唯一）。 */
    val code: String,
    /** 初始绑定的**全量**本地权限码清单。 */
    val localResourceCodes: List<String> = emptyList(),
    /** 是否允许手工授予（默认 true）。 */
    val isAssignable: Boolean = true,
)

/** 自建租户角色响应。 */
data class DefineRoleResponse(
    val roleId: Long,
    val roleCode: String,
)

/** 采用模板请求。 */
data class AdoptRoleTemplateRequest(
    /** 模板标识（`tpl.*`）。 */
    val templateCode: String,
)

/** 采用模板响应。 */
data class AdoptRoleTemplateResponse(
    val roleId: Long,
    val roleCode: String,
    /** 本次是否新建（`false` = 幂等命中既有角色）。 */
    val adopted: Boolean,
)

/** 变更角色权限请求。 */
data class ChangeRoleResourcesRequest(
    /** 替换后的**全量**本地权限码清单。 */
    val localResourceCodes: List<String> = emptyList(),
    /** 确认"这次改动让角色从引用态转为定制态（不再跟随模板）"。 */
    val confirmDetachFromTemplate: Boolean = false,
)

/** RM3 响应：模板 + 权限清单 + 本租户采用情况。 */
data class RoleTemplateViewResponse(
    val templateCode: String,
    val roleCode: String,
    val name: String,
    val description: String?,
    val tenantCustomizable: Boolean,
    val isAssignable: Boolean,
    val codeSetKind: RoleTemplateCodeSetKind,
    val codeSetSource: RoleTemplateCodeSetSource,
    /** 来源标注文案；`ALL_TENANT_CODES_FROM_CATALOG` 时是"全部租户层码（随目录变化）"。 */
    val codeSetSourceNote: String,
    val permissions: List<ResourceDisplay>,
    val adoption: RoleTemplateAdoption,
    val adoptedRoleId: Long?,
    val adoptable: Boolean,
    val conflictRoleCode: String?,
    val adoptBlockedReason: String?,
    val templateRetired: Boolean,
) {
    companion object {
        fun of(view: TenantVisibleRoleTemplateView): RoleTemplateViewResponse = RoleTemplateViewResponse(
            templateCode = view.templateCode,
            roleCode = view.roleCode,
            name = view.name,
            description = view.description,
            tenantCustomizable = view.tenantCustomizable,
            isAssignable = view.isAssignable,
            codeSetKind = view.codeSetKind,
            codeSetSource = view.codeSetSource,
            codeSetSourceNote = view.codeSetSourceNote,
            permissions = view.permissions,
            adoption = view.adoption,
            adoptedRoleId = view.adoptedRoleId,
            adoptable = view.adoptable,
            conflictRoleCode = view.conflictRoleCode,
            adoptBlockedReason = view.adoptBlockedReason,
            templateRetired = view.templateRetired,
        )
    }
}

/** RM4 响应：角色 + 来源态 + 有效权限 + 与模板的差异。 */
data class TenantRoleViewResponse(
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
    /** 引用的模板行不存在（fail-closed：该角色当前解析出空权限集）。 */
    val templateMissing: Boolean,
    /** **有效**权限码（这就是鉴权判定用的那一套）。 */
    val effectiveResourceCodes: List<String>,
    val effectiveCodeSource: RoleAuthoritySource,
    /** 有效码来源文案；规则式全集时含"全部租户层码（随目录变化）"。 */
    val effectiveCodeSourceNote: String,
    /**
     * 本地码（**必须**与 [effectiveResourceCodes] 同时展示）。
     *
     * ⚠️ **不要按"引用态 ⇒ 空集"处理**（权威表述见 `docs/API.md` §5.7）：引用态的鉴权码由
     * 模板现算、不看本地码，但本地码**可以非空**，有两种情形：
     * ① `POST /roles/adopt-template` 新建/新采用出来的引用态角色，本地码确实是空集；
     * ② MC1 迁移（`POST .../migrate-to-templates`）过来的引用态角色，本地码被**刻意保留**
     *    ——那是"权限只增不减"的事后核对依据与**回滚依据**。实测演示租户的 `tpl.tenant-admin`
     *    就是这一种：有效码 34 条、本地码仍有 32 条（差的两条是迁移后目录才新增的）。
     * 对非空的本地码，界面要如实说明"这是**历史快照**、不参与鉴权、仅作回滚依据"。
     */
    val localResourceCodes: List<String>,
    val templateDiff: RoleResourceDiff,
    val retiredNote: String?,
    val permissions: List<ResourceDisplay>,
) {
    companion object {
        fun of(view: TenantRoleCatalogView): TenantRoleViewResponse = TenantRoleViewResponse(
            roleId = view.roleId,
            roleCode = view.roleCode,
            name = view.name,
            status = view.status,
            builtin = view.builtin,
            customizable = view.customizable,
            isAssignable = view.isAssignable,
            resourceOrigin = view.resourceOrigin,
            templateCode = view.templateCode,
            templateStatus = view.templateStatus,
            templateMissing = view.templateMissing,
            effectiveResourceCodes = view.effectiveResourceCodes,
            effectiveCodeSource = view.effectiveCodeSource,
            effectiveCodeSourceNote = view.effectiveCodeSourceNote,
            localResourceCodes = view.localResourceCodes,
            templateDiff = view.templateDiff,
            retiredNote = view.retiredNote,
            permissions = view.permissions,
        )
    }
}
