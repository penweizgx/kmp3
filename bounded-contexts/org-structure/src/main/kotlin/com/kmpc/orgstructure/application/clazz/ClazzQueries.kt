package com.kmpc.orgstructure.application.clazz

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.ClazzStatus
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.GradeLevel
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.orgstructure.domain.clazz.Clazz
import com.kmpc.orgstructure.domain.clazz.ClazzGradePolicy
import com.kmpc.orgstructure.domain.clazz.ClazzTermSnapshot
import com.kmpc.orgstructure.domain.clazz.ClazzTimeStatus
import com.kmpc.orgstructure.domain.clazz.TERM_SELECTION_ORDER
import java.time.LocalDate

/*
 * 班级读侧（RM3 `ClazzView`）的契约与**派生字段装配**。
 *
 * 查询路径返回只读视图，不返回聚合：将来把"直读聚合表"换成事件喂养的投影表时，
 * 应用层与 API 层契约不用跟着变。派生字段（当前年级、展示名、应结班提示、实际所用学期、
 * 校区学段、时间状态）**不落库、不进事件**，每次查询即时重算。
 */

/**
 * 班级行的**原始快照**（不派生）：供 OHS 端口那类"只问一个事实"的调用使用。
 *
 * 用它回答 `exists` / `clazzName` / `campusOf` / `clazzType` / `existsOpen`：
 * 这些问题不需要学期、不需要派生年级，走 [ClazzView] 会白白多查一轮学期。
 */
data class ClazzSnapshot(
    val clazzId: Long,
    val campusId: Long,
    val clazzType: ClazzType,
    val name: String,
    val gradeLevel: String?,
    val startGradeLevel: String?,
    val startTermId: Long,
    val endTermId: Long?,
    val status: ClazzStatus,
    val closedDate: LocalDate? = null,
    val capacity: Int?,
    val version: Long,
)

/**
 * 班级读模型（RM3），含 §5.4 的全部派生下发字段。
 *
 * ## 列表与详情共用本类型，但**下发字段不同**（C14）
 *
 * [effectiveFromDate] / [effectiveToDate] **只在详情**下发：它们是详情页"有效期"用的展示
 * 派生值（起始学期 `fromDate` / 结束学期 `toDate`），列表用不到、取它们要额外加载学期。
 * 列表路径（`ClazzReadPort.searchClazzes`）恒把这两个字段留成 `null`。
 *
 * `null` **必须原样下发**，不得用 `1970-01-01` / `9999-01-01` 之类哨兵值填充（C14）：
 * `effectiveToDate = null` 的含义是"结束学期未定"，填一个假日期会把它变成"已经结束了"。
 *
 * [campusStage] 同理可空：存量校区确实可能未设学段，读侧原样返回 `null`。
 */
data class ClazzView(
    val clazzId: Long,
    val campusId: Long,
    /**
     * 校区名（C14 同族：列表与详情都下发，前端**不必再查 T5**）。
     *
     * 仍声明成可空：它是**读侧补齐**的展示值，取不到时原样给 `null`，
     * 不用空字符串之类哨兵填充（与 [campusStage] 同一口径）。
     */
    val campusName: String?,
    val clazzType: ClazzType,
    val name: String,
    val gradeLevel: String?,
    val startGradeLevel: String?,
    val startTermId: Long,
    /** 起始学期名；起始学期必填 ⇒ 必有名字（取不到学期会在读侧 `20004` 快速失败）。 */
    val startTermName: String,
    val endTermId: Long?,
    /** 结束学期名；`null` = 结束学期未定（**不是空字符串，更不是哨兵值**）。 */
    val endTermName: String?,
    val status: ClazzStatus,
    /** 最近一次结班的业务日期（仅用于展示/归档分组/排序，不参与在读期推导；`ACTIVE` 恒为 `null`）。 */
    val closedDate: LocalDate? = null,
    val capacity: Int?,
    /** 派生的当前年级 code：升级制取年级域中的 `code`；非升级制取静态标签原文。 */
    val currentGradeLevel: String?,
    /** 派生的当前年级展示名（"中班"）：升级制取年级域展示名；非升级制能对上 code 就用展示名，否则原文。 */
    val currentGradeName: String?,
    /** 派生的展示名：升级制 `"${年级名}·${班级名}"`，非升级制即班级名。 */
    val displayName: String,
    /** 是否已超出年级域（"应结班"）。**只是提示**：不报错、不自动结班。 */
    val graduationWarning: Boolean,
    /** 命中 [graduationWarning] 时的展示文案；未命中为 `null`。 */
    val graduationWarningText: String?,
    /** 实际用于派生与展示的学期（`resolvedTermId`，按 §5.4 四级降级解析）。 */
    val resolvedTermId: Long,
    /** 上者的展示名（C14：列表与详情都下发，前端据此解释"为什么显示这个年级"）。 */
    val resolvedTermName: String,
    /** 校区学段（C14：列表与详情都下发，否则每行都要回查校区）。 */
    val campusStage: SchoolStage?,
    /** 时间状态（读侧派生）：`PLANNED` / `ACTIVE` / `ENDED`，**不落库**。 */
    val timeStatus: ClazzTimeStatus,
    /** 起始学期 `fromDate`；**只在详情**下发，列表恒为 `null`。 */
    val effectiveFromDate: LocalDate? = null,
    /** 结束学期 `toDate`；**只在详情**下发，列表恒为 `null`；`null` = 结束学期未定。 */
    val effectiveToDate: LocalDate? = null,
    val version: Long,
)

