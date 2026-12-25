package com.kmpc.orgstructure.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.orgstructure.application.command.OrgNodeCommandHandler
import com.kmpc.orgstructure.application.command.ReviseCampusStageCmd
import com.kmpc.orgstructure.application.query.CampusQueryService
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * 校区入站适配器（`/api/org/campuses/`）：T5 校区列表 / T13 修改校区学段（建校区 T12 留在 `/api/org/nodes/campuses`）。
 * 权限码：T5 = `org:node:read`，T13 = `org:node:update`（复用）；统一返回 [ApiResponse]。
 * 详见 `docs/backend/design-notes/org-structure.md#campuscontrollerkt` 及 `docs/backend/api/org.md`。
 */
@RestController
@RequestMapping("/api/org/campuses")
open class CampusController(
    private val commands: OrgNodeCommandHandler,
    private val queries: CampusQueryService,
) {

    /**
     * T5：校区列表（含 `stage`）——前端**校区下拉与年级域的唯一数据源**。
     *
     * `data` 是**数组、不分页**（单租户校区数很小；`docs/API.md` §3.3）。
     * 无校区时返回 `[]`（不是 null、也不是错误）。
     *
     * 只返回 `type = CAMPUS` 的行：总部（HQ）与部门不出现。
     * `config_json` 里没有 `stage` 键的**存量校区也返回**（`stage: null`），不用哨兵值填充。
     *
     * 权限码 `org:node:read`（与 T12 建校区分开：看得到校区列表 ≠ 能开新校区）。
     */
    @GetMapping
    @PreAuthorize("hasAuthority('org:node:read')")
    open fun list(
        @RequestParam(required = false) keyword: String?,
        @RequestParam(required = false) stage: String?,
    ): ApiResponse<List<CampusBriefResponse>> =
        ApiResponse.ok(queries.list(keyword, stage).map(CampusBriefResponse::of))

    /**
     * T13：修改校区学段（`ReviseCampusStageCmd` / `CampusStageRevisedEvt`）。
     *
     * `POST .../stage/revise` 而不是 `PUT`：AGENTS.md 的全局规范是**只用 GET / POST**，
     * 动作语义由路径表达（同 `/{nodeId}/update`、`/clazzes/{clazzId}/close`）。
     *
     * 仅在该校区**尚无任何班级**（含已结班的历史班级）时允许：学段决定历史班级派生年级的取数域。
     * 违规 → `90001` 且 `msg` 点明"学段已冻结"；目标不是校区 → `90001`；`stage` 缺失/非法 → `20010`。
     *
     * 响应用 org 既有写回执形状（`aggregateId` + `recordedEvents`）：`api.md` §3.6.1 明确
     * "`docs/API.md` 未固定该形状，不把它当作契约硬点"。学段与原来相同时 `recordedEvents = 0`
     * （空变更不记事件）。
     *
     * 权限码 `org:node:update`（**刻意复用**"改校区属性"这一个码，见类注释）。
     */
    @PostMapping("/{campusId}/stage/revise")
    @PreAuthorize("hasAuthority('org:node:update')")
    open fun reviseStage(
        @PathVariable campusId: Long,
        @RequestBody request: ReviseCampusStageRequest,
    ): ApiResponse<CommandAcceptedResponse> =
        ApiResponse.ok(
            CommandAcceptedResponse.of(
                commands.handle(ReviseCampusStageCmd(campusId, request.stage, request.reason)),
            ),
        )
}
