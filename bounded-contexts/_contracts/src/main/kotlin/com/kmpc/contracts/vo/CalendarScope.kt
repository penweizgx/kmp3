package com.kmpc.contracts.vo

/**
 * 日历实例范围（AD-7）。
 *
 * V1 用"魔法值 `schId=0` 表示全局"来区分全局模板与校区覆盖，并为此写了特判端口。
 * V2 把两者统一为**同一个 Calendar 聚合**，用 scope 列区分，消除魔法值与特判。
 */
enum class CalendarScope {
    /** 全局模板：按年整体替换（R6），仅平台运营执行。 */
    GLOBAL,

    /** 校区覆盖：仅接受 CAMPUS_WORKDAY / CAMPUS_HOLIDAY 两类（R5）。 */
    CAMPUS,
}
