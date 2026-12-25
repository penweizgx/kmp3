package com.kmpc.identityaccess.api

import com.kmpc.contracts.port.PlatformOperatorDirectoryPort
import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.identityaccess.application.query.PlatformRoleTemplateView
import com.kmpc.identityaccess.application.query.ResourceDisplay
import com.kmpc.identityaccess.application.query.RoleTemplateAdminQueryService
import com.kmpc.identityaccess.application.query.RoleTemplateCodeSetSource
import com.kmpc.identityaccess.application.role.DefineRoleTemplateCmd
import com.kmpc.identityaccess.application.role.DefineRoleTemplateHandler
import com.kmpc.identityaccess.application.role.RetireRoleTemplateCmd
import com.kmpc.identityaccess.application.role.RetireRoleTemplateHandler
import com.kmpc.identityaccess.application.role.ReviseRoleTemplateCmd
import com.kmpc.identityaccess.application.role.ReviseRoleTemplateHandler
import com.kmpc.identityaccess.application.role.ReviveRoleTemplateCmd
import com.kmpc.identityaccess.application.role.ReviveRoleTemplateHandler
import com.kmpc.identityaccess.domain.role.RoleTemplateCodeSetKind
import com.kmpc.identityaccess.domain.role.RoleTemplateStatus
import com.kmpc.identityaccess.domain.role.TemplateSource
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * 总控侧角色模板管理端点（RM2 只读清单 + PC1~PC4 写命令，动作语义放路径）。
 * 均先经 [PlatformOperatorGuard] 判平台身份再做业务校验，且不接收 `X-Tenant-Id`。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
@RestController
@RequestMapping("/api/identity/platform")
class PlatformRoleTemplateController(
    private val roleTemplates: RoleTemplateAdminQueryService,
    private val defineTemplate: DefineRoleTemplateHandler,
    private val reviseTemplate: ReviseRoleTemplateHandler,
    private val retireTemplate: RetireRoleTemplateHandler,
    private val reviveTemplate: ReviveRoleTemplateHandler,
    operators: PlatformOperatorDirectoryPort,
) {

    private val operatorGuard = PlatformOperatorGuard(operators)

    /**
     * RM2：全量模板清单（含退役与 `PLATFORM` 层），按 `templateCode` 升序，不分页。
     *
     * 无分页是刻意的：模板数量与产品角色同量级（几个到几十个），分页只会让"规则式全集模板
     * 的权限清单要跨页拼"这种坑出现；而租户可见的那份清单（RM3）本来也是全量。
     */
    @GetMapping("/role-templates")
    fun listRoleTemplates(
        @AuthenticationPrincipal principal: AccountPrincipal,
    ): ApiResponse<List<PlatformRoleTemplateViewResponse>> {
        operatorGuard.requireOperator(principal, TEMPLATE_DENIED_MESSAGE)
        return ApiResponse.ok(roleTemplates.allTemplates().map { PlatformRoleTemplateViewResponse.of(it) })
    }

    /**
     * PC1：定义一份总控维护的模板。
     *
     * 码集合形态固定 `EXPLICIT`、来源固定 `MANUAL`（入参里没有这两个字段，见 [DefineRoleTemplateRequest]）：
     * `ALL_TENANT_CODES` 只允许出厂声明（`T-INV-11`），后台没有任何路径该造出它。
     */
    @PostMapping("/role-templates/define")
    fun defineRoleTemplate(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @RequestBody request: DefineRoleTemplateRequest,
    ): ApiResponse<Nothing?> {
        operatorGuard.requireOperator(principal, TEMPLATE_DENIED_MESSAGE)
        defineTemplate.handle(request.toCommand())
        return ApiResponse.ok()
    }

    /**
     * PC2：修订模板（展示字段 / 交付面开关 / 显式码集合 / 保留码）。
     *
     * **整条命令只发一条 `PE2`**：`changedFields` 是三次聚合调用结果的并集（见 `ReviseRoleTemplateHandler`）。
     */
    @PostMapping("/role-templates/revise")
    fun reviseRoleTemplate(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @RequestBody request: ReviseRoleTemplateRequest,
    ): ApiResponse<Nothing?> {
        operatorGuard.requireOperator(principal, TEMPLATE_DENIED_MESSAGE)
        reviseTemplate.handle(request.toCommand())
        return ApiResponse.ok()
    }

    /** PC3：退役模板（`ACTIVE → RETIRED`，不撤权：既有引用继续解析）。 */
    @PostMapping("/role-templates/retire")
    fun retireRoleTemplate(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @RequestBody request: RoleTemplateCodeRequest,
    ): ApiResponse<Nothing?> {
        operatorGuard.requireOperator(principal, TEMPLATE_DENIED_MESSAGE)
        retireTemplate.handle(RetireRoleTemplateCmd(templateCode = request.templateCode))
        return ApiResponse.ok()
    }

    /** PC4：重启模板（`RETIRED → ACTIVE`，重新允许被新采用）。 */
    @PostMapping("/role-templates/revive")
    fun reviveRoleTemplate(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @RequestBody request: RoleTemplateCodeRequest,
    ): ApiResponse<Nothing?> {
        operatorGuard.requireOperator(principal, TEMPLATE_DENIED_MESSAGE)
        reviveTemplate.handle(ReviveRoleTemplateCmd(templateCode = request.templateCode))
        return ApiResponse.ok()
    }

    private companion object {

        /**
         * 403 文案：既说清"为什么"，也说清"怎么办"（登记平台管理员的入口在 `docs/RUNBOOK.md`）。
         *
         * 与 MC1 的文案分开：模板 CRUD 是"总控后台的日常操作"，把"请改用配置驱动 runner"
         * 塞进这里只会误导调用方。
         */
        const val TEMPLATE_DENIED_MESSAGE =
            "总控侧端点：当前账号不是平台管理员。" +
                "角色模板管理只对登记在 p_platform_operator 上、且持有 platform-admin 伞角色的平台管理员开放" +
                "（见 docs/RUNBOOK.md 的'登记平台管理员'）；其他账号一律 403（fail-closed）。" +
                "平台层权限码 platform:role-template:* 尚未进资源目录（SD-3），因此本组端点不走 @PreAuthorize；" +
                "调用时不要带 X-Tenant-Id（模板是平台级事实）。"
    }
}

