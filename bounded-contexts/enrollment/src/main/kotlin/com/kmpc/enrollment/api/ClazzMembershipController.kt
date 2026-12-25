package com.kmpc.enrollment.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.enrollment.application.command.AssignStudentCmd
import com.kmpc.enrollment.application.command.AssignStudentResult
import com.kmpc.enrollment.application.command.ClazzMembershipCommandHandler
import com.kmpc.enrollment.application.command.DEFAULT_EXPIRE_LIMIT
import com.kmpc.enrollment.application.command.EnrollmentCommandMeta
import com.kmpc.enrollment.application.command.ExpireMembershipsCmd
import com.kmpc.enrollment.application.command.ExpireMembershipsResult
import com.kmpc.enrollment.application.command.RemoveStudentCmd
import com.kmpc.enrollment.application.command.RemoveStudentResult
import com.kmpc.enrollment.application.command.TransferStudentCmd
import com.kmpc.enrollment.application.command.TransferStudentResult
import com.kmpc.enrollment.domain.port.TenantIdProvider
import java.time.Clock
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * 班级归属入站适配器（`docs/backend/API.md` §3.10 端点 49/50/51/55）。
 * 写归属用 `enroll:membership:manage`，收口用 `enroll:expire:run`；业务判断在命令处理器。
 * 详述见 `docs/backend/design-notes/enrollment.md` §1.3。
 */
