package com.kmpc.contracts.vo

import java.time.LocalDate

/**
 * 日历日类型（AD-7，见 org-structure/requirements.md「日历合成」）。
 *
 * 有效类型按优先级合成：**校区覆盖(scope=CAMPUS) > 全局模板(scope=GLOBAL) > 自然周末推断**。
 * 因此 [WORKING] 是"既无覆盖也无模板、且不是自然周末"的推断结果，
 * 而 [CAMPUS_HOLIDAY] 覆盖也可能落在自然工作日上——两类取值都可能覆盖任意自然日。
 */
enum class DayType {
    /** 自然工作日（无覆盖、无模板时的推断值）。 */
    WORKING,

    /** 全局模板：法定节假日（使该日不可考勤）。 */
    HOLIDAY,

    /** 全局模板：调休上班（使自然周末变为可考勤日）。 */
    ADJUSTED_WORKDAY,

    /** 校区覆盖：校区自定上课日。 */
    CAMPUS_WORKDAY,

    /** 校区覆盖：校区自定放假日。 */
    CAMPUS_HOLIDAY,
    ;

    /**
     * 该日类型是否属于「需考勤日」。
     *
     * 依据 attendance/requirements.md R3：需考勤日 = `WORKING ∪ CAMPUS_WORKDAY ∪ ADJUSTED_WORKDAY`；
     * 仅需考勤日可物化点名与办理，由服务端强制（日历经 OHS 端口提供）。
     */
    fun isAttendanceDay(): Boolean = this == WORKING || this == CAMPUS_WORKDAY || this == ADJUSTED_WORKDAY
}

/**
 * 日历合成结果的一行（OHS 读模型共享快照）。
 *
 * 对应 org-structure/query-readmodels.md 的月历视图：`(date, type, remark?)`。
 * 刻意用快照而不是返回 org 的读模型实体：跨上下文只共享**值**，不共享表结构（§2.2 契约）。
 */
data class CalendarDay(
    val date: LocalDate,
    val type: DayType,
    val remark: String? = null,
)
