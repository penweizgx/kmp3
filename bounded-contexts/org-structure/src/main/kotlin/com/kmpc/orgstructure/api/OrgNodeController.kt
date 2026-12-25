package com.kmpc.orgstructure.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.orgstructure.application.command.CreateDepartmentCmd
import com.kmpc.orgstructure.application.command.ModifyOrgNodeCmd
import com.kmpc.orgstructure.application.command.OpenCampusCmd
import com.kmpc.orgstructure.application.command.OrgNodeCommandHandler
import com.kmpc.orgstructure.application.query.OrgNodeQueryService
import com.kmpc.orgstructure.application.query.StructureQueryService
import com.kmpc.orgstructure.domain.orgnode.NodeNotFoundException
import com.kmpc.orgstructure.domain.port.OrgNodeReader
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * 组织结构入站适配器（薄 Controller）：UC-01 新建校区 / UC-02 新建部门 / UC-03 修改节点信息。
 *
 * 薄到什么程度：**只做协议 ↔ 命令的转换**，不放任何业务判定（那是 application/domain 的职责）。
 * 这个边界在 V1 被反复越过（Controller 里直接写 SQL/规则），后果是同一口径在两端各写一份。
 *
 * 权限码（一个行为一个码，见 `OrgResourceCatalog`）：建校区 `org:node:create-campus`、
 * 建部门 `org:node:create-department`、改节点 `org:node:update`、读节点与全路径 `org:node:read`
 * ——2026-10-04（Phase 4.1-A / S4）已全部接线，`PENDING_WIRING` 随之清空。
 * **T17 组织节点枚举（UC-Q2）复用 `org:node:read`**（不新增码：它答的仍是"看得到组织节点"）。
 * 注解的放行由组合根的 `@EnableMethodSecurity` 生效（本模块刻意不引 security starter，
 * 因此本模块自己的集成测试不会被过滤器链挡住，与 staffing 的先例一致）。
 *
 * 每个方法都返回 [ApiResponse] 外壳（`{code,data,msg}`）：**为什么成功也要包一层**、
 * 以及 `code` 与 HTTP 状态码各自回答什么问题，见 [ApiResponse] 的 KDoc。
 * 失败路径不在这里处理——业务异常自带错误码，由 `platform-web` 的全局 advice（`ApiExceptionAdvice`）
 * 统一翻译。
 */
@RestController
@RequestMapping("/api/org/nodes")
open class OrgNodeController(
    private val commands: OrgNodeCommandHandler,
    private val queries: StructureQueryService,
    private val orgNodes: OrgNodeReader,
    private val nodeList: OrgNodeQueryService,
) {

    /**
     * UC-01 / T12：新建校区（顶层单位，与总部同级，**`stage` 必填**）。
     *
     * 请求体**不需要 parentId**：校区不属于任何父节点，它的 id 由服务端按
     * `租户 id + 单位序号(≥2)` 生成。
     *
     * ⚠️ **路径留在 `/api/org/nodes/campuses`**（C19）：建校区是"造节点"（要发号、有 `parentId` 语义），
     * 读校区列表（T5）与改学段（T13）才是"校区属性"操作、落在 `/api/org/campuses/`。
     * 这处不对称是有意的，不要为了"整齐"搬过来。
     *
     * `stage` 缺失或非法 → **`400 + 20010`**（`CAMPUS_STAGE_REQUIRED`），由领域守卫抛出、全局 advice 翻译。
     *
     * 权限码 `org:node:create-campus`（**与建部门刻意分开**：建校区是顶层单位，会消耗单位序号）。
     */
    @PostMapping("/campuses")
    @PreAuthorize("hasAuthority('org:node:create-campus')")
    open fun openCampus(@RequestBody request: OpenCampusRequest): ApiResponse<CommandAcceptedResponse> =
        ApiResponse.ok(
            CommandAcceptedResponse.of(
                commands.handle(OpenCampusCmd(request.name, request.address, request.stage)),
            ),
        )

    /** UC-02：新建部门（挂总部或校区，`parentId` 是 12 位单位 id）。权限码 `org:node:create-department`。 */
    @PostMapping("/departments")
    @PreAuthorize("hasAuthority('org:node:create-department')")
    open fun createDepartment(@RequestBody request: CreateDepartmentRequest): ApiResponse<CommandAcceptedResponse> =
        ApiResponse.ok(
            CommandAcceptedResponse.of(
                commands.handle(CreateDepartmentCmd(request.name, request.parentId, request.address)),
            ),
        )

    /**
     * UC-03：修改节点信息（名称/地址）。
     *
     * `POST .../update` 而不是 `PUT /{nodeId}`：AGENTS.md 的全局规范是**只用 GET / POST**，
     * 动作语义由路径表达（理由见该规范：前端只有"读"与"写"两条路径，多一种方法就多一条
     * 要测、要在网关放行的分支）。
     *
     * 权限码 `org:node:update`（目录里这个按钮叫"修改名称与地址"；T13 改校区学段**刻意复用**它）。
     */
    @PostMapping("/{nodeId}/update")
    @PreAuthorize("hasAuthority('org:node:update')")
    open fun modify(
        @PathVariable nodeId: Long,
        @RequestBody request: OrgNodeModifyRequest,
    ): ApiResponse<CommandAcceptedResponse> =
        ApiResponse.ok(
            CommandAcceptedResponse.of(commands.handle(ModifyOrgNodeCmd(nodeId, request.name, request.address))),
        )

    /** UC-Q1：节点详情（含全路径）。权限码 `org:node:read`。 */
    @GetMapping("/{nodeId}")
    @PreAuthorize("hasAuthority('org:node:read')")
    open fun node(@PathVariable nodeId: Long): ApiResponse<OrgNodeResponse> {
        val snapshot = orgNodes.find(nodeId) ?: throw NodeNotFoundException(nodeId)
        return ApiResponse.ok(
            OrgNodeResponse(
                nodeId = snapshot.nodeId,
                type = snapshot.type,
                parentId = snapshot.parentId,
                name = snapshot.name,
                fullPath = queries.fullPath(nodeId),
                stage = snapshot.stage,
            ),
        )
    }

    /** UC-Q1：全路径（供展示装配用的轻量端点）。权限码 `org:node:read`（同"看得到这个节点"）。 */
    @GetMapping("/{nodeId}/path")
    @PreAuthorize("hasAuthority('org:node:read')")
    open fun fullPath(@PathVariable nodeId: Long): ApiResponse<Map<String, Any?>> =
        ApiResponse.ok(mapOf("nodeId" to nodeId, "fullPath" to queries.fullPath(nodeId)))

    /**
     * UC-Q2 / T17：组织节点枚举（按 `nodeId` 升序，不分页，单次查询无 N+1）。
     * `parentId` 与 `type` 独立过滤：都不传返回顶层单位，仅传 `type` 在整租户范围内过滤；权限码 `org:node:read`。
     * 详见 `docs/backend/design-notes/org-structure.md#orgnodecontrollerktuc-q2--t17`。
     */
    @GetMapping
    @PreAuthorize("hasAuthority('org:node:read')")
    open fun list(
        @RequestParam(required = false) parentId: Long?,
        @RequestParam(required = false) type: String?,
    ): ApiResponse<List<OrgNodeBriefResponse>> =
        ApiResponse.ok(nodeList.list(parentId, type).map(OrgNodeBriefResponse::of))
}
