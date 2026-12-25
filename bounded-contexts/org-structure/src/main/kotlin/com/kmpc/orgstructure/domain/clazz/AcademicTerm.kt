package com.kmpc.orgstructure.domain.clazz

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.platform.domain.BaseAggregateRoot
import com.kmpc.platform.domain.requireInvariant
import java.time.Instant
import java.time.LocalDate

/**
 * 学期聚合：学校时间的权威解释器（V4.4：类型分流 + `year` 人工可填 + 序号系统维护）。
 *
 * 班级不存任何日期（C4/D9），一切时间语义都落在学期上：班级引用 `startTermId` / `endTermId`，
 * 派生年级只读 `year` 差。因此本聚合的两个"看起来像派生值"的字段其实是普通业务字段：
 *
 * - [year]：**人工可填的学年标签**（C11）。提交了就照写照存，不提交才用系统推定值；
 *   读侧与派生一律按落库值，**绝不使用推定值**（推定值只做表单默认值与提示文案）；
 * - [ordinalInYear]：**本学年第几个升级型学期**（1..N）。系统按 `(fromDate, toDate, termId)`
 *   排定，只做排序 / 唯一性 / 展示，**不决定任何学年边界**（V4.3 的"归入信号"语义已撤销）。
 *   它**不是任何命令的入参**（`define` / `revise` 都收不到它），只在读侧回显。
 *
 * 跨聚合事实（是否与别的学期重叠、是否已被班级引用、目标分组里排第几）一律由应用层
 * 用端口查好后传入，聚合只做自身规则守卫与状态迁移。
 */
