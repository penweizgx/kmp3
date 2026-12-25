package com.kmpc.enrollment.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.enrollment.application.command.AddGuardianContactCmd
import com.kmpc.enrollment.application.command.AddGuardianContactResult
import com.kmpc.enrollment.application.command.EnrollmentCommandMeta
import com.kmpc.enrollment.application.command.GuardianCommandHandler
import com.kmpc.enrollment.application.command.RemoveGuardianContactCmd
import com.kmpc.enrollment.application.command.RemoveGuardianContactResult
import com.kmpc.enrollment.application.command.ReviseGuardianContactCmd
import com.kmpc.enrollment.application.command.ReviseGuardianContactResult
import com.kmpc.enrollment.application.query.GuardianContactListView
import com.kmpc.enrollment.application.query.GuardianQueryService
import com.kmpc.enrollment.application.query.GuardianSearchItem
import com.kmpc.enrollment.application.query.GuardianSearchRequest
import com.kmpc.enrollment.application.query.StudentPage
import com.kmpc.enrollment.application.query.StudentPageRequest
import com.kmpc.enrollment.domain.guardian.rejectUnsupportedGuardianField
import com.kmpc.enrollment.domain.port.TenantIdProvider
import java.time.Clock
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * 家长联系人入站适配器（`docs/backend/API.md` §3.10 端点 57~61）。
 * 权限码按暴露面分离：57 用 `enroll:student:read`，58~60 用 `enroll:guardian:manage`，61 用 `enroll:guardian:read`。
 * 详述见 `docs/backend/design-notes/enrollment.md` §1.4。
 */