/**
 * 班级在**某一个升级型学期**下的段（RM3 的展开形态，2026-10-22 增补）。
 *
 * 与 [ClazzView] 的关系：那个是"一个班在某一个解释学期下的一行"，这个是"一个班 × 轴上每个
 * 升级型学期各一行"，字段取自同一次 `ClazzReadModels.detail` 装配，因此两处派生**必然一致**。
 * 它是给跨边界消费方（enrollment 就读轨迹 RM10 / 端点 62）用的形状，OHS 适配器原样映射成
 * `contracts.vo.ClazzTermSpan`；口径（只升级型、只在读期、与窗口相交）见
 * [ClazzReadPort.findClazzTermSpans]。
 */
data class ClazzTermSpanView(
    val clazzId: Long,
    val campusId: Long,
    val campusName: String?,
    val clazzName: String,
    val clazzType: ClazzType,
    val effectiveFromDate: LocalDate?,
    val effectiveToDate: LocalDate?,
    val termId: Long,
    val termName: String,
    val year: Int?,
    val ordinalInYear: Int?,
    val termFromDate: LocalDate,
    val termToDate: LocalDate,
    val derivedGradeLevel: String?,
    val derivedGrade: String?,
    val derivedDisplayName: String,
    val graduationWarning: Boolean,
    val graduationWarningText: String?,
)

/**
 * 班级读侧的派生装配（T7 列表 / T8 详情共用一个口径）。
 *
 * 与学期侧的 `AcademicTermReadModels` 同构：放在应用层而不是 API 层，
 * 因为控制器只做"协议 ↔ 查询"的翻译，而派生一律要走 [ClazzGradePolicy] 这份纯策略——
 * 否则"写侧校验用的年级"与"读侧展示的年级"会各说各话。
 */
object ClazzReadModels {

    /**
     * 解析目标学期 `resolvedTermId`（§5.4 四级降级：显式 `termId` > 未来班 `startTermId` > 覆盖今天学期 > 最近已开始升级型学期）。
     * `asOfDate` 由调用方传入，本函数不读系统时间。详见 `docs/backend/design-notes/org-structure.md#clazzqueriesktclazzreadmodels`。
     */
    fun resolveTargetTerm(
        startTerm: ClazzTermSnapshot,
        terms: List<ClazzTermSnapshot>,
        asOfDate: LocalDate,
        explicitTerm: ClazzTermSnapshot? = null,
    ): ClazzTermSnapshot {
        explicitTerm?.let { return it }

        // 未来班：今天早于该班起始学期 ⇒ 由它自己的起始学期解释（见方法 KDoc）。
        if (asOfDate.isBefore(startTerm.fromDate)) {
            return startTerm
        }

        val covering = terms.filter { !asOfDate.isBefore(it.fromDate) && !asOfDate.isAfter(it.toDate) }
        val coveringPromotion = covering.filter { it.isPromotion }
        // 级 3：同时落在升级型与自由型学期里（如"寒假集训"落在秋季学期内）时，升级型优先。
        val covered = (coveringPromotion.ifEmpty { covering }).maxWithOrNull(TERM_SELECTION_ORDER)
        if (covered != null) {
            return covered
        }

        val lastStartedPromotion = terms
            .filter { it.isPromotion && !asOfDate.isBefore(it.fromDate) }
            .maxWithOrNull(TERM_SELECTION_ORDER)
        return lastStartedPromotion ?: startTerm
    }

