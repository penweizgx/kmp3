package com.kmpc.staffing.api

import com.kmpc.contracts.security.CampusContext
import com.kmpc.contracts.response.ApiResponse
import com.kmpc.staffing.application.command.AssignEmployeeOrgCmd
import com.kmpc.staffing.application.command.AssignTeachingCmd
import com.kmpc.staffing.application.command.DeleteEmployeeCmd
import com.kmpc.staffing.application.command.EmployeeAccountLinkHandler
import com.kmpc.staffing.application.command.EmployeeCommandHandler
import com.kmpc.staffing.application.command.GrantEmployeeRolesCmd
import com.kmpc.staffing.application.command.LinkEmployeeAccountCmd
import com.kmpc.staffing.application.command.ModifyEmployeeProfileCmd
import com.kmpc.staffing.application.command.OnboardEmployeeCmd
import com.kmpc.staffing.application.command.ReleaseTeachingCmd
import com.kmpc.staffing.application.command.ResignEmployeeCmd
import com.kmpc.staffing.application.command.RevokeEmployeeAccountLinkCmd
import com.kmpc.staffing.application.command.RevokeEmployeeRolesCmd
import com.kmpc.staffing.application.command.TransferEmployeeCmd
import com.kmpc.staffing.application.query.EmployeePage
import com.kmpc.staffing.application.query.EmployeePageRequest
import com.kmpc.staffing.application.query.EmployeeQueryService
import com.kmpc.staffing.domain.employee.EmployeeListFilter
import com.kmpc.staffing.domain.employee.EmployeeListKeyword
import com.kmpc.staffing.domain.employee.EmployeeProfile
import com.kmpc.staffing.domain.employee.EmployeeStatus
import com.kmpc.staffing.domain.employee.Gender
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Clock

/**
 * 员工管理 REST 入站适配器（`/api/staffing/employees`）。
 * 每个端点独立权限码（见 `StaffingResourceCatalog`），只用 `GET`/`POST`，统一返回 [ApiResponse]。
 * 详细设计约定见 `docs/backend/design-notes/staffing.md`。
 */