@RestController
@RequestMapping("/api/enrollment")
open class GuardianController(
    private val commands: GuardianCommandHandler,
    private val queries: GuardianQueryService,
    private val tenantIds: TenantIdProvider,
    private val clock: Clock,
) {

    /**
     * 学生联系人清单（端点 57，**不分页**）。
     *
     * 学生不存在 ⇒ `400 + 50001`（`GuardianQueryService.listByStudent` 的 KDoc：
     * 拼错 id 与"这个学生确实没登记家长"必须能区分）。
     *
     * `studentId` 走路径：它是这个读的主语，也让 REST 形态与 58 完全对称
     * （同一路径的 GET 读、POST 写）。
     */
    @GetMapping("/students/{studentId}/guardians")
    @PreAuthorize("hasAuthority('enroll:student:read')")
    open fun listByStudent(@PathVariable studentId: Long): ApiResponse<GuardianContactListView> =
        ApiResponse.ok(queries.listByStudent(studentId))

    /**
     * 新增家长联系人（端点 58）。
     *
     * `commandId` 是幂等键：同一 `commandId` 重放返回首次结果
     * （`contactId`/`version`/`eventTypes` 由 `t_enrollment_command` 重建）。
     * **同学生同电话**不是幂等键而是业务冲突（`400 + 90001`）——两者刻意不同：
     * 重放同一个 `commandId` 是"重试"，再录一个同号码是"想加第二位家长用同一个号"
     * （例如父母共用一部手机），后者由用户决定要不要改（D7）。
     */
    @PostMapping("/students/{studentId}/guardians")
    @PreAuthorize("hasAuthority('enroll:guardian:manage')")
    open fun add(
        @PathVariable studentId: Long,
        @RequestBody request: AddGuardianContactRequest,
    ): ApiResponse<AddGuardianContactResult> {
        val result = commands.handle(
            AddGuardianContactCmd(
                meta = meta(commandId = request.commandId, traceId = request.traceId),
                studentId = studentId,
                name = request.name,
                phone = request.phone,
                relation = request.relation,
            ),
        )
        return ApiResponse.ok(result)
    }

    /**
     * 更正家长联系人（端点 59）。
     *
     * 联系人不存在或已删除 ⇒ `400 + 50005`（同一 `commandId` 重放若联系人仍在，
     * 返回首次结果；若之后被删则同样 `50005`，见 `GuardianCommandHandler` 的 KDoc）。
     *
     * 未声明字段在这里**显式拒绝**（白名单；见 [ReviseGuardianContactRequest] 的 KDoc）。
     */
    @PostMapping("/guardians/{contactId}/revise")
    @PreAuthorize("hasAuthority('enroll:guardian:manage')")
    open fun revise(
        @PathVariable contactId: Long,
        @RequestBody request: ReviseGuardianContactRequest,
    ): ApiResponse<ReviseGuardianContactResult> {
        if (request.unexpectedFields.isNotEmpty()) {
            rejectUnsupportedGuardianField(
                "更正家长联系人只接受 name / phone / relation / clearName / clearRelation / commandId；" +
                    "不接受：" + request.unexpectedFields.keys.sorted().joinToString("、") +
                    "（归属哪个学生由路径决定、不可改；联系电话不能清空，只能改成另一个合法手机号）",
            )
        }
        val result = commands.handle(
            ReviseGuardianContactCmd(
                meta = meta(commandId = request.commandId, traceId = request.traceId),
                contactId = contactId,
                name = request.name,
                phone = request.phone,
                relation = request.relation,
                clearName = request.clearName,
                clearRelation = request.clearRelation,
            ),
        )
        return ApiResponse.ok(result)
    }

    /**
     * 删除家长联系人（端点 60，**终态写**）。
     *
     * 重复提交（含同一 `commandId`）⇒ `400 + 50005`，不返回首次回执：
     * 终态写如果对同一份非法请求给出两种结果，客户端就无法据此判断该怎么办
     * （`GuardianDtos.RemoveGuardianContactRequest` 的 KDoc）。
     */
    @PostMapping("/guardians/{contactId}/remove")
    @PreAuthorize("hasAuthority('enroll:guardian:manage')")
    open fun remove(
        @PathVariable contactId: Long,
        @RequestBody request: RemoveGuardianContactRequest,
    ): ApiResponse<RemoveGuardianContactResult> {
        val result = commands.handle(
            RemoveGuardianContactCmd(
                meta = meta(commandId = request.commandId, traceId = request.traceId),
                contactId = contactId,
            ),
        )
        return ApiResponse.ok(result)
    }

    /**
     * 按联系电话反查家长与关联学生（端点 61，**分页**）。
     *
     * `phone` **必填**（契约 §3.10）：缺失 ⇒ `400 + 90001`，不是"返回空列表"。
     * 因此这里声明成 `required = false` 再交给 `GuardianSearchRequest` 判，
     * **不用** `@RequestParam(required = true)`：后者由 Spring 在进入方法前抛
     * `MissingServletRequestParameterException`，响应会落到平台统一的
     * `400 + 90002`（"请求体不可读"）而不是契约要求的 `90001`，
     * 前端据此分不出"参数忘了传"和"请求体坏了"。
     *
     * `page`/`size` 与端点 47 同一套（缺省 1/20、1..200），`total` 是该号码命中的**总行数**
     * （一个号码可能挂在几十个学生下：学校统一电话、校车司机、托管机构）。
     */
    @GetMapping("/guardians")
    @PreAuthorize("hasAuthority('enroll:guardian:read')")
    open fun searchByPhone(
        @RequestParam(required = false) phone: String?,
        @RequestParam(required = false) page: Int?,
        @RequestParam(required = false) size: Int?,
    ): ApiResponse<StudentPage<GuardianSearchItem>> =
        ApiResponse.ok(
            queries.searchByPhone(
                GuardianSearchRequest(
                    phone = phone.orEmpty(),
                    page = StudentPageRequest(
                        page = page ?: DEFAULT_PAGE,
                        size = size ?: DEFAULT_SIZE,
                    ),
                ),
            ),
        )

    /**
     * 组装命令元数据。
     *
     * `tenantId` 取自租户上下文（`X-Tenant-Id` 已由平台的租户过滤器逐请求校验员工关系），
     * `requestedAt` 取 UTC 时钟，`traceId` 由调用方透传。
     * 与 `StudentController.meta` 逐字一致（同一个 `EnrollmentCommandMeta`，
     * 元数据的构造口径只应有一处形状）。
     */
    private fun meta(commandId: java.util.UUID, traceId: String?): EnrollmentCommandMeta =
        EnrollmentCommandMeta(
            commandId = commandId,
            tenantId = tenantIds.currentTenantId(),
            actorId = NO_ACTOR,
            requestedAt = clock.instant(),
            traceId = traceId,
        )

    private companion object {

        /** 缺省页码，与契约里的 `page` 缺省一致。 */
        const val DEFAULT_PAGE = 1

        /** 缺省页长，与班级/员工/学生列表的缺省一致（契约：`size` 缺省 20）。 */
        const val DEFAULT_SIZE = 20

        /**
         * 操作者 id 的占位值。
         *
         * Phase 3.1 还没有"当前登录用户"（身份域 4.2/4.3 才交付会话），
         * `org-structure` 的命令同样写 `0L`。它落进 `t_enrollment_command` 只用于排查，
         * **不得**被任何守卫读成"操作人是谁"——等身份域接通后再统一回填。
         */
        const val NO_ACTOR = 0L
    }
}
