package com.kmpc.enrollment.application.query

import com.kmpc.contracts.vo.ClazzType
import com.kmpc.enrollment.domain.membership.MembershipEffectiveStatus
import com.kmpc.enrollment.domain.membership.MembershipType
import java.time.LocalDate

/*
 * 学生班级历史（端点 54 / RM4）的读侧形状。
 *
 * 与 `ClazzRosterView.kt` 同一取舍：视图类型住在应用层，API 层只做"协议 ↔ 查询"的翻译。
 * 契约见 `docs/API.md` §3.10 端点 54；字段口径见 `query-readmodels.md` §6。
 */

/**
 * 学生班级历史的一行（单一有效时间轴上的归属事实，调班为两行）。
 * 年级派生由 org 侧 `ClazzGradePolicy` 计算；[effectiveStatus] 的 `ENDED` 为读侧派生，不代表已收口。
 * 详述见 `docs/backend/design-notes/enrollment.md` §3.3。
 */
data class StudentClazzHistoryItem(
    val membershipId: Long,
    val clazzId: Long,
    val clazzName: String,
    val campusId: Long,
    val clazzType: ClazzType,
    val membershipType: MembershipType,
    val validFrom: LocalDate,
    val validTo: LocalDate?,
    val gradeOverride: String?,
    val derivedGrade: String?,
    val derivedDisplayName: String,
    val resolvedTermId: Long,
    val effectiveStatus: MembershipEffectiveStatus,
    val sourceCommandId: String,
    val graduationWarning: Boolean,
    val graduationWarningText: String?,
)

/**
 * 学生班级历史的完整载荷。
 *
 * ## 根级 [resolvedTermId] 是"本次查询的解释学期"，可空
 *
 * 规则（2026-10-10 S5c 定稿）：显式传 `termId` ⇒ 就是它；否则取**首条关系**（`validFrom`
 * 最早的那一行）所属班级的解析结果；`items` 为空 ⇒ `null`（没有班级就没有"解释学期"这一说，
 * 编一个出来只会误导前端）。行级 `StudentClazzHistoryItem.resolvedTermId` **优先**。
 *
 * ## [asOfDate] 是实际使用的时点
 *
 * 未传 = 业务今天，必须回显：前端要能回答"这份历史是站在哪一天看的"。
 */
data class StudentClazzHistoryView(
    val studentId: Long,
    val studentName: String,
    val asOfDate: LocalDate,
    val resolvedTermId: Long?,
    val items: List<StudentClazzHistoryItem>,
)
