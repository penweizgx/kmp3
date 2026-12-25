package com.kmpc.orgstructure.application.clazz

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.orgstructure.domain.clazz.AcademicTermScopePolicy
import com.kmpc.orgstructure.domain.clazz.AcademicTermSummary
import com.kmpc.orgstructure.domain.clazz.AcademicTermType
import com.kmpc.orgstructure.domain.clazz.AcademicTermWarningPolicy
import com.kmpc.orgstructure.domain.clazz.AcademicTermYearSuggestion
import java.time.LocalDate

/*
 * 学期查询契约。
 *
 * 查询路径返回只读视图，不返回聚合：这样后续把“直读聚合表”换成“事件喂养的投影表”时，
 * API 与应用层契约不用跟着变。这里的视图与 `docs/ddd-modeling-v3/clazz/query-readmodels.md`
 * 的 RM1 保持同一词汇；成员、纠错和审计时间线分别属于 enrollment 与后续阶段。
 */

/**
 * 学期视图（RM1）。`timeStatus` 按查询时点派生，不落库、不靠定时任务改写。
 *
 * V4.4 字段口径：
 * - `year` / `ordinalInYear` **都可空**：自由型（`FREE`）两者恒为 `null`（不占升级轴号）；
 *   升级型两者非空。`ordinalInYear` 是**系统排定的纯序号**，只在读侧回显，不是任何命令的入参；
 * - [scope] 由「领域层可空 `campusId`」派生（`null` = 租户级），**不能**用物理列判空
 *   （物理列用哨兵 `0` 表示租户级，见 `AcademicTermEntity` 的映射约定）。
 */
data class AcademicTermView(
    val termId: Long,
    val campusId: Long?,
    val scope: String,
    val year: Int?,
    val ordinalInYear: Int?,
    val termType: String,
    val name: String,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val schemeVersion: Int,
    val timeStatus: String,
    val version: Long,
)

interface AcademicTermQueryPort {
    /**
     * T1 学期列表。
     *
     * `campusId` 传值 = 该校区**可用集合**（本校区级 ∪ 租户级，C10c）；不传 = 全部。
     * `year` / `ordinalInYear` / `termType` / `timeStatus` / `keyword` 都可筛；
     * `timeStatus` 由日期对 `asOfDate`（缺省 = 业务今天）派生，**筛选是纯读操作**（C16）。
     * 未传 `sort` 时默认 `year desc, fromDate asc`（C17）。
     */
    fun searchTerms(
        campusId: Long? = null,
        year: Int? = null,
        ordinalInYear: Int? = null,
        fromDate: LocalDate? = null,
        toDate: LocalDate? = null,
        includeCampusOverride: Boolean = true,
        termType: String? = null,
        timeStatus: String? = null,
        asOfDate: LocalDate? = null,
        schemeVersion: Int? = null,
        keyword: String? = null,
        page: ClazzPageRequest = ClazzPageRequest(),
    ): ClazzPage<AcademicTermView>

    fun findTerm(termId: Long): AcademicTermView?
}
/**
 * 学期读侧的**派生字段装配**（T1 列表 / T2 详情共用一个口径）。
 *
 * 三个派生值都不落库、每次查询即时重算（`README §6.4`）：
 *
 * - [suggestedYear]：C11 推定值（date-aware 四步；范围 = **该学期自己 scope 的可用集合**）；
 * - [yearWarning] / [yearWarningText]：C12 学年一致性软提示，**只提示、不拒绝、不改数据**；
 * - [referencedByClazz] / [referencedByClazzCount]：**只在 T2 详情**下发（C15：列表给了就是 N+1）。
 *
 * 放在应用层而不是 API 层：控制器只做"协议 ↔ 查询"的翻译，派生口径必须与写侧
 * （`AcademicTermCommandHandler` 的推定与排号）共用同一份纯策略，否则"读侧提示的值"
 * 与"写侧落库的值"会各说各话。
 *
 * ⚠️ 推定与提示都**排除该学期自己**（[AcademicTermYearSuggestion.suggest] 的 `excludeTermId`）：
 * "把春季学期误填成 `year = 2027` 之后再看推定值"必须仍然给 `2026`（`README §1.5` 的例子），
 * 否则提示会自我印证成错值。
 */
data class AcademicTermReadModel(
    val term: AcademicTermView,
    /** C11 推定值；自由型恒为 `null`（它没有学年标识）。 */
    val suggestedYear: Int?,
    /** C12 软提示是否命中。 */
    val yearWarning: Boolean,
    /** 软提示文案，**只在命中时给出**（未命中为 `null`）。 */
    val yearWarningText: String?,
    /** 该学期是否被班级引用；`null` = 本次读法不下发该字段（T1 列表）。 */
    val referencedByClazz: Boolean? = null,
    /** 引用它的班级条数；`null` = 本次读法不下发该字段（T1 列表）。 */
    val referencedByClazzCount: Int? = null,
)

object AcademicTermReadModels {

    /**
     * T1 列表项：**不带** `referencedByClazz` / `referencedByClazzCount`（C15）。
     *
     * [allPromotionTerms] 是该租户**全部**升级型学期——一页只取一次，
     * 每项按自己的 `campusId` 取"可用集合"，因此混合校区的页也不会退化成逐行查询。
     */
    fun listItem(
        view: AcademicTermView,
        allPromotionTerms: List<AcademicTermSummary>,
    ): AcademicTermReadModel = assemble(view, allPromotionTerms, referencedByClazzCount = null)

    /**
     * T2 详情：额外下发 `referencedByClazz` + `referencedByClazzCount`
     * （前者供前端弹"重解释历史"确认框，后者让文案能写"会影响 N 个班级"，C13/C15）。
     */
    fun detail(
        view: AcademicTermView,
        allPromotionTerms: List<AcademicTermSummary>,
        referencedByClazzCount: Int,
    ): AcademicTermReadModel = assemble(view, allPromotionTerms, referencedByClazzCount = referencedByClazzCount)

    private fun assemble(
        view: AcademicTermView,
        allPromotionTerms: List<AcademicTermSummary>,
        referencedByClazzCount: Int?,
    ): AcademicTermReadModel {
        val referenceFields = referencedByClazzCount?.let { count -> count to (count > 0) }
        // 自由型不占升级轴：既没有 year / ordinalInYear，也不参与推定与起始月比较。
        if (view.termType != AcademicTermType.PROMOTION.name) {
            return AcademicTermReadModel(
                term = view,
                suggestedYear = null,
                yearWarning = false,
                yearWarningText = null,
                referencedByClazz = referenceFields?.second,
                referencedByClazzCount = referenceFields?.first,
            )
        }
        val available = AcademicTermScopePolicy.availableSet(allPromotionTerms, view.campusId)
        val suggestedYear = AcademicTermYearSuggestion.suggest(
            fromDate = view.fromDate,
            availableTerms = available,
            excludeTermId = view.termId,
        )
        val warning = view.year?.let { AcademicTermWarningPolicy.warnings(available)[it] }
        return AcademicTermReadModel(
            term = view,
            suggestedYear = suggestedYear,
            yearWarning = warning != null,
            yearWarningText = warning?.let { AcademicTermWarningPolicy.warningText(it, suggestedYear) },
            referencedByClazz = referenceFields?.second,
            referencedByClazzCount = referenceFields?.first,
        )
    }
}
