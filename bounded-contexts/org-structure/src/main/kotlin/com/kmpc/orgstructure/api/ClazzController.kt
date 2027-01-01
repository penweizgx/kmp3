package com.kmpc.orgstructure.api

import com.kmpc.contracts.security.CampusContext
import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.ClazzStatus
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.orgstructure.application.clazz.AcademicTermCommandHandler
import com.kmpc.orgstructure.application.clazz.AcademicTermQueryPort
import com.kmpc.orgstructure.application.clazz.AcademicTermReadModel
import com.kmpc.orgstructure.application.clazz.AcademicTermReadModels
import com.kmpc.orgstructure.application.clazz.ClazzCommandHandler
import com.kmpc.orgstructure.application.clazz.ClazzCommandMeta
import com.kmpc.orgstructure.application.clazz.ClazzCommandResult
import com.kmpc.orgstructure.application.clazz.ClazzPage
import com.kmpc.orgstructure.application.clazz.ClazzPageRequest
import com.kmpc.orgstructure.application.clazz.ClazzReadPort
import com.kmpc.orgstructure.application.clazz.ClazzView
import com.kmpc.orgstructure.application.clazz.CloseClazzCmd
import com.kmpc.orgstructure.application.clazz.DefineAcademicTermCmd
import com.kmpc.orgstructure.application.clazz.OpenClazzCmd
import com.kmpc.orgstructure.application.clazz.ReopenClazzCmd
import com.kmpc.orgstructure.application.clazz.ReviseAcademicTermCmd
import com.kmpc.orgstructure.application.clazz.ReviseClazzCmd
import com.kmpc.orgstructure.domain.clazz.AcademicTermNotFoundException
import com.kmpc.orgstructure.domain.clazz.AcademicTermRuleQueryPort
import com.kmpc.orgstructure.domain.clazz.ClazzNotFoundException
import com.kmpc.orgstructure.domain.clazz.ClazzTimeStatus
import com.kmpc.orgstructure.domain.port.BusinessClock
import com.kmpc.orgstructure.domain.port.TenantIdProvider
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/*
 * V4 单层班级入站适配器（T6~T11）：只做协议与命令/查询翻译，派生与读侧校验均在应用层完成。
 * 权限码：建班 `org:clazz:open`、读 `org:clazz:read`、修订 `org:clazz:update`、结班/重开 `org:clazz:close`。
 * 详见 `docs/backend/design-notes/org-structure.md#clazzcontrollerkt` 及 `docs/backend/api/clazz.md`。
 */

