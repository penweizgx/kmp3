package com.kmpc.enrollment.application.query

import com.kmpc.contracts.vo.ClazzType
import com.kmpc.enrollment.domain.membership.MembershipEffectiveStatus
import com.kmpc.enrollment.domain.membership.MembershipType
import com.kmpc.enrollment.domain.student.StudentStatus
import java.time.LocalDate

/*
 * 学生就读轨迹（端点 62 / RM10）的读侧形状。
 *
 * 与 `StudentClazzHistoryView.kt`（RM4 / 端点 54）同一取舍：视图类型住在应用层，API 层只做
 * "协议 ↔ 查询"的翻译。契约见 `docs/API.md` §3.10 端点 62，设计与边界规则见
 * `docs/ddd-modeling-v4/enrollment/STUDY-TIMELINE-PLAN.md`。
 */

/**
 * 就读轨迹一行（归属 × 升级型学期），同时保留归属有效期 [validFrom]/[validTo] 与截断段 [segmentFrom]/[segmentTo]。
 * 年级三件套消费 org 侧 `ClazzTermSpan`；无学期覆盖时 [noTermCoverage] 为 `true` 并排在末尾。
 * 详述见 `docs/backend/design-notes/enrollment.md` §3.4。
 */
data class StudentStudyTimelineItem(
    val termId: Long?,
    val termName: String?,
    val year: Int?,
    val ordinalInYear: Int?,
    val termFromDate: LocalDate?,
    val termToDate: LocalDate?,
    val membershipId: Long,
    val clazzId: Long,
    val clazzName: String,
    val campusId: Long,
    val campusName: String?,
    val clazzType: ClazzType,
    val membershipType: MembershipType,
    val validFrom: LocalDate,
    val validTo: LocalDate?,
    val segmentFrom: LocalDate,
    val segmentTo: LocalDate,
    val derivedGradeLevel: String?,
    val derivedGrade: String?,
    val derivedDisplayName: String,
    val graduationWarning: Boolean,
    val graduationWarningText: String?,
    val effectiveStatus: MembershipEffectiveStatus,
    val gradeOverride: String?,
    val sourceCommandId: String,
    val noTermCoverage: Boolean,
)

/**
 * 就读轨迹的完整载荷。
 *
 * ## 不分页（与 53/54 同口径）
 *
 * 行数 = 该学生在校期间读过的 (班级 × 学期) 段数，受就读年数约束，不随租户规模增长；
 * 加一层分页壳只会让前端多写一套翻页逻辑。[total] 因此是 `Int`（本上下文自己的计数，
 * 不是分页总数），且恒等于 `items.size`。
 *
 * ## [asOfDate] 是实际使用的时点，必须回显
 *
 * 未传 = 业务今天。它**不参与** [StudentStudyTimelineItem.segmentFrom]/[segmentTo] 之外的过滤口径：
 * `from`/`to` 过滤的是归属的 `validFrom`（R5，与 54 逐字一致），而它决定"开放归属展开到哪一学期"
 * （R4）与 [StudentStudyTimelineItem.effectiveStatus]。
 */
data class StudentStudyTimelineView(
    val studentId: Long,
    val studentName: String,
    val studentStatus: StudentStatus,
    val asOfDate: LocalDate,
    val total: Int,
    val items: List<StudentStudyTimelineItem>,
)
