package com.kmpc.enrollment.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.enrollment.application.command.EnrollmentCommandMeta
import com.kmpc.enrollment.application.command.LeaveSchoolCmd
import com.kmpc.enrollment.application.command.LeaveSchoolResult
import com.kmpc.enrollment.application.command.NewGuardianContact
import com.kmpc.enrollment.application.command.RegisterStudentCmd
import com.kmpc.enrollment.application.command.RegisterStudentResult
import com.kmpc.enrollment.application.command.ReviseStudentCmd
import com.kmpc.enrollment.application.command.ReviseStudentResult
import com.kmpc.enrollment.application.command.StudentCommandHandler
import com.kmpc.enrollment.application.query.StudentClazzHistoryQueryService
import com.kmpc.enrollment.application.query.StudentClazzHistoryView
import com.kmpc.enrollment.application.query.StudentListItem
import com.kmpc.enrollment.application.query.StudentPage
import com.kmpc.enrollment.application.query.StudentPageRequest
import com.kmpc.enrollment.application.query.StudentQueryService
import com.kmpc.enrollment.application.query.StudentStudyTimelineQueryService
import com.kmpc.enrollment.application.query.StudentStudyTimelineView
import com.kmpc.enrollment.domain.membership.MembershipType
import com.kmpc.enrollment.domain.port.TenantIdProvider
import com.kmpc.enrollment.domain.student.StudentListFilter
import com.kmpc.enrollment.domain.student.rejectUnsupportedStudentField
import java.time.Clock
import java.time.LocalDate
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * 学生档案入站适配器（`docs/backend/API.md` §3.10 端点 47/48/52/56）。
 * `enroll:student:read` 与 `enroll:roster:read` 刻意分离（Q5 裁决）；控制器不做业务判断。
 * 详述见 `docs/backend/design-notes/enrollment.md` §1.2。
 */