/** 班级：T6 建班 / T7 列表 / T8 详情 / T9 修订 / T10 结班 / T11 重开。 */
@RestController
@RequestMapping("/api/org/clazzes")
open class ClazzController(
    private val commands: ClazzCommandHandler,
    private val queries: ClazzReadPort,
    private val tenantIds: TenantIdProvider,
    private val clock: Clock,
    private val businessClock: BusinessClock,
) {

    /**
     * T7 班级列表。
     *
     * - `status`（持久态 `ACTIVE` / `CLOSED`）与 `timeStatus`（读侧时间态）是**两个维度、各筛各的**；
     * - `gradeLevel` 的语义随 `termId` 变（传了 `termId` ⇒ 按派生当前年级匹配）；
     * - `timeStatus` / `gradeLevel` / `keyword` 的筛选在**派生之后**做，因此传了它们就读侧转内存筛；
     * - 默认排序 `id asc`，**未传 `sort` 时由读侧给默认值**；白名单外的字段由读侧抛 `90001`。
     *
     * 权限码 `org:clazz:read`。
     */
    @GetMapping
    @PreAuthorize("hasAuthority('org:clazz:read')")
    open fun list(
        @RequestParam(required = false) campusId: Long?,
        @RequestParam(required = false) termId: Long?,
        @RequestParam(required = false) clazzType: String?,
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) timeStatus: String?,
        @RequestParam(required = false) gradeLevel: String?,
        @RequestParam(required = false) keyword: String?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) asOfDate: LocalDate?,
        @RequestParam(required = false) page: Int?,
        @RequestParam(required = false) size: Int?,
        @RequestParam(required = false) sort: List<String> = emptyList(),
    ): ApiResponse<ClazzPage<ClazzListItemResponse>> {
        val found = queries.searchClazzes(
            campusId = CampusContext.filter(campusId),
            clazzType = parseFilter(clazzType, "clazzType", ClazzType::of),
            status = parseFilter(status, "status", ClazzStatus::of),
            timeStatus = parseFilter(timeStatus, "timeStatus", ClazzTimeStatus::of),
            gradeLevel = gradeLevel,
            keyword = keyword,
            termId = termId,
            asOfDate = asOfDate,
            page = ClazzPageRequest(page ?: 1, size ?: 20, sort),
        )
        return ApiResponse.ok(
            ClazzPage(
                items = found.items.map { it.toListItemResponse() },
                page = found.page,
                size = found.size,
                total = found.total,
            ),
        )
    }

    /**
     * T8 班级详情：列表行的全部字段 + **只在详情下发**的 `effectiveFromDate` / `effectiveToDate`。
     *
     * 不存在 ⇒ `20002`（[ClazzNotFoundException]）：**不返回 `null` 体**——那会让前端把
     * "班级被删了"与"接口返回了个空对象"混在一起。`termId` 不存在则由读侧抛 `20004`。
     *
     * 权限码 `org:clazz:read`。
     */
    @GetMapping("/{clazzId}")
    @PreAuthorize("hasAuthority('org:clazz:read')")
    open fun detail(
        @PathVariable clazzId: Long,
        @RequestParam(required = false) termId: Long?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) asOfDate: LocalDate?,
    ): ApiResponse<ClazzDetailResponse> {
        val view = queries.findClazz(clazzId, termId, asOfDate) ?: throw ClazzNotFoundException(clazzId)
        return ApiResponse.ok(view.toDetailResponse())
    }

    /**
     * T6 建班（OC5）。
     *
     * 回执只含 `{aggregateId, version, eventTypes}`：最终派生结果（当前年级、展示名、
     * `resolvedTermId`）与系统算出来的字段一律写入后 `GET /api/org/clazzes/{clazzId}`（T8）回读
     * ——`docs/API.md` §3.3.1「写回执不含实体」是契约权威，也是**幂等重放**的要求
     * （回执由 `t_clazz_command` 存下的骨架重建，掺入"当前实体状态"会让同一 `commandId` 重放两次给出不同结果）。
     *
     * `clazzType` 必填（`null` / 非法取值 ⇒ `90001` + `data.fieldErrors.clazzType`）：
     * 它决定年级怎么来，聚合里的 `Clazz.open` 拿的是非空枚举。
     *
     * 权限码 `org:clazz:open`（**与改班/关班分开**：开班是"消耗一个下级序号"的建号动作）。
     */
    @PostMapping
    @PreAuthorize("hasAuthority('org:clazz:open')")
    open fun open(@RequestBody request: ClazzOpenRequest): ApiResponse<ClazzCommandAcceptedResponse> =
        ApiResponse.ok(
            commands.handle(
                OpenClazzCmd(
                    meta = meta(request.commandId, request.traceId),
                    campusId = request.campusId.also(CampusContext::checkTarget),
                    clazzType = requireEnum(request.clazzType, "clazzType", ClazzType::of),
                    name = request.name,
                    startTermId = request.startTermId,
                    startGradeLevel = request.startGradeLevel,
                    gradeLevel = request.gradeLevel,
                    endTermId = request.endTermId,
                    capacity = request.capacity,
                ),
            ).toAcceptedResponse(),
        )

    /**
     * T9 修订班级（OC6）：未传入的字段保持不变。
     *
     * 可改：`name` / `capacity` / `endTermId` / 非升级制的 `gradeLevel`（可空字段用
     * `clearXxx` 显式清空）。不可改的字段与班级**根本不存在的日期字段**一律拒绝，
     * 口径见 [rejectReviseFacts]。
     *
     * 权限码 `org:clazz:update`。
     */
    @PostMapping("/{clazzId}/revise")
    @PreAuthorize("hasAuthority('org:clazz:update')")
    open fun revise(
        @PathVariable clazzId: Long,
        @RequestBody request: ClazzReviseRequest,
    ): ApiResponse<ClazzCommandAcceptedResponse> {
        rejectReviseFacts(request)
        return ApiResponse.ok(
            commands.handle(
                ReviseClazzCmd(
                    meta = meta(request.commandId, request.traceId),
                    clazzId = clazzId,
                    name = request.name,
                    gradeLevel = request.gradeLevel,
                    clearGradeLevel = request.clearGradeLevel,
                    capacity = request.capacity,
                    clearCapacity = request.clearCapacity,
                    endTermId = request.endTermId,
                    clearEndTermId = request.clearEndTermId,
                    reason = request.reason,
                    expectedVersion = request.expectedVersion,
                ),
            ).toAcceptedResponse(),
        )
    }

    /**
     * T10 结班（OC7）。
     *
     * `closeDate` 缺省 = **业务今天**（服务端受理时刻，Asia/Shanghai，取 [BusinessClock]）：
     * 它是"操作时间"，只进 `ClazzClosedEvt` 与 `opt_*`，**不写进班级任何字段**——V4 的 `t_clazz`
     * 没有日期列，班级的结束语义由 `endTermId` 表达。
     *
     * 权限码 `org:clazz:close`。
     */
    @PostMapping("/{clazzId}/close")
    @PreAuthorize("hasAuthority('org:clazz:close')")
    open fun close(
        @PathVariable clazzId: Long,
        @RequestBody request: ClazzCloseRequest,
    ): ApiResponse<ClazzCommandAcceptedResponse> =
        ApiResponse.ok(
            commands.handle(
                CloseClazzCmd(
                    meta = meta(request.commandId, request.traceId),
                    clazzId = clazzId,
                    closeDate = request.closeDate ?: businessClock.today(),
                    endTermId = request.endTermId,
                    reason = request.reason,
                    expectedVersion = request.expectedVersion,
                ),
            ).toAcceptedResponse(),
        )

    /**
     * T11 重开（OC8）：`CLOSED` → `ACTIVE`，误结班的**唯一更正入口**。
     *
     * 没有 `closeDate`：重开不是"撤销某次时间操作"，也不恢复任何归属数据
     * （归属是独立事实，未因结班被修改）。权限码**复用 `org:clazz:close`**（不新增码）。
     */
    @PostMapping("/{clazzId}/reopen")
    @PreAuthorize("hasAuthority('org:clazz:close')")
    open fun reopen(
        @PathVariable clazzId: Long,
        @RequestBody request: ClazzReopenRequest,
    ): ApiResponse<ClazzCommandAcceptedResponse> =
        ApiResponse.ok(
            commands.handle(
                ReopenClazzCmd(
                    meta = meta(request.commandId, request.traceId),
                    clazzId = clazzId,
                    reason = request.reason,
                    expectedVersion = request.expectedVersion,
                ),
            ).toAcceptedResponse(),
        )

    // ── 边界翻译：非法取值必须是业务错误，且**不静默忽略** ─────────────────────

    /**
     * 建班/修订里"不可改的事实"与非入参字段：**出现即 `90001`**，不静默忽略。
     *
     * 两类字段一起拒：
     * - `clazzType` / `startGradeLevel` / `startTermId` / `campusId` 是**建设期事实**
     *   （§4.3 不变量 8）。要换校区或换类型，正确做法是**结班 + 新建**：改历史会让已发生的
     *   归属与任教指向一个语义不同的班级；
     * - `fromDate` / `toDate` 在 V4 里**根本不存在**（班级的时间容器是学期，C4）。
     *   本项目未开 `FAIL_ON_UNKNOWN_PROPERTIES`，若靠 Jackson 静默丢弃，按 v2 契约提交日期的
     *   调用方会以为"日期改成功了"——那比直接报错更糟（`ClazzReviseRequest` 的注释已说明）。
     */
    private fun rejectReviseFacts(request: ClazzReviseRequest) {
        val rejected = buildMap {
            request.clazzType?.let { put("clazzType", it) }
            request.startGradeLevel?.let { put("startGradeLevel", it) }
            request.startTermId?.let { put("startTermId", it.toString()) }
            request.campusId?.let { put("campusId", it.toString()) }
            request.fromDate?.let { put("fromDate", it.toString()) }
            request.toDate?.let { put("toDate", it.toString()) }
        }
        if (rejected.isEmpty()) return
        throw BizException(
            ErrorCode.PARAM_INVALID,
            "clazzType / startGradeLevel / startTermId / campusId 是班级建设期事实，不可提交修改" +
                "（要换校区或换类型请结班后新建）；班级没有日期字段，fromDate / toDate 无法提交：" +
                rejected.keys.joinToString("/"),
            data = mapOf("fieldErrors" to rejected),
        )
    }

    /** 查询筛选项里的枚举：`null` = 不筛；**给了但取值不在枚举内 ⇒ `90001`**（不静默当作"不筛"）。 */
    private fun <T : Any> parseFilter(raw: String?, field: String, parse: (String?) -> T?): T? {
        if (raw == null) return null
        return parse(raw) ?: throw invalidEnum(field, raw)
    }

    /** 命令体里的枚举：必填，缺失与非法都归 `90001`（聚合拿的是非空枚举）。 */
    private fun <T : Any> requireEnum(raw: String?, field: String, parse: (String?) -> T?): T {
        if (raw == null) throw invalidEnum(field, null)
        return parse(raw) ?: throw invalidEnum(field, raw)
    }

    /**
     * 非法枚举值的统一错误体。
     *
     * `data.fieldErrors` 的形状与 `platform-web` 的字段级校验一致（`{"clazzType": "原因"}`，
     * `docs/API.md` §5）：前端据此把提示挂到表单的那一项上，而不是弹一句看不懂的话。
     */
    private fun invalidEnum(field: String, raw: String?): BizException = BizException(
        ErrorCode.PARAM_INVALID,
        if (raw == null) "$field 必填" else "$field 取值非法：$raw",
        data = mapOf("fieldErrors" to mapOf(field to (raw ?: "不能为空"))),
    )

    private fun meta(commandId: UUID, traceId: String?): ClazzCommandMeta = ClazzCommandMeta(
        commandId = commandId,
        tenantId = tenantIds.currentTenantId(),
        actorId = 0L,
        requestedAt = clock.instant(),
        traceId = traceId,
    )

    // ── 读模型 → 响应（照名字搬；派生已在应用层算完）──────────────────────────

    /** T7 列表项：**不带** `effectiveFromDate` / `effectiveToDate`（C14：列表用不到）。 */
    private fun ClazzView.toListItemResponse() = ClazzListItemResponse(
        clazzId = clazzId,
        campusId = campusId,
        campusName = campusName,
        clazzType = clazzType.name,
        name = name,
        gradeLevel = gradeLevel,
        startGradeLevel = startGradeLevel,
        startTermId = startTermId,
        startTermName = startTermName,
        endTermId = endTermId,
        endTermName = endTermName,
        status = status.name,
        closedDate = closedDate,
        timeStatus = timeStatus.name,
        capacity = capacity,
        currentGradeLevel = currentGradeLevel,
        currentGradeName = currentGradeName,
        displayName = displayName,
        resolvedTermId = resolvedTermId,
        resolvedTermName = resolvedTermName,
        campusStage = campusStage?.name,
        graduationWarning = graduationWarning,
        graduationWarningText = graduationWarningText,
        version = version,
    )

    /**
     * T8 详情：列表字段 + 两个展示派生值。
     *
     * `effectiveToDate` 为 `null` **原样下发**（= 结束学期未定），不填 `1970-01-01` /
     * `9999-01-01` 之类哨兵值（C14）：填一个假日期会把它从"未定"变成"已经结束了"。
     */
    private fun ClazzView.toDetailResponse() = ClazzDetailResponse(
        clazzId = clazzId,
        campusId = campusId,
        campusName = campusName,
        clazzType = clazzType.name,
        name = name,
        gradeLevel = gradeLevel,
        startGradeLevel = startGradeLevel,
        startTermId = startTermId,
        startTermName = startTermName,
        endTermId = endTermId,
        endTermName = endTermName,
        status = status.name,
        closedDate = closedDate,
        timeStatus = timeStatus.name,
        capacity = capacity,
        currentGradeLevel = currentGradeLevel,
        currentGradeName = currentGradeName,
        displayName = displayName,
        resolvedTermId = resolvedTermId,
        resolvedTermName = resolvedTermName,
        campusStage = campusStage?.name,
        graduationWarning = graduationWarning,
        graduationWarningText = graduationWarningText,
        effectiveFromDate = effectiveFromDate,
        effectiveToDate = effectiveToDate,
        version = version,
    )
}

