package com.kmpc.contracts.vo

import java.time.LocalDate

/**
 * 班级在单个升级型学期下的区间与年级派生快照（供 enrollment 就读轨迹 RM10 / 端点 62 批量展开）。
 * 供应侧收口背景及字段空值语义见 `docs/backend/design-notes/contracts.md` §4.4。
 */
data class ClazzTermSpan(
    val clazzId: Long,
    val campusId: Long,
    val campusName: String?,
    val clazzName: String,
    val clazzType: ClazzType,
    val effectiveFromDate: LocalDate?,
    val effectiveToDate: LocalDate?,
    val termId: Long,
    val termName: String,
    val year: Int?,
    val ordinalInYear: Int?,
    val termFromDate: LocalDate,
    val termToDate: LocalDate,
    val derivedGradeLevel: String?,
    val derivedGrade: String?,
    val derivedDisplayName: String,
    val graduationWarning: Boolean,
    val graduationWarningText: String?,
)
