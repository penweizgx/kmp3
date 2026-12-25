package com.kmpc.contracts.vo

/**
 * 班级在某时间上下文下的年级与展示名派生快照（供应侧统一按 `ClazzGradePolicy` 计算）。
 * 逐班行级解析 [resolvedTermId]、自由型锚点换算与越界提示规则见 `docs/backend/design-notes/contracts.md` §4.2。
 */
data class ClazzTermDerivation(
    val clazzId: Long,
    val resolvedTermId: Long,
    val derivedGrade: String?,
    val derivedDisplayName: String,
    val graduationWarning: Boolean,
    val graduationWarningText: String?,
)