/**
 * 写回执：与学期族共用同一骨架（`{aggregateId, version, eventTypes}`）。
 *
 * 与 `ClazzController.kt` 里的同名私有扩展是**两份文件私有的**同一段翻译——
 * 两族端点各自完整、互不依赖（`ClazzDtos.kt` 的类注释解释了为什么不合并成一个共享函数）。
 */
private fun ClazzCommandResult.toAcceptedResponse() = ClazzCommandAcceptedResponse(
    aggregateId = aggregateId,
    version = version,
    eventTypes = eventTypes,
)
/*
 * 学期的入站适配器。
 *
 * 权限码：读 `org:term:read`（T1/T2）、建与改 `org:term:manage`（T3/T4）——
 * 2026-10-04（Phase 4.1-A / S4）已接线（目录 `OrgResourceCatalog` 与本类同批）。
 * 读写分两个码的理由（学期是被班级引用的时间容器，改 `year` 会重解释派生年级）见目录 KDoc。
 * 本控制器只处理 org-structure 的学期；学生名册与入班属于 enrollment。
 */

/** 学期设置：学校时间的权威解释（T1~T4 = 16c~16f）。 */
@RestController
@RequestMapping("/api/org/academic-terms")
open class AcademicTermController(
    private val commands: AcademicTermCommandHandler,
    private val queries: AcademicTermQueryPort,
    private val rules: AcademicTermRuleQueryPort,
    private val tenantIds: TenantIdProvider,
    private val clock: Clock,
) {
    /**
     * T1 学期列表（16c）。
     *
     * - `campusId` 传值 = 该校区**可用集合**（本校区级 ∪ 租户级）；不传 = 全部；
     * - `timeStatus` **可筛**（C16：读侧由日期派生，筛选是纯读操作），口径由 `asOfDate` 决定；
     * - 默认排序 `year desc, fromDate asc`（C17）；
     * - **不下发** `referencedByClazz` / `referencedByClazzCount`（C15：那会把每行变成一次 count）。
     *
     * 权限码 `org:term:read`。
     */
    @GetMapping
    @PreAuthorize("hasAuthority('org:term:read')")
    open fun list(
        @RequestParam(required = false) campusId: Long?,
        @RequestParam(required = false) year: Int?,
        @RequestParam(required = false) ordinalInYear: Int?,
        @RequestParam(required = false) termType: String?,
        @RequestParam(required = false) timeStatus: String?,
        @RequestParam(required = false) asOfDate: LocalDate?,
        @RequestParam(required = false) keyword: String?,
        @RequestParam(required = false) page: Int?,
        @RequestParam(required = false) size: Int?,
        @RequestParam(required = false) sort: List<String> = emptyList(),
    ): ApiResponse<ClazzPage<AcademicTermListItemResponse>> {
        val found = queries.searchTerms(
            campusId = CampusContext.filter(campusId),
            year = year,
            ordinalInYear = ordinalInYear,
            termType = termType,
            timeStatus = timeStatus,
            asOfDate = asOfDate,
            keyword = keyword,
            page = ClazzPageRequest(page ?: 1, size ?: 20, sort),
        )
        // 一页只取一次全量升级型学期：`suggestedYear` / `yearWarning` 的口径是
        // "每条学期**自己** scope 的可用集合"，混合校区的页也不能退化成逐行查询。
        val allPromotionTerms = rules.allPromotionTerms()
        return ApiResponse.ok(
            ClazzPage(
                items = found.items.map {
                    AcademicTermReadModels.listItem(it, allPromotionTerms).toListItemResponse()
                },
                page = found.page,
                size = found.size,
                total = found.total,
            ),
        )
    }

    /** T2 学期详情（16d）：额外下发引用信息（C15）与推定值（C11）/ 软提示（C12）。权限码 `org:term:read`。 */
    @GetMapping("/{termId}")
    @PreAuthorize("hasAuthority('org:term:read')")
    open fun detail(@PathVariable termId: Long): ApiResponse<AcademicTermDetailResponse> {
        val view = queries.findTerm(termId) ?: throw AcademicTermNotFoundException(termId)
        val model = AcademicTermReadModels.detail(
            view = view,
            allPromotionTerms = rules.allPromotionTerms(),
            referencedByClazzCount = rules.referencedByClazzCount(termId),
        )
        return ApiResponse.ok(model.toDetailResponse())
    }

    /**
     * T3 定义学期（16e）：升级型 / 自由型分流。
     *
     * `year` 可提交（不提交用推定值）；`ordinalInYear` 由系统排定，**提交即 `90001`**。
     * **回执只含命令骨架**（`aggregateId` / `version` / `eventTypes`）：最终 `year`（含推定结果）、
     * 系统排定的 `ordinalInYear`、`yearWarning` 一律写入后 `GET /api/org/academic-terms/{termId}`（16d）回读
     * ——`docs/API.md` §3.3.1「写回执不含实体」是契约权威。另外这也是**幂等重放**的要求：
     * 回执由 `t_clazz_command` 里存下的骨架重建，若掺入"当前实体状态"，同一 `commandId` 重放两次会给出不同结果。
     *
     * 权限码 `org:term:manage`（读与写是两个码，理由见目录 KDoc）。
     */
    @PostMapping
    @PreAuthorize("hasAuthority('org:term:manage')")
    open fun create(@RequestBody request: AcademicTermCreateRequest): ApiResponse<ClazzCommandAcceptedResponse> {
        rejectSystemMaintained(request.ordinalInYear)
        return ApiResponse.ok(
            commands.handle(
                DefineAcademicTermCmd(
                    meta = meta(request.commandId, request.traceId),
                    campusId = request.campusId.also(CampusContext::checkTarget),
                    year = request.year,
                    termType = request.termType,
                    name = request.name,
                    fromDate = request.fromDate,
                    toDate = request.toDate,
                    schemeVersion = request.schemeVersion,
                ),
            ).toResponse(),
        )
    }

    /**
     * T4 修订学期（16f）。
     *
     * 未被班级引用 ⇒ `name` / `year` / `fromDate` / `toDate` 都可改；
     * **已被班级引用** ⇒ 只剩 `name` 可直接改，改 `year` / 边界必须带
     * `confirmReinterpretHistory = true`，否则 `90001`（C13）。
     * `ordinalInYear` 与建设期事实（`termType` / `campusId` / `schemeVersion`）都不接受提交。
     *
     * 权限码 `org:term:manage`。
     */
    @PostMapping("/{termId}/revise")
    @PreAuthorize("hasAuthority('org:term:manage')")
    open fun revise(
        @PathVariable termId: Long,
        @RequestBody request: AcademicTermReviseRequest,
    ): ApiResponse<ClazzCommandAcceptedResponse> {
        rejectSystemMaintained(request.ordinalInYear)
        rejectImmutableFacts(
            termType = request.termType?.name,
            campusId = request.campusId,
            schemeVersion = request.schemeVersion,
        )
        return ApiResponse.ok(
            commands.handle(
                ReviseAcademicTermCmd(
                    meta = meta(request.commandId, request.traceId),
                    termId = termId,
                    name = request.name,
                    year = request.year,
                    fromDate = request.fromDate,
                    toDate = request.toDate,
                    confirmReinterpretHistory = request.confirmReinterpretHistory,
                    reason = request.reason,
                    expectedVersion = request.expectedVersion,
                ),
            ).toResponse(),
        )
    }

    /** `ordinalInYear` 是系统维护的纯序号：收一个必然被覆盖的入参只会造成假契约，故直接拒绝。 */
    private fun rejectSystemMaintained(ordinalInYear: Int?) {
        if (ordinalInYear == null) return
        throw BizException(
            ErrorCode.PARAM_INVALID,
            "ordinalInYear 由系统按 (scope, year) 内日期排定，不接受提交；请以响应回显或 T2 详情为准",
            data = mapOf("ordinalInYear" to ordinalInYear.toString()),
        )
    }

    /** 建设期事实：`termType` / `campusId` / `schemeVersion` 一旦确定不可改（学制变更不得重解释历史）。 */
    private fun rejectImmutableFacts(termType: String?, campusId: Long?, schemeVersion: Int?) {
        val rejected = buildMap {
            termType?.let { put("termType", it) }
            campusId?.let { put("campusId", it.toString()) }
            schemeVersion?.let { put("schemeVersion", it.toString()) }
        }
        if (rejected.isEmpty()) return
        throw BizException(
            ErrorCode.PARAM_INVALID,
            "termType / campusId / schemeVersion 是学期建设期事实，不可提交修改：${rejected.keys.joinToString("/")}",
            data = rejected,
        )
    }


    private fun AcademicTermReadModel.toListItemResponse() =
        AcademicTermListItemResponse(
            termId = term.termId,
            campusId = term.campusId,
            scope = term.scope,
            termType = term.termType,
            year = term.year,
            ordinalInYear = term.ordinalInYear,
            name = term.name,
            fromDate = term.fromDate,
            toDate = term.toDate,
            schemeVersion = term.schemeVersion,
            timeStatus = term.timeStatus,
            yearWarning = yearWarning,
            yearWarningText = yearWarningText,
            suggestedYear = suggestedYear,
            version = term.version,
        )

    private fun AcademicTermReadModel.toDetailResponse() = AcademicTermDetailResponse(
        termId = term.termId,
        campusId = term.campusId,
        scope = term.scope,
        termType = term.termType,
        year = term.year,
        ordinalInYear = term.ordinalInYear,
        name = term.name,
        fromDate = term.fromDate,
        toDate = term.toDate,
        schemeVersion = term.schemeVersion,
        timeStatus = term.timeStatus,
        yearWarning = yearWarning,
        yearWarningText = yearWarningText,
        suggestedYear = suggestedYear,
        // 详情必带引用信息（C15）：`referencedByClazzCount` 未取到时按 0 处理不成立，
        // 因此这里用非空断言式的取值——调用方（detail）总是传入实际 count。
        referencedByClazz = referencedByClazz ?: false,
        referencedByClazzCount = referencedByClazzCount ?: 0,
        version = term.version,
    )

    private fun meta(commandId: java.util.UUID, traceId: String?) = ClazzCommandMeta(
        commandId = commandId,
        tenantId = tenantIds.currentTenantId(),
        actorId = 0L,
        requestedAt = clock.instant(),
        traceId = traceId,
    )
}

private fun com.kmpc.orgstructure.application.clazz.ClazzCommandResult.toResponse() =
    ClazzCommandAcceptedResponse(
        aggregateId = aggregateId,
        version = version,
        eventTypes = eventTypes,
    )
