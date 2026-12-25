package com.kmpc.identityaccess.api

import com.kmpc.contracts.port.PlatformOperatorDirectoryPort
import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.identityaccess.application.role.MigrateTenantRolesToTemplatesCmd
import com.kmpc.identityaccess.application.role.MigrateTenantRolesToTemplatesHandler
import com.kmpc.identityaccess.application.role.TenantRoleMigrationReport
import com.kmpc.identityaccess.domain.role.RoleMigrationSkipReason
import com.kmpc.identityaccess.domain.role.RoleResourceOrigin
import com.kmpc.platform.persistence.tenant.TenantContext
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * 总控侧存量角色迁移端点（MC1）。经 [PlatformOperatorGuard] 做平台身份判定，不写 `@PreAuthorize`。
 * `tenantId` 显式放请求体，调用时勿带 `X-Tenant-Id`；日常迁移优先使用 `RoleTemplateMigrationRunner`。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
@RestController
@RequestMapping("/api/identity/platform")
class PlatformRoleMigrationController(
    private val migrate: MigrateTenantRolesToTemplatesHandler,
    private val operators: PlatformOperatorDirectoryPort,
) {

    /** 存量角色迁移（MC1）：按租户执行，幂等，支持 `dryRun`（只报告不写库）。 */
    @PostMapping("/roles/migrate-to-templates")
    fun migrateToTemplates(
        @AuthenticationPrincipal principal: AccountPrincipal,
        @RequestBody request: MigrateTenantRolesRequest,
    ): ApiResponse<TenantRoleMigrationResponse> {
        operatorGuard.requireOperator(principal, MIGRATION_DENIED_MESSAGE)
        require(request.tenantId > 0) { "tenantId 必须是正数租户编号" }
        // 总控命令的租户以**请求体**为准。若调用方同时带了 X-Tenant-Id，两处必须一致：
        // 不一致意味着"以为在迁 A、实际会迁 B"——一次静默的迁错租户。
        // （另外提醒：平台管理员账号通常在该租户**没有员工关系**，带 X-Tenant-Id 会先被租户准入拦成
        //   10005/400 而根本到不了这里；本端点应当**不带**租户头调用。）
        val headerTenant = TenantContext.current()
        require(headerTenant == null || headerTenant == request.tenantId) {
            "X-Tenant-Id($headerTenant) 与请求体 tenantId(${request.tenantId}) 不一致：" +
                "总控命令的租户以请求体为准，两者必须相同"
        }

        val report = migrate.handle(
            MigrateTenantRolesToTemplatesCmd(tenantId = request.tenantId, dryRun = request.dryRun),
        )
        return ApiResponse.ok(TenantRoleMigrationResponse.of(report))
    }

    /** 平台身份判定口径与 PC1~PC4 的模板端点共用（见 [PlatformOperatorGuard]），本条只给它自己的 403 文案。 */
    private val operatorGuard = PlatformOperatorGuard(operators)

    private companion object {

        /**
         * 本端点的 403 文案（fail-closed）：说清"不是平台管理员"，并给出**正确的日常路径**。
         *
         * 模板 CRUD 那组端点用的是另一段文案（"总控后台的日常操作"），两边刻意不共用：
         * 迁存量角色是一条"不该天天走 HTTP"的运维动作，把 runner 指引塞进模板端点的 403
         * 只会误导调用方。
         */
        const val MIGRATION_DENIED_MESSAGE =
            "总控侧端点：当前账号不是平台管理员（platform:role-template:manage）。" +
                "本端点只对登记在 p_platform_operator 上的平台管理员开放（见 docs/RUNBOOK.md" +
                " 的'登记平台管理员'）；其他账号一律 403（fail-closed）；" +
                "日常执行存量角色迁移请用配置驱动的一次性 runner：" +
                "kmpc.identity.role-template-migration.tenants=<租户 id 或 all>（默认 dry-run），见 docs/RUNBOOK.md。"
    }
}

/**
 * 迁移请求。
 *
 * `dryRun` 默认 **`true`**（与命令的默认值相反，与 runner 一致）：HTTP 上的"手滑"
 * 只该产生一份报告。真迁必须显式传 `"dryRun": false`。
 */
data class MigrateTenantRolesRequest(
    val tenantId: Long,
    val dryRun: Boolean = true,
)

/** 迁移响应（逐角色报告；字段与 runner 打印的内容同源）。 */
data class TenantRoleMigrationResponse(
    val tenantId: Long,
    val dryRun: Boolean,
    val referencedCount: Int,
    val customizedCount: Int,
    val changedCount: Int,
    val unchangedCount: Int,
    val skippedCount: Int,
    val migrated: List<MigratedRoleResponse>,
    val skipped: List<SkippedRoleResponse>,
) {

    companion object {

        fun of(report: TenantRoleMigrationReport): TenantRoleMigrationResponse = TenantRoleMigrationResponse(
            tenantId = report.tenantId,
            dryRun = report.dryRun,
            referencedCount = report.referencedCount,
            customizedCount = report.customizedCount,
            changedCount = report.changedCount,
            unchangedCount = report.unchanged.size,
            skippedCount = report.skipped.size,
            migrated = report.migrated.map {
                MigratedRoleResponse(
                    roleId = it.roleId,
                    code = it.code,
                    name = it.name,
                    templateCode = it.templateCode,
                    resultingOrigin = it.resultingOrigin,
                    keptLocalCodeCount = it.keptLocalCodes.size,
                )
            },
            skipped = report.skipped.map {
                SkippedRoleResponse(
                    roleId = it.roleId,
                    code = it.code,
                    reason = it.reason,
                    detail = it.detail,
                )
            },
        )
    }
}

/** 一条已迁移（`dryRun` 时＝将迁移）的角色。 */
data class MigratedRoleResponse(
    val roleId: Long,
    val code: String,
    val name: String,
    val templateCode: String,
    /** `TEMPLATE_REF`（引用态，此后跟随模板）或 `TEMPLATE_CUSTOMIZED`（定制态，权限不变）。 */
    val resultingOrigin: RoleResourceOrigin,
    /**
     * 保留在行里的本地码**条数**（回滚依据）。
     *
     * 只给条数不给清单：这一份清单在引用态下**不参与解析**（它不是"当前权限"），
     * 全量回传会诱导调用方把它当成权限展示。要核对请用 RM4（角色详情）或直接查库。
     */
    val keptLocalCodeCount: Int,
)

/** 一条未迁移的角色。 */
data class SkippedRoleResponse(
    val roleId: Long,
    val code: String,
    val reason: RoleMigrationSkipReason,
    val detail: String,
)