class AcademicTerm private constructor(
    termId: Long,
    val campusId: Long?,
    val termType: AcademicTermType,
    year: Int?,
    ordinalInYear: Int?,
    name: String,
    fromDate: LocalDate,
    toDate: LocalDate,
    val schemeVersion: Int,
) : BaseAggregateRoot(termId) {

    var name: String = name
        private set

    /** 学年标识（人工可填）；自由型恒为 `null`。 */
    var year: Int? = year
        private set

    /** 系统排定的学年内序号（1..N）；自由型恒为 `null`。 */
    var ordinalInYear: Int? = ordinalInYear
        private set

    var fromDate: LocalDate = fromDate
        private set

    var toDate: LocalDate = toDate
        private set

    val termId: Long get() = id

    /** 是否参与升级轴：只有升级型才有 `year` / `ordinalInYear`，才受重叠校验约束。 */
    val isPromotion: Boolean get() = termType == AcademicTermType.PROMOTION

    companion object {
        /**
         * 学期名称长度上限（C18）。**DB 列宽即契约**：`t_academic_term.term_name` 为 `VARCHAR(64)`，
         * 领域层在这里挡住超长值，而不是等 MySQL 抛数据截断/约束错误（那样既晚又难读）。
         */
        const val MAX_NAME_LENGTH = 64

        /**
         * 定义学期。
         *
         * [year] 是**已经定稿**的学年标识：应用层先按 C11 取"提交值 else 推定值"，
         * 再传进来（自由型必须传 `null`）。[ordinalInYear] 是应用层按目标 `(scope, year)` 分组
         * 排定后的序号，同样必须传最终值——聚合不重算，只校验形状与年份范围。
         */
        fun define(
            termId: Long,
            tenantId: Long,
            campusId: Long?,
            termType: AcademicTermType,
            name: String,
            fromDate: LocalDate,
            toDate: LocalDate,
            year: Int?,
            ordinalInYear: Int?,
            schemeVersion: Int,
            definedAt: Instant,
        ): AcademicTerm {
            requireInvariant(tenantId > 0, "学期事件必须带租户 id")
            requireInvariant(termId > 0, "学期 id 必须为正")
            requireInvariant(campusId == null || campusId > 0, "校区 id 必须为正")
            requireInvariant(schemeVersion > 0, "学期制度版本必须为正")
            requireInvariant(name.isNotBlank(), "学期名称不能为空")
            requireTermRule(name.length <= MAX_NAME_LENGTH, "学期名称长度不能超过 $MAX_NAME_LENGTH 个字符")
            requireValidRange(fromDate, toDate)
            requirePromotionShape(termType, year, ordinalInYear, fromDate, toDate)

            val term = AcademicTerm(
                termId = termId,
                campusId = campusId,
                termType = termType,
                year = year,
                ordinalInYear = ordinalInYear,
                name = name,
                fromDate = fromDate,
                toDate = toDate,
                schemeVersion = schemeVersion,
            )
            term.register(
                AcademicTermDefinedEvt(
                    termId = termId,
                    tenantId = tenantId,
                    campusId = campusId,
                    termType = termType,
                    name = name,
                    fromDate = fromDate,
                    toDate = toDate,
                    year = year,
                    ordinalInYear = ordinalInYear,
                    schemeVersion = schemeVersion,
                    definedAt = definedAt,
                ),
            )
            return term
        }

        /**
         * 从持久化快照重建聚合。
         *
         * 恢复路径不重放业务校验、不注册领域事件；仓储适配器负责用它把实体搬回领域层。
         */
        fun restore(
            termId: Long,
            campusId: Long?,
            termType: AcademicTermType,
            name: String,
            fromDate: LocalDate,
            toDate: LocalDate,
            year: Int?,
            ordinalInYear: Int?,
            schemeVersion: Int,
            version: Long = 0,
        ): AcademicTerm = AcademicTerm(
            termId = termId,
            campusId = campusId,
            termType = termType,
            year = year,
            ordinalInYear = ordinalInYear,
            name = name,
            fromDate = fromDate,
            toDate = toDate,
            schemeVersion = schemeVersion,
        ).also { it.restorePersistedVersion(version) }
    }

    /**
     * 修订学期（C11 / C13）。
     *
     * 硬校验只剩两条 + 一条确认语义：
     * 1. `fromDate <= toDate`，且升级型的两个边界年份必须 ∈ {`year`, `year + 1`}（`90001`）；
     * 2. 自由型不得提交 `year`（`90001`）；
     * 3. **已被班级引用**时（[referencedByClazzCount] > 0）：`name` 仍可直接改；
     *    **改 `year` / 边界必须带 [reinterpretConfirmed]**，否则 `90001`
     *    （文案要说明"会影响 N 个班级的派生年级"）。V4.3 的"存在班级周期即硬阻断"已废除。
     *
     * [systemOrdinalInYear] 是应用层在**目标 `(scope, year)` 分组**里排定的最终序号；
     * 改 `year`（换组）或改日期都会重排，聚合只落库不自行计算。
     *
     * @return 本次变化的字段名集合（空集合表示无变化、未发事件）。
     */
    fun revise(
        tenantId: Long,
        name: String?,
        year: Int?,
        fromDate: LocalDate?,
        toDate: LocalDate?,
        reinterpretConfirmed: Boolean,
        referencedByClazzCount: Int,
        systemOrdinalInYear: Int?,
        reason: String,
        changedAt: Instant,
    ): Set<String> {
        requireInvariant(tenantId > 0, "学期事件必须带租户 id")
        requireInvariant(reason.isNotBlank(), "学期修订原因不能为空")

        val nextName = name ?: this.name
        requireInvariant(nextName.isNotBlank(), "学期名称不能为空")
        requireTermRule(nextName.length <= MAX_NAME_LENGTH, "学期名称长度不能超过 $MAX_NAME_LENGTH 个字符")
        val nextFromDate = fromDate ?: this.fromDate
        val nextToDate = toDate ?: this.toDate
        requireValidRange(nextFromDate, nextToDate)

        if (year != null && termType == AcademicTermType.FREE) {
            throw BizException(
                ErrorCode.PARAM_INVALID,
                "自由型学期没有学年标识，不得提交 year",
            )
        }
        val nextYear = if (isPromotion) (year ?: this.year) else null
        val yearChanged = nextYear != this.year
        val boundaryChanged = nextFromDate != this.fromDate || nextToDate != this.toDate

        // C13：已被班级引用的学期，改 year / 边界必须显式确认"重解释历史"。
        requireReinterpretHistoryConfirmed(
            referencedByClazzCount = referencedByClazzCount,
            changesHistory = yearChanged || boundaryChanged,
            confirmed = reinterpretConfirmed,
        )

        val nextOrdinalInYear = if (isPromotion) {
            requirePromotionShape(termType, nextYear, systemOrdinalInYear ?: this.ordinalInYear, nextFromDate, nextToDate)
            systemOrdinalInYear ?: this.ordinalInYear
        } else {
            null
        }
        val ordinalChanged = nextOrdinalInYear != this.ordinalInYear

        if (nextName == this.name && !yearChanged && !boundaryChanged && !ordinalChanged) {
            return emptySet()
        }

        // 前后快照必须先取：`buildSet` 的 lambda 接收者是 `MutableSet`，
        // 在它内部写 `this.name` 取到的是集合而不是聚合。
        val beforeName = this.name
        val beforeYear = this.year
        val beforeOrdinalInYear = this.ordinalInYear
        val beforeFromDate = this.fromDate
        val beforeToDate = this.toDate

        val changedFields = buildSet {
            if (nextName != beforeName) add("name")
            if (yearChanged) add("year")
            if (nextFromDate != beforeFromDate) add("fromDate")
            if (nextToDate != beforeToDate) add("toDate")
            if (nextOrdinalInYear != beforeOrdinalInYear) add("ordinalInYear")
        }

        this.name = nextName
        this.year = nextYear
        this.ordinalInYear = nextOrdinalInYear
        this.fromDate = nextFromDate
        this.toDate = nextToDate

        register(
            AcademicTermRevisedEvt(
                termId = termId,
                tenantId = tenantId,
                changedFields = changedFields,
                beforeName = beforeName,
                afterName = nextName,
                yearBefore = beforeYear,
                yearAfter = nextYear,
                ordinalInYear = nextOrdinalInYear,
                beforeFromDate = beforeFromDate,
                beforeToDate = beforeToDate,
                afterFromDate = nextFromDate,
                afterToDate = nextToDate,
                reinterpretedHistory = referencedByClazzCount > 0 && (yearChanged || boundaryChanged),
                referencedByClazzCount = referencedByClazzCount,
                reason = reason,
                changedAt = changedAt,
            ),
        )
        return changedFields
    }

    /**
     * 读取时派生时间状态，不靠定时任务改写聚合状态。
     *
     * 自由型与升级型同样适用：`timeStatus` 只回答"这条学期现在处于哪一段"，与升级轴无关。
     */
    fun timeStatus(asOfDate: LocalDate): AcademicTermTimeStatus = when {
        asOfDate.isBefore(fromDate) -> AcademicTermTimeStatus.PLANNED
        asOfDate.isAfter(toDate) -> AcademicTermTimeStatus.ENDED
        else -> AcademicTermTimeStatus.ACTIVE
    }

    /** 两个学期日期区间是否相交。升级型的重叠校验由应用层按"该校区可用集合"执行。 */
    fun overlaps(other: AcademicTerm): Boolean =
        rangesOverlap(fromDate, toDate, other.fromDate, other.toDate)

    /** 是否与给定区间相交；应用层用学期摘要做升级型重叠判定。 */
    fun overlaps(fromDate: LocalDate, toDate: LocalDate): Boolean =
        rangesOverlap(this.fromDate, this.toDate, fromDate, toDate)
}