@RestController
@RequestMapping("/api/staffing/employees")
open class EmployeeController(
    private val commands: EmployeeCommandHandler,
    private val links: EmployeeAccountLinkHandler,
    private val queries: EmployeeQueryService,
    private val clock: Clock,
) {

    /** 员工建档（入职）。 */
    @PostMapping
    @PreAuthorize("hasAuthority('staff:employee:create')")
    open fun onboard(@RequestBody request: OnboardEmployeeRequest): ApiResponse<CommandReceipt> {
        val result = commands.handle(
            OnboardEmployeeCmd(
                profile = request.toProfile(),
                unitId = request.unitId,
                departmentIds = request.departmentIds,
                roleCodes = request.roleCodes,
            ),
        )
        return ApiResponse.ok(CommandReceipt(result.aggregateId, result.recordedEvents))
    }

    /**
     * 员工列表（筛选条件 `unitId`/`status`/`keyword`/`activeTeacherOnly` 均下推 SQL，服务端分页与白名单排序）。
     * 越界页返回 `200` 与空 `items` 及真实 `total`；关键字仅匹配姓名、完整手机号与工号。
     * 契约与 SQL 计数见 `docs/backend/design-notes/staffing.md` 及 `docs/backend/api/staffing.md`。
     */
    @GetMapping
    @PreAuthorize("hasAuthority('staff:employee:list')")
    open fun list(
        @RequestParam(required = false) unitId: Long?,
        @RequestParam(required = false) status: EmployeeStatus?,
        @RequestParam(required = false) keyword: String?,
        @RequestParam(required = false) activeTeacherOnly: Boolean?,
        @RequestParam(required = false) page: Int?,
        @RequestParam(required = false) size: Int?,
        @RequestParam(required = false) sort: List<String> = emptyList(),
    ): ApiResponse<EmployeePage<EmployeeResponse>> {
        val found = queries.page(
            filter = EmployeeListFilter(
                unitId = CampusContext.filter(unitId),
                status = status,
                // 解析（trim / 空转不过滤 / 超长拒绝 / LIKE 转义）在**边界**完成一次：
                // 传下去的是"已经能直接拼进 where 的模式串"，count 与列表不可能各算一套。
                keyword = EmployeeListKeyword.parse(keyword),
                activeTeacherOnly = activeTeacherOnly ?: false,
            ),
            request = EmployeePageRequest(page ?: 1, size ?: 20, sort),
        )
        return ApiResponse.ok(
            EmployeePage(
                items = found.items.map { EmployeeResponse.from(it) },
                page = found.page,
                size = found.size,
                total = found.total,
            ),
        )
    }

    /**
     * 员工详情（含任教段与派生角色；手机号/身份证号已脱敏）。
     *
     * 与列表**分开一个权限码**（`staff:employee:detail` / `staff:employee:list`，2026-09-23
     * 「一个行为一个码」）：两者返回的字段形状**相同**（都含脱敏手机号/身份证、任教段与角色），
     * 差别在**范围**——列表是"整个租户的名单"，详情是"指定的这一个人"。
     *
     * （原先这里写的是"列表只返回姓名与单位、信息量更小"，与实现不符：列表走的是同一份
     * `EmployeeQueryService` 装配，2026-10-04 按实现订正；两个端点共用同一个批量装配入口，
     * 因此"列表与详情字段一字不差"是结构上的保证，而不是两处各自维护的约定。）
     */
    @GetMapping("/{employeeId}")
    @PreAuthorize("hasAuthority('staff:employee:detail')")
    open fun get(@PathVariable employeeId: Long): ApiResponse<EmployeeResponse> =
        ApiResponse.ok(EmployeeResponse.from(queries.get(employeeId)))

    /** 员工改档（**整体替换**档案）。 */
    @PostMapping("/{employeeId}/profile")
    @PreAuthorize("hasAuthority('staff:employee:update')")
    open fun modifyProfile(
        @PathVariable employeeId: Long,
        @RequestBody request: ModifyEmployeeProfileRequest,
    ): ApiResponse<CommandReceipt> {
        val result = commands.handle(
            ModifyEmployeeProfileCmd(employeeId, request.toProfile()),
        )
        return ApiResponse.ok(CommandReceipt(result.aggregateId, result.recordedEvents))
    }

    /** 员工调岗（原单位下的部门挂载会被清空；**任教段不受影响**）。 */
    @PostMapping("/{employeeId}/transfer")
    @PreAuthorize("hasAuthority('staff:employee:transfer')")
    open fun transfer(
        @PathVariable employeeId: Long,
        @RequestBody request: TransferEmployeeRequest,
    ): ApiResponse<CommandReceipt> {
        val result = commands.handle(TransferEmployeeCmd(employeeId, request.unitId))
        return ApiResponse.ok(CommandReceipt(result.aggregateId, result.recordedEvents))
    }

    /** 设置下属部门挂载（整体替换）。 */
    @PostMapping("/{employeeId}/assign-org")
    @PreAuthorize("hasAuthority('staff:employee:assign-org')")
    open fun assignOrg(
        @PathVariable employeeId: Long,
        @RequestBody request: AssignEmployeeOrgRequest,
    ): ApiResponse<CommandReceipt> {
        val result = commands.handle(AssignEmployeeOrgCmd(employeeId, request.departmentIds))
        return ApiResponse.ok(CommandReceipt(result.aggregateId, result.recordedEvents))
    }

    /**
     * 授予角色（幂等）。
     *
     * 三类教师角色（班主任 / 普通老师 / 生活老师）会被拒（`30013`）：
     * 它们只能通过"加入班级"获得（需求 6）。
     */
    @PostMapping("/{employeeId}/roles/grant")
    @PreAuthorize("hasAuthority('staff:employee:grant-role')")
    open fun grantRoles(
        @PathVariable employeeId: Long,
        @RequestBody request: EmployeeRolesRequest,
    ): ApiResponse<CommandReceipt> {
        val result = commands.handle(GrantEmployeeRolesCmd(employeeId, request.roleCodes))
        return ApiResponse.ok(CommandReceipt(result.aggregateId, result.recordedEvents))
    }

    /** 撤销角色（幂等；只作用于**显式**角色——教师角色要解除任教才会消失）。 */
    @PostMapping("/{employeeId}/roles/revoke")
    @PreAuthorize("hasAuthority('staff:employee:revoke-role')")
    open fun revokeRoles(
        @PathVariable employeeId: Long,
        @RequestBody request: EmployeeRolesRequest,
    ): ApiResponse<CommandReceipt> {
        val result = commands.handle(RevokeEmployeeRolesCmd(employeeId, request.roleCodes))
        return ApiResponse.ok(CommandReceipt(result.aggregateId, result.recordedEvents))
    }

    /** 分配任教（把员工以某类型加入某班级；**可以跨校区**）。 */
    @PostMapping("/{employeeId}/teachings")
    @PreAuthorize("hasAuthority('staff:employee:assign-teaching')")
    open fun assignTeaching(
        @PathVariable employeeId: Long,
        @RequestBody request: AssignTeachingRequest,
    ): ApiResponse<CommandReceipt> {
        val result = commands.handle(
            AssignTeachingCmd(
                employeeId = employeeId,
                clazzId = request.clazzId,
                type = request.type,
                fromDate = request.fromDate,
            ),
        )
        return ApiResponse.ok(CommandReceipt(result.aggregateId, result.recordedEvents))
    }

    /**
     * 解除任教（截断开放段）。
     *
     * 用 `POST .../teachings/release` 而不是 `DELETE .../teachings`：
     * 请求体要带类型与截止日，而 DELETE 带体在部分网关/客户端上支持不好；
     * 更重要的是**它不是删除**——默认是"截断到昨天"，历史段仍然保留。
     */
    @PostMapping("/{employeeId}/teachings/release")
    @PreAuthorize("hasAuthority('staff:employee:release-teaching')")
    open fun releaseTeaching(
        @PathVariable employeeId: Long,
        @RequestBody request: ReleaseTeachingRequest,
    ): ApiResponse<CommandReceipt> {
        val result = commands.handle(
            ReleaseTeachingCmd(
                employeeId = employeeId,
                clazzId = request.clazzId,
                type = request.type,
                releasedEndDate = request.releasedEndDate,
            ),
        )
        return ApiResponse.ok(CommandReceipt(result.aggregateId, result.recordedEvents))
    }

    /** 员工注销（离职）：终止态；其有效账号关联同时作废、开放任教段一并截断。 */
    @PostMapping("/{employeeId}/resign")
    @PreAuthorize("hasAuthority('staff:employee:resign')")
    open fun resign(
        @PathVariable employeeId: Long,
        @RequestBody(required = false) request: ResignEmployeeRequest?,
    ): ApiResponse<CommandReceipt> {
        val result = commands.handle(ResignEmployeeCmd(employeeId, request?.reason))
        return ApiResponse.ok(CommandReceipt(result.aggregateId, result.recordedEvents))
    }

    /**
     * 彻底删除员工（软删 + 级联）。
     *
     * 规则（需求 2）：建档 1 小时内可直接删；超过 1 小时须**已注销**，
     * 否则 `400 + 30010`。删除后该员工不再出现在任何查询里（软删，历史行仍可审计）。
     */
    @PostMapping("/{employeeId}/delete")
    @PreAuthorize("hasAuthority('staff:employee:delete')")
    open fun delete(
        @PathVariable employeeId: Long,
        @RequestBody(required = false) request: DeleteEmployeeRequest?,
    ): ApiResponse<CommandReceipt> {
        val result = commands.handle(DeleteEmployeeCmd(employeeId, request?.reason))
        return ApiResponse.ok(CommandReceipt(result.aggregateId, result.recordedEvents))
    }

    /**
     * 建立员工-账号关联：按员工档案的**手机号**查/建账号，再绑定。
     *
     * 请求体可省略（手机号取自档案）；传 `accountId` 走运维路径（显式指定账号，
     * 不存在则 `400 + 30008`）。
     *
     * 响应**不含初始口令**（它只经通知通道下发给员工）：前端据 `accountCreated` /
     * `notified` 决定提示文案。
     */
    @PostMapping("/{employeeId}/account-link")
    @PreAuthorize("hasAuthority('staff:employee:link-account')")
    open fun linkAccount(
        @PathVariable employeeId: Long,
        @RequestBody(required = false) request: LinkEmployeeAccountRequest?,
    ): ApiResponse<AccountLinkReceipt> {
        val explicitAccountId = request?.accountId
        if (explicitAccountId == null) {
            return ApiResponse.ok(AccountLinkReceipt.from(links.handle(LinkEmployeeAccountCmd(employeeId))))
        }
        // 运维路径：显式指定账号。响应形状与主流程**保持一致**（而不是返回另一种回执）——
        // 前端只写一套解析。`accountCreated` 恒为 false（这条路径不建账号），
        // `notified` 恒为 false（没有初始口令可发）。
        val result = links.linkExplicitAccount(employeeId, explicitAccountId)
        return ApiResponse.ok(
            AccountLinkReceipt(
                linkId = result.aggregateId.toLong(),
                accountId = explicitAccountId,
                accountCreated = false,
                notified = false,
                recordedEvents = result.recordedEvents,
            ),
        )
    }

    /** 解除员工-账号关联（注销成历史行）。 */
    @PostMapping("/{employeeId}/account-link/remove")
    @PreAuthorize("hasAuthority('staff:employee:unlink-account')")
    open fun revokeAccountLink(
        @PathVariable employeeId: Long,
        @RequestBody(required = false) request: RevokeEmployeeAccountLinkRequest?,
    ): ApiResponse<CommandReceipt> {
        val result = links.handle(RevokeEmployeeAccountLinkCmd(employeeId, request?.reason))
        return ApiResponse.ok(CommandReceipt(result.aggregateId, result.recordedEvents))
    }

    /** 建档请求 → 档案值对象（性别字符串转枚举；`onboardedAt` 缺省取当前时刻）。 */
    private fun OnboardEmployeeRequest.toProfile(): EmployeeProfile = EmployeeProfile(
        name = name,
        phone = EmployeeProfile.normalizePhone(phone),
        gender = gender?.let { parseGender(it) },
        idCardNo = idCardNo,
        address = address,
        onboardedAt = onboardedAt ?: clock.instant(),
    )

    /** 改档请求 → 档案值对象。 */
    private fun ModifyEmployeeProfileRequest.toProfile(): EmployeeProfile = EmployeeProfile(
        name = name,
        phone = EmployeeProfile.normalizePhone(phone),
        gender = gender?.let { parseGender(it) },
        idCardNo = idCardNo,
        address = address,
        // `ModifyEmployeeProfileRequest.onboardedAt` 是**非空** `Instant`：改档的语义是
        // "提交一份完整档案"，因此入职时间必须显式给出（缺失/显式 null 在反序列化阶段就被
        // 拦成 400 + `90002`，见 `ApiExceptionAdvice`）。原先这里的 `?: Instant.EPOCH` 兜底
        // 因此**不可达**——它只会在有人真把它当默认值时把入职时间悄悄写成 1970-01-01，已删除。
        onboardedAt = onboardedAt,
    )

    /**
     * 性别字符串 → 枚举。
     *
     * 大小写不敏感（`male` / `MALE` 都接受）：这是**协议层的宽容**，不是领域口径的放宽——
     * 非法值在这里被拒（400 `90003`），而不是被悄悄当成 `UNKNOWN`。
     */
    private fun parseGender(raw: String): Gender =
        Gender.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
            ?: throw IllegalArgumentException("性别取值不合法：$raw（应为 MALE / FEMALE / UNKNOWN）")
}