/**
 * RM2 的单行响应（字段与 `query-readmodels.md` §4.2 一一对应）。
 *
 * `resourceCodes` 与 `resourceNodes` 两列合并成 [permissions]：同一份码集合 + 展示信息，
 * 拆成两列会让前端拿到两份可以互相矛盾的码清单（见该文档 §4.2 的"落地口径"）。
 */
data class PlatformRoleTemplateViewResponse(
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
) {

    companion object {
        fun of(view: PlatformRoleTemplateView): PlatformRoleTemplateViewResponse = PlatformRoleTemplateViewResponse(
            templateCode = view.templateCode,
            roleCode = view.roleCode,
            name = view.name,
            description = view.description,
            tier = view.tier,
            tenantUsable = view.tenantUsable,
            tenantCustomizable = view.tenantCustomizable,
            isAssignable = view.isAssignable,
            source = view.source,
            status = view.status,
            codeSetKind = view.codeSetKind,
            codeSetSource = view.codeSetSource,
            codeSetSourceNote = view.codeSetSourceNote,
            permissions = view.permissions,
        )
    }
}

/**
 * PC1 请求体。
 *
 * **没有 `codeSetKind`**：定义入口只产出手工维护的 `EXPLICIT` 模板；
 * `ALL_TENANT_CODES` 形态是出厂声明（`BuiltinRoleTemplates`）的专属（`T-INV-11`）。
 *
 * `resourceCodes` 允许空数组（`TM-3`：还没配权限的出厂定义），也允许缺省（等同空）。
 */
data class DefineRoleTemplateRequest(
    val templateCode: String,
    val roleCode: String,
    val name: String,
    val description: String? = null,
    val tier: PermissionTier,
    val tenantUsable: Boolean,
    val tenantCustomizable: Boolean,
    val isAssignable: Boolean,
    val resourceCodes: List<String> = emptyList(),
    val retainedCodes: List<String> = emptyList(),
) {

    fun toCommand(): DefineRoleTemplateCmd = DefineRoleTemplateCmd(
        templateCode = templateCode,
        roleCode = roleCode,
        name = name,
        description = description,
        tier = tier,
        tenantUsable = tenantUsable,
        tenantCustomizable = tenantCustomizable,
        isAssignable = isAssignable,
        resourceCodes = resourceCodes,
        retainedCodes = retainedCodes,
    )
}

/**
 * PC2 请求体。
 *
 * `resourceCodes` / `retainedCodes` 为 `null` = **不改**（缺省即不改）：
 * 用"空数组 = 清空"与"缺省 = 不改"区分两种意图，客户端不必回传它没打算改的字段。
 * `tier` 与 `codeSetKind` 不在入参里：两者都是不可变的（改它们等于换一个模板）。
 */
data class ReviseRoleTemplateRequest(
    val templateCode: String,
    val name: String,
    val description: String? = null,
    val tenantUsable: Boolean,
    val tenantCustomizable: Boolean,
    val isAssignable: Boolean,
    val resourceCodes: List<String>? = null,
    val retainedCodes: List<String>? = null,
) {

    fun toCommand(): ReviseRoleTemplateCmd = ReviseRoleTemplateCmd(
        templateCode = templateCode,
        name = name,
        description = description,
        tenantUsable = tenantUsable,
        tenantCustomizable = tenantCustomizable,
        isAssignable = isAssignable,
        resourceCodes = resourceCodes,
        retainedCodes = retainedCodes,
    )
}

/** PC3/PC4 请求体：只带模板标识。 */
data class RoleTemplateCodeRequest(
    val templateCode: String,
)