/**
 * C13 的确认守卫：学期**已被班级引用**时，改 `year` / 日期边界必须显式确认"重解释历史"。
 *
 * 抽成一处共用函数的理由：应用层要在**任何写库之前**先拒绝（拒绝不能发生在状态变更后），
 * 聚合层还要再兜一次（领域规则不能只靠调用方自觉），两处必须是同一句话、同一个错误码。
 * `name` 不受此限——改名不改变任何班级的派生年级。
 */
internal fun requireReinterpretHistoryConfirmed(
    referencedByClazzCount: Int,
    changesHistory: Boolean,
    confirmed: Boolean,
) {
    if (referencedByClazzCount <= 0 || !changesHistory || confirmed) {
        return
    }
    throw BizException(
        ErrorCode.PARAM_INVALID,
        "该学期已被 $referencedByClazzCount 个班级引用，改 year 或日期边界会重解释这些班级的派生年级；" +
            "确认后请带 confirmReinterpretHistory=true 重新提交",
        data = mapOf("referencedByClazzCount" to referencedByClazzCount.toString()),
    )
}

/** 两个闭区间是否相交（含端点）。重叠校验与"覆盖对"判定共用同一口径。 */
fun rangesOverlap(
    leftFrom: LocalDate,
    leftTo: LocalDate,
    rightFrom: LocalDate,
    rightTo: LocalDate,
): Boolean = !leftFrom.isAfter(rightTo) && !rightFrom.isAfter(leftTo)

