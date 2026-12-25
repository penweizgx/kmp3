package com.kmpc.orgstructure.domain.clazz

import java.time.LocalDate
import kotlin.math.abs

/**
 * 学期侧的纯派生规则（无状态、无 Spring、无 IO）。
 *
 * 放在领域层而不是散在查询服务/命令处理器里，理由是这几块都被**写侧与读侧同时需要**，
 * 必须"同一份算法两处共用"，否则"命令侧算出的序号"与"读侧回显的序号"会各说各话：
 *
 * - [AcademicTermScopePolicy]：可用集合口径与「校区覆盖租户」例外（C10c）；
 * - [AcademicTermOrdinalPolicy]：序号排定与破平（写侧落库、读侧展示）；
 * - [AcademicTermYearSuggestion]：学年推定值 `suggestedYear`（C11 的表单默认值）；
 * - [AcademicTermWarningPolicy]：学年一致性软提示 `yearWarning`（C12，只提示、不阻断）。
 *
 * 后两块都**不落库、不发事件**：推定值与软提示是"每次查询即时重算"的读侧启发式
 * （改一条数据后可能亮起或熄灭），落库只会带来"提示与数据不一致"的维护负担。
 */

/**
 * 学期摘要：跨聚合规则判定与读侧学年派生所需的**最小字段集**。
 *
 * 带 `name` 只为**冲突回显**（`api.md` T3 规则要求错误信息里给出冲突学期的名称），
 * 不参与任何排序或判定。`ordinalInYear` 在这里**允许为 `null`**：
 * 它是"系统将要排定的位次"，待落库的学期（`reservedSlot`）还没有它。
 */
data class AcademicTermSummary(
    val termId: Long,
    val name: String,
    val campusId: Long?,
    val termType: AcademicTermType,
    val year: Int?,
    val ordinalInYear: Int?,
    val fromDate: LocalDate,
    val toDate: LocalDate,
)

/** 学年一致性软提示的判定结果（C12）。 */
data class AcademicTermYearWarning(
    /** 被提示的学年。 */
    val year: Int,
    /** 该学年的起始月（= 该学年最早的升级型学期 `fromDate` 所在月）。 */
    val startMonth: Int,
    /** 与之不一致的相邻学年。 */
    val neighborYear: Int,
    /** 相邻学年的起始月。 */
    val neighborStartMonth: Int,
)

/**
 * 学期 scope 口径（C10c / §6.1）。
 *
 * **scope 就是 `campusId`**：`null` = 租户级学期（全校区通用），非空 = 校区级学期。
 * 它是唯一性键、重叠校验范围、推定值范围与软提示范围的共同基础——口径必须只有一处。
 */
object AcademicTermScopePolicy {

    /**
     * 可用集合（C10c）：校区级学期看「本校区级 ∪ 租户级」；租户级学期只看「租户级」。
     *
     * 端口实现按同一口径在 SQL 里过滤；这里保留纯函数版本，供读侧分组与单测直接复用。
     */
    fun availableSet(
        terms: Collection<AcademicTermSummary>,
        scope: Long?,
    ): List<AcademicTermSummary> =
        if (scope == null) {
            terms.filter { it.campusId == null }
        } else {
            terms.filter { it.campusId == null || it.campusId == scope }
        }

    /**
     * 覆盖对例外（C10c）：同 `(year, ordinalInYear)` 的「校区级覆盖租户默认」**不算冲突**。
     *
     * 只在"新/改的是校区级学期、对端是租户级升级型学期、且两者 `(year, ordinalInYear)` 相同"时成立。
     * 覆盖是**读侧解析口径**：两者并存、互不改写，解析学期时校区级优先。
     */
    fun isCampusOverridePair(
        scope: Long?,
        year: Int?,
        ordinalInYear: Int?,
        other: AcademicTermSummary,
    ): Boolean = scope != null &&
        other.campusId == null &&
        other.termType == AcademicTermType.PROMOTION &&
        year != null &&
        other.year == year &&
        other.ordinalInYear != null &&
        other.ordinalInYear == ordinalInYear
}