@RestController
@RequestMapping("/api/enrollment/clazz-memberships")
open class ClazzMembershipController(
    private val commands: ClazzMembershipCommandHandler,
    private val tenantIds: TenantIdProvider,
    private val clock: Clock,
) {

    /**
     * 学生入班（端点 49，`POST /api/enrollment/clazz-memberships`）。
     *
     * 幂等语义：同一 `commandId` 重放返回**首次结果**（`membershipId`/`version`/
     * `eventTypes` 由 `t_enrollment_command` 重建，回执里的 `clazzName`/`campusId`
     * 由应用层重新查一次班级快照填入——那是只读信息，重放时必须与首次一致）。
     *
     * 失败一律 400，`code` 区分原因：`50001` 学生不存在或已离校、`20002` 班级不存在、
     * `50003` 主班时段冲突；其余组合非法（班级已结班、`validFrom` 落在在读期外、
     * 同班重复入班、超容量）都是 `90001`（Q4 裁决：`50xxx` 只有四个码，不为此扩容）。
     */
    @PostMapping
    @PreAuthorize("hasAuthority('enroll:membership:manage')")
    open fun assign(@RequestBody request: AssignStudentRequest): ApiResponse<AssignStudentResult> {
        val result = commands.handle(
            AssignStudentCmd(
                meta = meta(commandId = request.commandId, traceId = request.traceId),
                studentId = request.studentId,
                clazzId = request.clazzId,
                membershipType = request.membershipType,
                validFrom = request.validFrom,
                gradeOverride = request.gradeOverride,
            ),
        )
        return ApiResponse.ok(result)
    }

    /**
     * 学生调班（端点 50，`POST /api/enrollment/clazz-memberships/{membershipId}/transfer`）。
     *
     * 路径上的 `membershipId` 与请求体里的 `(studentId, fromClazzId)` 是**两个锚点**，
     * 应用层校验它们指向同一条归属（不一致 ⇒ `50002`）。请求体刻意不接受
     * `membershipType`：类型继承源关系（见 [TransferStudentRequest] 的 KDoc）。
     *
     * 幂等语义：同一 `commandId` 重放返回**首次结果**（`sourceMembershipId` /
     * `sourceValidTo` / `targetMembershipId` / `targetValidFrom` 都由首次执行的回执重建）。
     *
     * 失败一律 400，`code` 区分原因：`50002` 归属不存在或两个锚点不一致、
     * `50004` 源归属已闭合、`50003` 主班时段冲突、`20002` 目标班不存在；
     * 其余组合非法（源班=目标班、目标班已结班、`effectiveFrom` 落在目标班在读期外、
     * 源关系已倒签、目标班重复归属、超容量）都是 `90001`。
     */
    @PostMapping("/{membershipId}/transfer")
    @PreAuthorize("hasAuthority('enroll:membership:manage')")
    open fun transfer(
        @PathVariable membershipId: Long,
        @RequestBody request: TransferStudentRequest,
    ): ApiResponse<TransferStudentResult> {
        val result = commands.handle(
            TransferStudentCmd(
                meta = meta(commandId = request.commandId, traceId = request.traceId),
                membershipId = membershipId,
                studentId = request.studentId,
                fromClazzId = request.fromClazzId,
                toClazzId = request.toClazzId,
                effectiveFrom = request.effectiveFrom,
                reason = request.reason,
            ),
        )
        return ApiResponse.ok(result)
    }

    /**
     * 学生移出（端点 51，`POST /api/enrollment/clazz-memberships/{membershipId}/remove`）。
     *
     * `validTo` 是业务结束日（允许补录历史），回执里的 `closeDate` 是操作日，
     * 两者可以不同（见 [RemoveStudentRequest] 的 KDoc）。
     *
     * ⚠️ **对已闭合关系重复提交 ⇒ 400 + `50004`**，不返回首次结果：终态检查刻意放在
     * 幂等块之外，是 `PLAN.md` §5 S3 验收 ⑦ 的明确要求（「幂等」＝不重复生效，
     * 不是"重复请求返回成功"）。这条与端点 50 的幂等语义**不同**，前端不要假设一致。
     *
     * 失败一律 400，`code` 区分原因：`50002` 归属不存在、`50004` 归属已闭合、
     * `20002` 班级不存在；其余组合非法（`validTo` 早于 `validFrom`、晚于班级在读期末）
     * 都是 `90001`。
     */
    @PostMapping("/{membershipId}/remove")
    @PreAuthorize("hasAuthority('enroll:membership:manage')")
    open fun remove(
        @PathVariable membershipId: Long,
        @RequestBody request: RemoveStudentRequest,
    ): ApiResponse<RemoveStudentResult> {
        val result = commands.handle(
            RemoveStudentCmd(
                meta = meta(commandId = request.commandId, traceId = request.traceId),
                membershipId = membershipId,
                validTo = request.validTo,
                reason = request.reason,
            ),
        )
        return ApiResponse.ok(result)
    }

    /**
     * 到期收口（端点 55，`POST /api/enrollment/clazz-memberships/expire-due`）。
     *
     * ## 这是唯一一个**不需要** `enroll:membership:manage` 的写端点
     *
     * 它的权限码是 `enroll:expire:run`（Q5 裁决 5 个码里的第 5 个）：收口不改"谁在哪个班"，
     * 只把"班级结束学期已过去、关系却仍写着开放"这个事实写下来。允许定时任务/运维持有它
     * 而**不**持有归属管理权，正是这个码存在的原因。
     *
     * ## 幂等语义：三种里最彻底的一种
     *
     * 同一 `commandId` 重放、换一个 `commandId` 重跑、甚至并发重跑，结果都等价——
     * 已经结束的归属不会再被写、也不会再发事件（`expire` 的 `requireOpen()` 是那道闸，
     * 写入前还有一次加锁重读）。因此本端点**不返回** `90011`（并发重入），
     * 也不需要客户端用 `commandId` 去重；`commandId` 只作审计。
     * 这与端点 48/49/50（重放返回首次回执）、51/52（终态一律 `50004`）都不同。
     *
     * ## `dryRun` 也受 `limit` 约束
     *
     * 预演（`dryRun = true`）返回本次**将会**收口的候选，最多 `limit` 条，不写库不发事件。
     */
    @PostMapping("/expire-due")
    @PreAuthorize("hasAuthority('enroll:expire:run')")
    open fun expireDue(@RequestBody request: ExpireMembershipsRequest): ApiResponse<ExpireMembershipsResult> {
        val result = commands.handle(
            ExpireMembershipsCmd(
                meta = meta(commandId = request.commandId, traceId = request.traceId),
                asOfDate = request.asOfDate,
                limit = request.limit ?: DEFAULT_EXPIRE_LIMIT,
                dryRun = request.dryRun ?: false,
            ),
        )
        return ApiResponse.ok(result)
    }

    /**
     * 组装命令元数据（与 `StudentController.meta` 同形：租户取自租户上下文，
     * `requestedAt` 取 UTC 时钟，`traceId` 由调用方透传，`actorId` 占位 `0L`）。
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

        /**
         * 操作者 id 的占位值。
         *
         * Phase 3.1 还没有"当前登录用户"（身份域 4.2/4.3 才交付会话），
         * `org-structure` 的命令同样写 `0L`；它落进 `t_enrollment_command` 只用于排查，
         * **不得**被任何守卫读成"操作人是谁"。
         */
        const val NO_ACTOR = 0L
    }
}