    /**
     * T7 列表项：**不带** `effectiveFromDate` / `effectiveToDate`（C14）。
     *
     * [campusName] 是可空默认参数，只为让"只关心派生年级"的调用方（单测）少传一个展示值；
     * 生产路径（`JpaClazzQueryService.ReadContext`）总是显式传入。
     */
    fun listItem(
        clazz: Clazz,
        startTerm: ClazzTermSnapshot,
        endTerm: ClazzTermSnapshot?,
        campusStage: SchoolStage?,
        terms: List<ClazzTermSnapshot>,
        asOfDate: LocalDate,
        targetTerm: ClazzTermSnapshot,
        campusName: String? = null,
    ): ClazzView = assemble(clazz, startTerm, endTerm, campusStage, terms, asOfDate, targetTerm, withEffectiveDates = false, campusName = campusName)

    /**
     * T8 详情：额外下发 `effectiveFromDate` / `effectiveToDate`
     * （起始学期 `fromDate` / 结束学期 `toDate`，结束学期为空 ⇒ `null` = "未定"）。
     */
    fun detail(
        clazz: Clazz,
        startTerm: ClazzTermSnapshot,
        endTerm: ClazzTermSnapshot?,
        campusStage: SchoolStage?,
        terms: List<ClazzTermSnapshot>,
        asOfDate: LocalDate,
        targetTerm: ClazzTermSnapshot,
        campusName: String? = null,
    ): ClazzView = assemble(clazz, startTerm, endTerm, campusStage, terms, asOfDate, targetTerm, withEffectiveDates = true, campusName = campusName)

    private fun assemble(
        clazz: Clazz,
        startTerm: ClazzTermSnapshot,
        endTerm: ClazzTermSnapshot?,
        campusStage: SchoolStage?,
        terms: List<ClazzTermSnapshot>,
        asOfDate: LocalDate,
        targetTerm: ClazzTermSnapshot,
        withEffectiveDates: Boolean,
        campusName: String?,
    ): ClazzView {
        val grades = ClazzGradePolicy.gradeDomainOf(campusStage)
        // §5.1 第一步：目标学期若是自由型，先换算成它之前最近的升级型学年学期（策略只管算年级）。
        val anchorTerm = ClazzGradePolicy.resolveAcademicYearTerm(targetTerm, terms, startTerm)
        val grade = ClazzGradePolicy.gradeAt(clazz, anchorTerm, startTerm, grades)
        val graduated = ClazzGradePolicy.isGraduated(clazz, anchorTerm, startTerm, grades)

        // 非升级制的"年级"是静态标签：`currentGradeLevel` 原样下发标签（可能是 code，也可能是
        // 培训机构的自由文本），`currentGradeName` 能对上 code 就给展示名。
        val staticLabel = clazz.gradeLevel
        val currentGradeLevel = if (clazz.clazzType.promotes) grade?.code else staticLabel
        val currentGradeName = if (clazz.clazzType.promotes) {
            grade?.displayName
        } else {
            staticLabel?.let { GradeLevel.of(it)?.displayName ?: it }
        }

        return ClazzView(
            clazzId = clazz.clazzId,
            campusId = clazz.campusId,
            campusName = campusName,
            clazzType = clazz.clazzType,
            name = clazz.name,
            gradeLevel = clazz.gradeLevel,
            startGradeLevel = clazz.startGradeLevel,
            startTermId = clazz.startTermId,
            startTermName = startTerm.name,
            endTermId = clazz.endTermId,
            endTermName = endTerm?.name,
            status = clazz.status,
            closedDate = clazz.closedDate,
            capacity = clazz.capacity,
            currentGradeLevel = currentGradeLevel,
            currentGradeName = currentGradeName,
            displayName = ClazzGradePolicy.displayNameAt(clazz, grade),
            graduationWarning = graduated,
            graduationWarningText = if (graduated) ClazzGradePolicy.GRADUATION_WARNING_TEXT else null,
            resolvedTermId = targetTerm.termId,
            resolvedTermName = targetTerm.name,
            campusStage = campusStage,
            timeStatus = ClazzGradePolicy.timeStatusOf(startTerm, endTerm, asOfDate),
            effectiveFromDate = if (withEffectiveDates) startTerm.fromDate else null,
            effectiveToDate = if (withEffectiveDates) endTerm?.toDate else null,
            version = clazz.version,
        )
    }
}

/**
 * 班级只读端口（RM3）。实现必须走租户隔离后的逻辑表。
 *
 * `timeStatus` 可筛（C16）：它是**读侧由日期派生**的值，筛选是纯读操作——
 * 与学期列表 T1 同一口径，同一个概念在两张列表上不能有两套说法。
 */
interface ClazzReadPort {