/**
 * V4.4 学期侧的业务规则拒绝统一 `90001`。
 *
 * 依据 `README §9 错误码`：**参数 / 组合非法与各类守卫拒绝统一 `90001`**
 * （含升级型年份越界、升级型重叠、自由型带 `year`、被引用学期缺确认）。
 * 与 [requireInvariant]（`90008`）的分工：`90001` 是"请求内容/组合不合法"，
 * `90008` 留给"这条数据当前状态不满足不变量"这类通用守卫。
 */
internal fun requireTermRule(condition: Boolean, message: String) {
    if (!condition) throw BizException(ErrorCode.PARAM_INVALID, message)
}

private fun requireValidRange(fromDate: LocalDate, toDate: LocalDate) {
    requireInvariant(!fromDate.isAfter(toDate), "学期起止日期非法：$fromDate > $toDate")
}

/**
 * 类型分流（不变量 2/3）与**唯一的 `year` 硬校验**（G5）。
 *
 * - 升级型：必须有 `year` 与序号；`fromDate` / `toDate` 的年份必须 ∈ {`year`, `year + 1`}；
 * - 自由型：必须**没有** `year` 与序号（提交即 `90001`）。
 *
 * **不做更细的学年边界校验**：学年起始月因校而异，硬编码"8 月 1 日"只会误拒合法数据，
 * 更细的异常交给读侧软提示 `yearWarning`（C12）。
 */
private fun requirePromotionShape(
    termType: AcademicTermType,
    year: Int?,
    ordinalInYear: Int?,
    fromDate: LocalDate,
    toDate: LocalDate,
) {
    when (termType) {
        AcademicTermType.PROMOTION -> {
            requireTermRule(year != null, "升级型学期必须带学年标识 year")
            requireTermRule(year!! in 1900..2999, "学期学年不合法：$year")
            requireTermRule(
                ordinalInYear != null && ordinalInYear >= 1,
                "升级型学期必须带系统排定的学年内序号",
            )
            requireTermRule(
                fromDate.year == year || fromDate.year == year + 1,
                "升级型学期开始日期的年份必须落在 {year, year+1}：fromDate=$fromDate，year=$year",
            )
            requireTermRule(
                toDate.year == year || toDate.year == year + 1,
                "升级型学期结束日期的年份必须落在 {year, year+1}：toDate=$toDate，year=$year",
            )
        }

        AcademicTermType.FREE -> {
            requireTermRule(year == null, "自由型学期没有学年标识，不得提交 year")
            requireTermRule(ordinalInYear == null, "自由型学期不占升级轴序号，不得提交 ordinalInYear")
        }
    }
}
