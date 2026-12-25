package com.kmpc.contracts.vo

import java.time.LocalDate

/**
 * 时间上下文到解释学期的最小传值快照（V4 班级模型，仅含 `termId` / `fromDate` / `toDate`）。
 * 用途（名册回显与 `termId` 横截面定锚）及最小字段原则见 `docs/backend/design-notes/contracts.md` §4.3。
 */
data class ClazzTermRef(
    val termId: Long,
    val fromDate: LocalDate,
    val toDate: LocalDate,
)
