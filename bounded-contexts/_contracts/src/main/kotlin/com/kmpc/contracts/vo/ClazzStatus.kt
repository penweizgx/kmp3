package com.kmpc.contracts.vo

/**
 * 班级生命周期状态（org-structure 聚合不变量，V4）。
 *
 * **只有两态、且状态里不含时间语义**——这是 V4 的关键简化：
 *
 * - "招生中 / 在读 / 已结课"这类**时间口径**是**派生**的（读侧按 `asOfDate` 与所选学期算出的
 *   `timeStatus`），不是聚合状态。原因：它随"今天是哪天"改变，而聚合状态只在命令发生时改变；
 *   把随日历变化的东西写进聚合，就必须有定时任务去改它，于是"谁来改、跨租户怎么改"全成了问题。
 * - 结班是**终态**，但可由 `reopen` 命令更正（误结班）⇒ 状态可逆，逆转换是显式命令，
 *   且同样的守卫（是否有在读成员等）会重新跑一遍。
 *
 * 消费方（staffing/enrollment/attendance）的前置校验只有一句话："已结班不得再绑人"
 * ⇒ 用 [ClazzBrief.isClosed]，不要去判断"时间上是否结束"。
 */
enum class ClazzStatus {
    /** 可招生 / 在读：可以绑学生、绑任教。 */
    ACTIVE,

    /** 已结班：不得再绑学生与任教；能结班才有资格重开（`org:clazz:close`）。 */
    CLOSED
    ;

    val isClosed: Boolean get() = this == CLOSED

    companion object {
        /** 按存值解析；未知值返回 `null`。 */
        fun of(value: String?): ClazzStatus? =
            entries.firstOrNull { it.name.equals(value?.trim(), ignoreCase = true) }
    }
}
