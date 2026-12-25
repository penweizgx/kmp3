package com.kmpc.enrollment.domain.student

/**
 * 学生列表的**排序字段白名单**（端点 47 的 `sort` 参数）。
 *
 * [token] 是对外契约里的字段名（`docs/API.md` §3.10 端点 47），也是唯一允许出现在
 * 请求里的取值；它到 SQL 的翻译**只在仓储适配器里**用 `when` 穷举完成
 * （与 staffing 的 `columnOf` 同一纪律）⇒ 调用方字符串没有任何一条路径能变成 JPQL。
 *
 * 白名单而不是"把参数拼进 SQL"：字段名直接来自 URL，任何能通过它的字符串都会成为
 * 排序子句；白名单是唯一能让"非法输入 ⇒ 400"与"合法输入 ⇒ 确定行为"同时成立的写法。
 */
enum class StudentSortField(val token: String) {

    /** 学生 id（12 位内部编号，[StudentNumbering]）。 */
    ID("id"),

    /** 姓名。 */
    NAME("name"),

    /** 学籍状态。 */
    STATUS("status"),

    /** 出生日期。 */
    BIRTH_DATE("birthDate"),
}

/**
 * 一个排序键：白名单字段 + 方向。
 *
 * 方向用 `Boolean` 而不是字符串：`descending` 只有真假两种取值，
 * "方向写错"在类型上就不可能（字符串形态下 `DESC`/`desc`/`dESC` 都要各自防一遍）。
 */
data class StudentSortKey(val field: StudentSortField, val descending: Boolean = false)
