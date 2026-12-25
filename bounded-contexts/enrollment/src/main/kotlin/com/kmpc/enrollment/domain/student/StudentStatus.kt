package com.kmpc.enrollment.domain.student

/**
 * 学籍状态（Phase 3.1 的显式状态机）。
 *
 * ## 为什么只有两个值
 *
 * v4 设计（`docs/ddd-modeling-v4/clazz/domain-aggregates.md` §五）刻意**不引入**
 * `PLANNED`（预登记 / 待入学）、`GRADUATED`（毕业）与"复学"：
 *
 * - 招生未定 ⇒ 学籍还不存在（建档是入学事实，不是意图）；
 * - 毕业是**班级**的事实（班级 `CLOSED` + 学期结束），不是学籍的第三个状态；
 * - 复学＝重新建档（同名同生日会命中 `duplicateLeftHint`，由人决定是否复用）；
 * - "未分班"**不是**状态：它由"没有开放归属"这一事实表达（§六：归属与学籍是两个聚合）。
 *
 * 于是唯一迁移是 [ACTIVE] --离校（EC5）--> [LEFT]，[LEFT] 是**终态**：
 * 不得入班、不得调班，离校时关闭全部开放归属；但**仍允许档案更正**（EC7，
 * 2026-10-10 裁决把「LEFT 冻结一切」收窄为「冻结归属与状态迁移」）。
 */
enum class StudentStatus {

    /** 在读（含"尚未分班"：那是"没有开放归属"，不是状态）。 */
    ACTIVE,

    /** 已离校（终态）。 */
    LEFT,
    ;

    /** 是否已离校（终态）。 */
    val isLeft: Boolean get() = this == LEFT
}