/**
 * 序号排定（README §6.1）。
 *
 * `ordinalInYear` 是**纯序号**：本学年第几个升级型学期（1..N），只做排序 / 唯一性 / 展示，
 * **不决定任何学年边界**（V4.3 的"归入信号"语义已撤销）。它由系统按该 `(scope, year)` 内日期排定，
 * **不是任何命令的入参**（收一个必然被覆盖的入参只会造成假契约），只在读侧回显。
 */
object AcademicTermOrdinalPolicy {

    /**
     * 破平口径（README §6.1）：同 `fromDate` ⇒ 按 `toDate`、再按 `termId` 升序，
     * **保证定序确定且唯一**。
     */
    val TERM_ORDER: Comparator<AcademicTermSummary> =
        compareBy({ it.fromDate }, { it.toDate }, { it.termId })

    /** 把同一分组的学期排成 `1..N`；调用方须先按 `(scope, year)` 过滤。 */
    fun assign(terms: Collection<AcademicTermSummary>): Map<Long, Int> =
        terms.sortedWith(TERM_ORDER)
            .mapIndexed { index, term -> term.termId to index + 1 }
            .toMap()

    /** 单个学期在给定分组内的位次；不在集合里返回 `null`。 */
    fun ordinalOf(terms: Collection<AcademicTermSummary>, termId: Long): Int? = assign(terms)[termId]
}

/**
 * 学年推定值（C11 / §6.4 的 date-aware 四步）。
 *
 * **只做表单默认值与提示文案，绝不覆盖人工提交值**；判定的"现有学年"范围 =
 * [AcademicTermScopePolicy.availableSet] 的可用集合。
 *
 * ```text
 * 设 M = 可用集合中「year 最大」的那个学年的起始月
 *        （= 该学年最早的升级型学期 fromDate 的月份；集合里没有任何升级型学期时 M 不存在）
 * ① fromDate 落在某个现有学年的日期区间 [min fromDate, max toDate] 内 ⇒ 该学年的 year；
 * ② 否则集合里还没有任何学年 ⇒ fromDate 的年份；
 * ③ 否则月份 >= M ⇒ 新学年 ⇒ 现有最大 year + 1；
 * ④ 否则（月份 < M）⇒ 本学年的后半段 ⇒ 沿用现有最大 year。
 * ```
 */
object AcademicTermYearSuggestion {

    /**
     * 计算推定值。
     *
     * **为什么 date-aware**：录春季学期（秋季已存在、次年 3 月开班）时"一律 max+1"会推成
     * `2027`——**正是最危险的那个错值**；`M = 9`、月份 `3 < 9` ⇒ 规则 ④ 给回本学年。
     * **为什么区间判定在月份判定之前**：跨日历年仍是同一学年，落在已有学年区间内就是它。
     *
     * [excludeTermId] 用于**修订**场景：看"这条学期该怎么填"时必须把自己排除，
     * 否则"把春季学期误填成 `year = 2027` 后再看推定值"会自我印证成 `2027`
     * （README §1.5 的例子要求此时仍推定为 `2026`）。
     *
     * 多个学年的日期区间理论上不会互相包含（升级型不得重叠，只有覆盖对例外）；
     * 万一数据异常出现重叠，取**最小** `year`，保证结果确定。
     */
    fun suggest(
        fromDate: LocalDate,
        availableTerms: Collection<AcademicTermSummary>,
        excludeTermId: Long? = null,
    ): Int {
        val promotionTerms = availableTerms.filter {
            it.termType == AcademicTermType.PROMOTION && it.year != null && it.termId != excludeTermId
        }
        if (promotionTerms.isEmpty()) {
            // ② 还没有任何学年：只能按日历年给默认值。
            return fromDate.year
        }
        val byYear = promotionTerms.groupBy { requireNotNull(it.year) }
        val containing = byYear.entries
            .sortedBy { it.key }
            .firstOrNull { (_, terms) ->
                val start = terms.minOf { it.fromDate }
                val end = terms.maxOf { it.toDate }
                !fromDate.isBefore(start) && !fromDate.isAfter(end)
            }
        if (containing != null) {
            // ① 落在某个现有学年的日期区间内 ⇒ 该学年（跨日历年仍是同一学年）。
            return containing.key
        }
        val maxYear = byYear.keys.max()
        val startMonth = byYear.getValue(maxYear).minOf { it.fromDate }.monthValue
        return if (fromDate.monthValue >= startMonth) {
            // ③ 已到/过了本学年的起始月 ⇒ 认为是下一个学年。
            maxYear + 1
        } else {
            // ④ 早于起始月 ⇒ 是本学年的后半段（典型：春季学期）。
            maxYear
        }
    }
}

