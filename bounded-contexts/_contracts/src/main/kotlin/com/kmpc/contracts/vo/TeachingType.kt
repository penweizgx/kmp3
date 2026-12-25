package com.kmpc.contracts.vo

/**
 * 班级任教类型共享枚举（`staffing` 与 `org-structure` 共用；落库 `t_employee_teaching.teaching_type` 存枚举名）。
 * 命名口径与派生角色 code 映射见 `docs/backend/design-notes/contracts.md` §4.8。
 */
enum class TeachingType(
    /** 中文展示名（错误文案与后台界面用）。 */
    val displayName: String,
    /**
     * 本类型派生的**角色 code**。
     *
     * 这三类角色是系统内置、**不落 `t_employee_role`**：它们由任教段在读时派生
     * （"通过加入班级获取，而不是通过角色授予获取"）。因此这个映射是
     * "任教事实 → 角色"的**唯一定义点**，别处不得再写字面量。
     */
    val roleCode: String,
) {
    /** 班主任老师。 */
    HEAD_TEACHER("班主任老师", "teacher-head"),

    /** 普通老师。 */
    TEACHER("普通老师", "teacher"),

    /** 生活老师。 */
    LIFE_TEACHER("生活老师", "teacher-life"),
    ;

    companion object {

        /** 全部派生角色 code（供"这些 code 属于派生角色"这类判定使用）。 */
        val ROLE_CODES: Set<String> = entries.map { it.roleCode }.toSet()

        /** 按派生角色 code 反查类型；不是派生角色则返回 null。 */
        fun byRoleCode(roleCode: String): TeachingType? =
            entries.firstOrNull { it.roleCode == roleCode }
    }
}
