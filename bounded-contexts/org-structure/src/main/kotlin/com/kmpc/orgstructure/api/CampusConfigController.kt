package com.kmpc.orgstructure.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.orgstructure.application.command.OrgNodeCommandHandler
import com.kmpc.orgstructure.application.command.ReviseCampusConfigCmd
import com.kmpc.orgstructure.application.query.CampusConfigQueryService
import com.kmpc.orgstructure.domain.orgnode.CampusConfigRegistry
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * 校区扩展配置入站适配器：T14 描述符 / T15 回读 / T16 偏量修改。
 *
 * 权限码分别是 `org:node:config-read`（T14/T15）与 `org:node:config-update`（T16），
 * 2026-10-04（Phase 4.1-A / S4）已接线。
 */
@RestController
@RequestMapping("/api/org")
open class CampusConfigController(
    private val commands: OrgNodeCommandHandler,
    private val queries: CampusConfigQueryService,
) {

    /** T14：返回有序注册表，不读库；保留键 `stage` 也作为描述符下发。权限码 `org:node:config-read`。 */
    @GetMapping("/campus-config/keys")
    @PreAuthorize("hasAuthority('org:node:config-read')")
    open fun keys(): ApiResponse<List<CampusConfigKeyResponse>> =
        ApiResponse.ok(queries.keys().map(CampusConfigKeyResponse::of))

    /** T15：回读完整扁平配置；存量校区缺少 `stage` 键时原样保持稀疏形状。权限码 `org:node:config-read`。 */
    @GetMapping("/campuses/{campusId}/config")
    @PreAuthorize("hasAuthority('org:node:config-read')")
    open fun get(@PathVariable campusId: Long): ApiResponse<CampusConfigResponse> {
        val view = queries.get(campusId)
        return ApiResponse.ok(CampusConfigResponse(view.campusId, view.values))
    }

    /**
     * T16：偏量修改配置。
     *
     * 每个提交值都先经注册表解析；`stage` 作为保留键会在 [CampusConfigRegistry.parseRaw] 被拒绝，
     * 因此无法绕过 T13 的“有班级即冻结”守卫。`null` 会保留到命令里，表示清空该可选键。
     *
     * 权限码 `org:node:config-update`（**与 config-read 分开**：能看配置 ≠ 能改配置）。
     */
    @PostMapping("/campuses/{campusId}/config/revise")
    @PreAuthorize("hasAuthority('org:node:config-update')")
    open fun revise(
        @PathVariable campusId: Long,
        @RequestBody request: ReviseCampusConfigRequest,
    ): ApiResponse<CommandAcceptedResponse> {
        val values = request.values.mapValues { (key, raw) -> CampusConfigRegistry.parseRaw(key, raw) }
        return ApiResponse.ok(
            CommandAcceptedResponse.of(
                commands.handle(ReviseCampusConfigCmd(campusId, values, request.reason)),
            ),
        )
    }
}