/**
 * 学年一致性软提示（C12）。
 *
 * 取每学年最早的升级型学期 `fromDate` 所在月为其「起始月」；**相邻学年起始月相差 ≥ 2 个月**
 * ⇒ 这些学年的学期都带 `yearWarning`（两侧都提示）。
 *
 * - **只提示、不拒绝、不改数据、不影响派生**（年级一律按人工填的 `year` 算）；
 * - **允许误报**（按自然年定义学年的学校不会触发，学年划分特殊的学校可能常亮），
 *   前端**不得**因此隐藏或禁用数据；
 * - 纠正 `year` 后自动消失（每次查询即时重算）；
 * - **比较范围 = 该校区可用学年集合**（与重叠校验、推定值同口径）。
 */
object AcademicTermWarningPolicy {

    /** 起始月相差达到这个月数就提示（C12：≥ 2 个月）。 */
    const val MIN_START_MONTH_GAP = 2

    /**
     * 各学年的「起始月」：取该学年**最早的升级型学期** `fromDate` 所在月。
     *
     * 只统计升级型（自由型没有 `year`，也不参与该序列）。返回按 `year` 升序。
     */
    fun yearStartMonths(availableTerms: Collection<AcademicTermSummary>): Map<Int, Int> =
        availableTerms
            .filter { it.termType == AcademicTermType.PROMOTION && it.year != null }
            .groupBy { requireNotNull(it.year) }
            .mapValues { (_, terms) -> terms.minOf { it.fromDate }.monthValue }
            .toSortedMap()

    /**
     * 逐学年判定软提示；返回"被提示的学年 → 判定明细"。
     *
     * 比较对象是**按 `year` 升序相邻**的两个学年（不是"日历上差 1 年"）：
     * `yearWarning` 是启发式，缺了中间学年时按现有数据的相邻关系比较才有意义。
     */
    fun warnings(availableTerms: Collection<AcademicTermSummary>): Map<Int, AcademicTermYearWarning> {
        val startMonths = yearStartMonths(availableTerms)
        val years = startMonths.keys.toList()
        val result = mutableMapOf<Int, AcademicTermYearWarning>()
        for (index in 0 until years.size - 1) {
            val year = years[index]
            val neighborYear = years[index + 1]
            val startMonth = startMonths.getValue(year)
            val neighborStartMonth = startMonths.getValue(neighborYear)
            if (abs(startMonth - neighborStartMonth) < MIN_START_MONTH_GAP) {
                continue
            }
            result.putIfAbsent(
                year,
                AcademicTermYearWarning(year, startMonth, neighborYear, neighborStartMonth),
            )
            result.putIfAbsent(
                neighborYear,
                AcademicTermYearWarning(neighborYear, neighborStartMonth, year, startMonth),
            )
        }
        return result
    }

    /** 提示文案；[suggestedYear] = 该学期自己的推定值（`null` 时不带这句）。 */
    fun warningText(warning: AcademicTermYearWarning, suggestedYear: Int?): String {
        val base = "本学年起始月为 ${warning.startMonth} 月，与相邻学年 ${warning.neighborYear}" +
            "（${warning.neighborStartMonth} 月）不一致，请确认 year 是否填错"
        return if (suggestedYear == null) base else "$base；系统推定为 $suggestedYear"
    }
}