    /**
     * T7 班级列表。
     *
     * @param timeStatus 按 `asOfDate`（缺省 = 业务今天）派生的时间状态筛选；`null` = 不筛
     * @param termId 显式指定派生所用的目标学期；不存在 ⇒ `20004`。**同时按它筛选"在读"班级**
     *   （`startTerm ≤ termId ≤ endTerm?`，`endTerm` 为空视为开放）——见方法实现处的口径说明
     * @param gradeLevel 年级筛选，**语义随 `termId` 变**（`clazz/api.md` §3.8）：
     *   传了 `termId` ⇒ 按**派生当前年级 code** 匹配；未传 ⇒ 只匹配**静态 `gradeLevel`**
     *   （升级制班级的静态年级恒为空，因此不参与）；`null` 或空白 = 不筛
     * @param keyword 名称**或派生展示名**模糊匹配；`null` 或空白 = 不过滤
     */
    fun searchClazzes(
        campusId: Long? = null,
        clazzType: ClazzType? = null,
        status: ClazzStatus? = null,
        timeStatus: ClazzTimeStatus? = null,
        gradeLevel: String? = null,
        keyword: String? = null,
        termId: Long? = null,
        asOfDate: LocalDate? = null,
        page: ClazzPageRequest = ClazzPageRequest(),
    ): ClazzPage<ClazzView>

    /** T8 班级详情（含 `effectiveFromDate` / `effectiveToDate`）；不存在返回 `null`。 */
    fun findClazz(
        clazzId: Long,
        termId: Long? = null,
        asOfDate: LocalDate? = null,
    ): ClazzView?

    /**
     * 批量取班级视图（含派生展示名，按**业务今天**解析目标学期）。
     *
     * 这是 OHS 的 `ClazzQueryPort.clazzBriefs` 的落点：不存在 / 已逻辑删除的 id
     * **不出现**在结果里（调用方按 id 做映射）。
     *
     * @param withEffectiveDates `true` 时一并算 `effectiveFromDate` / `effectiveToDate`
     *   （多一次学期快照读取；列表路径为了不做 N+1 恒传 `false`）。
     *   2026-10-10（S0）新增：OHS 快照契约 `ClazzBrief` 需要这两个日期来回答
     *   "某个日期是否落在该班在读期内"，那是跨边界消费方（enrollment 的入班/调班/收口）
     *   唯一的期限口径来源；它只有 1~N 个班级、不在列表热路径上，因此这里按需下发。
     */
    fun findClazzViews(
        clazzIds: Collection<Long>,
        termId: Long? = null,
        asOfDate: LocalDate? = null,
        withEffectiveDates: Boolean = false,
    ): List<ClazzView>

    /**
     * 批量展开"这些班级在日期窗口 `[from, to]` 内的**每一个升级型学期**"（2026-10-22 增补）。
     *
     * 口径逐条与 `ClazzQueryPort.clazzTermSpans` 一致（那里是跨边界契约，写得更细）：
     * 只升级型学期、只该班在读期内、只与窗口相交；一次请求内**学期 / 班级 / 校区各加载一次**，
     * 逐段是内存内调用 [ClazzReadModels.detail]（与 T8 详情同一份年级策略）。
     *
     * `to` 为 `null` 时右界收敛到**业务今天**（轨迹不铺未来学期）；`from` 为 `null` = 不设下界。
     * 不存在 / 已逻辑删除的班级**不出现**在结果里。
     */
    fun findClazzTermSpans(
        clazzIds: Collection<Long>,
        from: LocalDate? = null,
        to: LocalDate? = null,
    ): List<ClazzTermSpanView>

    /** 原始行快照（不派生）：回答"存在吗 / 叫什么 / 属于哪个校区 / 结班了吗"。 */
    fun findClazzSnapshot(clazzId: Long): ClazzSnapshot?

    /** 某校区下全部**未结班**班级 id（教师可见范围、点名范围）。 */
    fun activeClazzIds(campusId: Long): List<Long>
}

/** 统一服务端分页请求。`sort` 项格式为 `field` 或 `field,asc|desc`，字段必须命中白名单。 */
data class ClazzPageRequest(
    val page: Int = 1,
    val size: Int = 20,
    val sort: List<String> = emptyList(),
) {
    init {
        if (page < 1) throw BizException(ErrorCode.PARAM_INVALID, "page 必须从 1 开始")
        if (size !in 1..200) throw BizException(ErrorCode.PARAM_INVALID, "size 必须在 1~200 之间")
    }

    val offset: Int get() = (page - 1) * size
}

data class ClazzPage<T>(
    val items: List<T>,
    val page: Int,
    val size: Int,
    val total: Long,
) {
    val totalPages: Int
        get() = if (total == 0L) 0 else ((total - 1) / size + 1).toInt()
}