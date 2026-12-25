package com.kmpc.enrollment.domain.membership

import java.time.LocalDate

/**
 * 归属**在读性**的读侧派生（纯函数，唯一实现）。
 *
 * ## 为什么要有一个单独的口径对象
 *
 * 同一条归属在"某一天算不算在读"上有三个输入：关系自己的 `[validFrom, validTo]`、
 * 班级的生效结束日（`endTermId.toDate`，为空 ⇒ 无上界）、以及"问的是哪一天"。
 * 这三个输入的组合出现在名册（端点 53）、学生历史（端点 54）和容量口径里，
 * 若各处各写一遍，最终会出现"名册说在读、人数说不在读"这种无法解释的差异。
 *
 * 设计口径（`query-readmodels.md` §2.4 / `enrollment/PLAN.md` 不变量 ⑦）：
 *
 * ```text
 * 有效(关系, d) = validFrom <= d && (validTo == null || d <= validTo) && d <= 班级生效结束日
 * ```
 *
 * 闭区间两端都含。`endTermId` 为空 ⇒ 这一项恒真（**不自动结束**：班级还没定结束学期，
 * 关系就不该被读侧判死）；`validTo` 为空 ⇒ 关系尚未闭合，只在班级侧到期时结束。
 *
 * ## 派生**不落库**（§2.5）
 *
 * 这些值每次查询即时算：物化它们就要处理"班级改了 `endTermId` 之后所有关系行的重算"，
 * 且任意 `asOfDate` 的查询根本没法物化。名册的规模受班级容量约束，算得起。
 */
object MembershipEffectiveness {

    /**
     * 有效结束日 = `min(validTo, 班级生效结束日)`；**两者都为空 ⇒ `null`**。
     *
     * `null` 的含义是"开放且未定结束"（§7 RM5：`effectiveEndDate` 的契约就是这样），
     * **不得**用 `9999-12-31` 之类哨兵填充：那会把它变成"已经定到很远以后"，
     * 前端据此显示"有效期至 9999 年"比空值更糟（C14 同族口径）。
     *
     * 单边为空时返回另一边：班级没定结束学期、但关系已被移出 ⇒ 结束日就是那个 `validTo`；
     * 反之关系还开着、班级已定结束学期 ⇒ 结束日就是班级结束日（"到期收口"的候选日）。
     *
     * @param validTo 关系自己的结束日；`null` = 尚未闭合
     * @param clazzEffectiveTo 班级生效结束日（结束学期最后一天）；`null` = 结束学期未定
     */
    fun effectiveEndDate(validTo: LocalDate?, clazzEffectiveTo: LocalDate?): LocalDate? = when {
        validTo == null -> clazzEffectiveTo
        clazzEffectiveTo == null -> validTo
        else -> minOf(validTo, clazzEffectiveTo)
    }

    /**
     * 该归属在 [asOfDate] 这一天是否**有效**（闭区间、含班级生效结束日）。
     *
     * 名册的明细行都是"区间覆盖 `asOfDate`"的，因此它们在这里只会因为**班级已到期**
     * 而从 `ACTIVE` 变成 `ENDED`——那正是期末名册要显示的状态：关系还开着
     * （`validTo == null`）但班级已经读完，提醒运维去跑收口。
     */
    fun isActive(
        validFrom: LocalDate,
        validTo: LocalDate?,
        clazzEffectiveTo: LocalDate?,
        asOfDate: LocalDate,
    ): Boolean {
        if (asOfDate.isBefore(validFrom)) return false
        val end = effectiveEndDate(validTo, clazzEffectiveTo) ?: return true
        return !asOfDate.isAfter(end)
    }

    /** [isActive] 的枚举形态（端点 53 / 54 的 `effectiveStatus`）。 */
    fun effectiveStatus(
        validFrom: LocalDate,
        validTo: LocalDate?,
        clazzEffectiveTo: LocalDate?,
        asOfDate: LocalDate,
    ): MembershipEffectiveStatus =
        if (isActive(validFrom, validTo, clazzEffectiveTo, asOfDate)) {
            MembershipEffectiveStatus.ACTIVE
        } else {
            MembershipEffectiveStatus.ENDED
        }
}

/**
 * 归属在某个时点下的展示状态（读侧派生，**不落库**）。
 *
 * 只有两态，且 `ENDED` **不代表已经收口**：它只说"按日期算，这一天已经不在读了"——
 * 关系行可能仍然 `validTo == null`（等待 EC6 收口）。把它当成"已闭合"会让运维以为
 * 收口任务已经跑过，从而漏掉真正的欠账。
 */
enum class MembershipEffectiveStatus {

    /** 该时点落在有效区间内（含班级生效结束日）。 */
    ACTIVE,

    /** 该时点落在有效区间外：尚未生效，或已被移出，或班级已到期。 */
    ENDED,
}