@RestController
@RequestMapping("/api/enrollment/students")
open class StudentController(
    private val commands: StudentCommandHandler,
    private val queries: StudentQueryService,
    private val histories: StudentClazzHistoryQueryService,
    private val timelines: StudentStudyTimelineQueryService,
    private val tenantIds: TenantIdProvider,
    private val clock: Clock,
) {

    /**
     * 学生列表/检索（端点 47）。
     *
     * `status` 缺省 `ACTIVE`（默认视图是"在读"），要查已离校必须**显式**传 `LEFT`——
     * 这条口径在 [StudentListFilter.of] 里落地，控制器不做二次判断。
     *
     * `studentId` 是**精确取单个学生**的入口（端点 56 详情回显的来源）：传了它时，
     * `status` 未传即为"不限"（详情页/深链无从预知该学生是否已离校，缺省 `ACTIVE`
     * 会把 LEFT 学生说成"不存在"）；显式传 `status` 时两种情形都按显式值过滤。
     *
     * `sort` 的**白名单校验**在 [StudentQueryService.list] 的第一步（不是在这里）：
     * 它必须先于 count，否则非法排序会在空结果上被静默接受。
     */
    @GetMapping
    @PreAuthorize("hasAuthority('enroll:student:read')")
    open fun list(
        @RequestParam(required = false) keyword: String?,
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) studentId: Long?,
        @RequestParam(required = false) clazzId: Long? = null,
        @RequestParam(required = false) page: Int?,
        @RequestParam(required = false) size: Int?,
        @RequestParam(required = false) sort: List<String> = emptyList(),
    ): ApiResponse<StudentPage<StudentListItem>> {
        val view = queries.list(
            filter = StudentListFilter.of(
                keyword = keyword,
                status = status,
                studentId = studentId,
                clazzId = clazzId,
            ),
            request = StudentPageRequest(
                page = page ?: DEFAULT_PAGE,
                size = size ?: DEFAULT_SIZE,
                sort = sort,
            ),
        )
        // 出参直接用列表项类型，不再包一层 DTO：字段名与契约逐字一致，多包一层只会漂移。
        return ApiResponse.ok(view.toPage { it })
    }

    @GetMapping("/unassigned")
    @PreAuthorize("hasAuthority('enroll:student:read')")
    open fun unassigned(
        @RequestParam(required = false) keyword: String?,
        @RequestParam(required = false) page: Int?,
        @RequestParam(required = false) size: Int?,
    ): ApiResponse<StudentPage<StudentListItem>> = ApiResponse.ok(
        queries.unassigned(keyword, StudentPageRequest(page ?: DEFAULT_PAGE, size ?: DEFAULT_SIZE)).toPage { it },
    )

    /**
     * 学生建档（端点 48）。
     *
     * `commandId` 是**本上下文唯一的去重依据**（EC1 刻意不以姓名判重）：同一 `commandId`
     * 重放返回首次结果（`studentId`/`version`/`eventTypes`/`guardians` 由 `t_enrollment_command`
     * 重建）。因此本方法不接受"按姓名查重"的语义，`duplicateLeftHint` 也只是提示、不是拒绝。
     *
     * ## `guardians` 必填非空（2026-10-15 增量二，破坏性变更）
     *
     * 建档请求必须至少带一位家长联系人；**联系人与学籍在同一个命令、同一个事务里创建**
     * （`GUARDIAN-PLAN.md` §16.2 D16）——任一条联系人非法 ⇒ 整个命令回滚，不会留下
     * "建了学生没建家长"的半成品。
     *
     * 本方法**不做联系人校验**：`null`（没带字段）与空列表都原样交给命令处理器，
     * 由它统一给出 `400 + 90001`（校验规则与错误码的唯一真源在应用层与领域层）。
     */
    @PostMapping
    @PreAuthorize("hasAuthority('enroll:student:manage')")
    open fun register(@RequestBody request: RegisterStudentRequest): ApiResponse<RegisterStudentResult> {
        val result = commands.handle(
            RegisterStudentCmd(
                meta = meta(commandId = request.commandId, traceId = request.traceId),
                name = request.name,
                gender = request.gender,
                birthDate = request.birthDate,
                guardians = request.guardians.orEmpty().map {
                    NewGuardianContact(
                        name = it.name,
                        phone = it.phone,
                        relation = it.relation,
                    )
                },
            ),
        )
        return ApiResponse.ok(result)
    }

    /**
     * 学生离校（端点 52）。
     *
     * `studentId` 走路径（**不**放进请求体）：这个端点的主语就是那个学生，
     * 路径里出现它能让"删掉请求体一半字段"的误操作在路由层就暴露，而不是落成一个
     * 作用在别的学生身上的写入。请求体只带三个业务字段（见 [LeaveSchoolRequest]）。
     *
     * 权限码与建档同为 `enroll:student:manage`：离校改的是学籍状态，属于"管理学生档案"。
     * N 条归属的关闭是本次命令的**级联效果**，不再单独校验 `enroll:membership:manage`——
     * 设计把离校定义为学籍命令（`Student` 聚合的唯一迁移），级联关闭是命令编排的一部分。
     */
    @PostMapping("/{studentId}/leave")
    @PreAuthorize("hasAuthority('enroll:student:manage')")
    open fun leave(
        @PathVariable studentId: Long,
        @RequestBody request: LeaveSchoolRequest,
    ): ApiResponse<LeaveSchoolResult> {
        val result = commands.handle(
            LeaveSchoolCmd(
                meta = meta(commandId = request.commandId, traceId = request.traceId),
                studentId = studentId,
                leftDate = request.leftDate,
                reason = request.reason,
            ),
        )
        return ApiResponse.ok(result)
    }

    /**
     * 学生档案更正（端点 56）。
     *
     * `studentId` 走路径（同端点 52 的理由：主语是那个学生，路径里出现它能让"请求体指错人"的
     * 误操作在路由层就暴露）。请求体只带三项档案字段 + 两个清空标志 + `reason` + `commandId`。
     *
     * ## 未声明字段在这里**显式拒绝**（与 48/52 不同）
     *
     * [ReviseStudentRequest.unexpectedFields] 接住了请求里所有未声明字段（`status` / 学籍号……），
     * 本方法把它们翻成 `400 + 90001` 并列出字段名。契约（§3.10 的 56 节）明确要求这个端点如此，
     * 而 48/52 是"静默忽略"——两条口径**刻意不同**：建档/离校本来就不承载状态之外的字段语义，
     * 而"更正"如果默默吃掉 `status`，操作人会以为状态也改了。
     *
     * 这一句是本类里唯一的"校验"：它验的是**协议白名单**（只有控制器能看见被 Jackson 接住的键），
     * 不是业务规则。姓名空值/长度、出生日期不晚于业务今天、至少一项实际变化都在聚合里。
     */
    @PostMapping("/{studentId}/revise")
    @PreAuthorize("hasAuthority('enroll:student:manage')")
    open fun revise(
        @PathVariable studentId: Long,
        @RequestBody request: ReviseStudentRequest,
    ): ApiResponse<ReviseStudentResult> {
        if (request.unexpectedFields.isNotEmpty()) {
            rejectUnsupportedStudentField(
                "更正学生档案只接受 name / gender / birthDate / clearGender / clearBirthDate / reason / commandId；" +
                    "不接受：" + request.unexpectedFields.keys.sorted().joinToString("、") +
                    "（状态迁移用端点 52 离校，学籍号一经建档不可改）",
            )
        }
        val result = commands.handle(
            ReviseStudentCmd(
                meta = meta(commandId = request.commandId, traceId = request.traceId),
                studentId = studentId,
                name = request.name,
                gender = request.gender,
                birthDate = request.birthDate,
                clearGender = request.clearGender,
                clearBirthDate = request.clearBirthDate,
                reason = request.reason,
            ),
        )
        return ApiResponse.ok(result)
    }

    /**
     * 学生班级历史（端点 54）。
     *
     * 权限码是 `enroll:student:read`（**不是** `enroll:roster:read`）：这个端点的主语是
     * **学生**、返回的是他本人的全部就读历史，属于"学生档案"这一侧；`roster:read` 回答的是
     * "我带的那个班里有谁"。Q5 裁决把两者刻意分开，就是为了让"教师能看自己班名册"不等于
     * "教师能翻全校任意学生的全部历史"。
     *
     * 参数全部可选：`from`/`to` 过滤 `validFrom` 闭区间，`membershipType` 过滤类型，
     * `termId` 显式解释学期（不存在 ⇒ `400 + 20004`），`asOfDate` 缺省 = 业务今天。
     * 返回**不分页**（一个学生的就读记录受其在校年限约束，不随租户规模增长，同 53 与 F4-A）。
     */
    @GetMapping("/{studentId}/clazz-history")
    @PreAuthorize("hasAuthority('enroll:student:read')")
    open fun clazzHistory(
        @PathVariable studentId: Long,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) from: LocalDate?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) to: LocalDate?,
        @RequestParam(required = false) membershipType: MembershipType?,
        @RequestParam(required = false) termId: Long?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) asOfDate: LocalDate?,
    ): ApiResponse<StudentClazzHistoryView> =
        ApiResponse.ok(
            histories.history(
                studentId = studentId,
                from = from,
                to = to,
                membershipType = membershipType,
                termId = termId,
                asOfDate = asOfDate,
            ),
        )

    /**
     * 学生就读轨迹（端点 62 / RM10：**班级 × 升级型学期展开**）。
     *
     * ## 与端点 54 的分界（为什么不是给 54 加一个 `expandByTerm=true`）
     *
     * 54 的一行 = **一条归属事实**，所以一条跨六年的主班只有 1 行，`derivedGrade` 是
     * "站在今天看它是六年级"；要问"这几年分别几年级"就得对每个历史学期各查一次。
     * 这里的一行 = **一条归属 × 一个升级型学期**，一次请求把整条轨迹（六年 = 12 行）铺完。
     * 两种行语义、两套必填坐标（54 可传 `termId`、这里**必须没有**）、两套上界，
     * 塞进同一个响应会让 `items[i]` 的字段含义随参数翻转（设计文档 §4.1）。
     *
     * 参数与 54 同族但**没有 `termId`**：展开轴就是"全部升级型学期"，再给一个解释学期
     * 等于把 54 的第二语义请回来。`from`/`to` 与 54 逐字同口径——过滤的是归属的 `validFrom`
     * （**不是**按段过滤）；`asOfDate` 不参与过滤，它决定"开放归属展开到哪一学期为止"
     * 与每行的 `effectiveStatus`，缺省 = 业务今天并**必须回显**。
     *
     * 权限码复用 `enroll:student:read`（与 54 同一判定：主语是学生本人）。
     * 返回**不分页**（行数 = 就读学期数，受在校年数约束，同 53/54 口径）。
     */
    @GetMapping("/{studentId}/study-timeline")
    @PreAuthorize("hasAuthority('enroll:student:read')")
    open fun studyTimeline(
        @PathVariable studentId: Long,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) from: LocalDate?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) to: LocalDate?,
        @RequestParam(required = false) membershipType: MembershipType?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) asOfDate: LocalDate?,
    ): ApiResponse<StudentStudyTimelineView> =
        ApiResponse.ok(
            timelines.timeline(
                studentId = studentId,
                from = from,
                to = to,
                membershipType = membershipType,
                asOfDate = asOfDate,
            ),
        )

    /**
     * 组装命令元数据。
     *
     * `tenantId` 取自租户上下文（`X-Tenant-Id` 已由平台的租户过滤器逐请求校验员工关系），
     * `requestedAt` 取 UTC 时钟，`traceId` 由调用方透传。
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

        /** 缺省页长，与契约里的 `size` 缺省一致。 */
        const val DEFAULT_PAGE = 1

        /** 缺省页长，与班级/员工列表的缺省一致（契约：`size` 缺省 20）。 */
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
