package com.kmpc.enrollment.application.query

import com.kmpc.contracts.security.CampusContext
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.vo.ClazzBrief
import com.kmpc.contracts.vo.ClazzTermSpan
import com.kmpc.enrollment.domain.membership.ClazzMembership
import com.kmpc.enrollment.domain.membership.MembershipEffectiveness
import com.kmpc.enrollment.domain.membership.MembershipType
import com.kmpc.enrollment.domain.membership.clazzNotFound
import com.kmpc.enrollment.domain.port.BusinessClock
import com.kmpc.enrollment.domain.port.ClazzMembershipRepository
import com.kmpc.enrollment.domain.port.StudentRepository
import com.kmpc.enrollment.domain.student.studentNotFound
import java.time.LocalDate

/**
 * 学生就读轨迹查询服务（端点 62 / RM10）：将归属沿升级型学期轴展开，常数次批量查询（`clazzBriefs` / `clazzTermSpans`）。
 * 逐段取学期、归属、班级在读期三者交集（`validTo` 为空收至 `asOfDate`），无覆盖行置于末尾。
 * 详述见 `docs/backend/design-notes/enrollment.md` §3.4。
 */
open class StudentStudyTimelineQueryService(
    private val memberships: ClazzMembershipRepository,
    private val students: StudentRepository,
    private val clazzes: ClazzQueryPort,
    private val businessClock: BusinessClock,
) {

    /**
     * @param studentId 目标学生（不存在 ⇒ `50001`；**已离校 `LEFT` 的照样要查得到**，本类不参与守卫）
     * @param from 只保留 `validFrom >= from` 的**归属**（R5：过滤的是事实，不是段）
     * @param to 只保留 `validFrom <= to` 的**归属**
     * @param membershipType 只保留该类型的归属
     * @param asOfDate 站在哪一天看；`null` = 业务今天，**响应必须回显**
     */
    open fun timeline(
        studentId: Long,
        from: LocalDate?,
        to: LocalDate?,
        membershipType: MembershipType?,
        asOfDate: LocalDate?,
    ): StudentStudyTimelineView {
        val student = students.findById(studentId) ?: studentNotFound(studentId)
        val askedOn = asOfDate ?: businessClock.today()

        val rows = memberships.findHistory(studentId, from, to, membershipType)
        if (rows.isEmpty()) {
            return StudentStudyTimelineView(studentId, student.name, student.status, askedOn, 0, emptyList())
        }

        val clazzIds = rows.map { it.clazzId }.distinct()
        val campus = CampusContext.currentId()
        val briefs = clazzes.clazzBriefs(clazzIds)
            .filter { campus == null || it.campusId == campus }
            .associateBy { it.clazzId }
        // 逐行的上下界先各自算出来（要按"该行自己的班级在读期"收紧，不能全表共用一个），
        // 再取整体的最早下界 / 最晚上界，一次批量问供应方要段。
        val bounds = rows.associate { row ->
            val clazz = briefs[row.clazzId] ?: clazzNotFound(row.clazzId)
            row.membershipId to RowBound(lowerOf(row, clazz), upperOf(row, clazz, askedOn))
        }
        val windowFrom = bounds.values.minOf { it.lower }
        val windowTo = bounds.values.maxOf { it.upper ?: askedOn }
        val spansByClazz = clazzes.clazzTermSpans(clazzIds, windowFrom, windowTo).groupBy { it.clazzId }

        val covered = mutableListOf<StudentStudyTimelineItem>()
        val uncovered = mutableListOf<StudentStudyTimelineItem>()
        for (row in rows) {
            val clazz = briefs[row.clazzId] ?: clazzNotFound(row.clazzId)
            val bound = checkNotNull(bounds[row.membershipId])
            var segments = 0
            for (span in spansByClazz[row.clazzId].orEmpty()) {
                val segmentFrom = maxOf(span.termFromDate, bound.lower)
                val segmentTo = minOf(span.termToDate, bound.upper ?: askedOn)
                // R3：反向段丢弃；零长度（一天）保留。
                if (segmentTo.isBefore(segmentFrom)) continue
                segments += 1
                covered += spanItem(row, span, segmentFrom, segmentTo, askedOn)
            }
            // §3.4：整条归属落在学期轴之外（暑期入班、轴外过渡期）⇒ 保留一行标 noTermCoverage，
            // 事实不能因为"没有学期解释"就凭空消失。区间本身为空（脏数据）时不输出。
            if (segments == 0 && !bound.upperIsBeforeLower()) {
                uncovered += noTermItem(row, clazz, bound, askedOn)
            }
        }

        val items = covered.sortedWith(SPAN_ITEM_ORDER) + uncovered
        return StudentStudyTimelineView(studentId, student.name, student.status, askedOn, items.size, items)
    }

    /** 该行的下界：`max(validFrom, 班级在读期起点)`；班级在读期起点缺失（数据异常）时退回 `validFrom`。 */
    private fun lowerOf(row: ClazzMembership, clazz: ClazzBrief): LocalDate {
        val effectiveFrom = clazz.effectiveFromDate
        return if (effectiveFrom == null || effectiveFrom.isBefore(row.validFrom)) row.validFrom else effectiveFrom
    }

    /**
     * 该行的上界：`min(validTo ?: asOfDate, 班级在读期终点)`；`null` = **无上界**
     * （`validTo` 为空且班级未定结束学期）。这里刻意不收敛到 `askedOn`：
     * "开放归属不铺未来学期"已经在 `validTo ?: asOfDate` 那一侧表达了，班级那一侧的
     * `null` 必须保持 `null`（R8 禁哨兵），否则收口候选集与轨迹会得出两种说法。
     */
    private fun upperOf(row: ClazzMembership, clazz: ClazzBrief, askedOn: LocalDate): LocalDate? {
        val membershipTo = row.validTo ?: askedOn
        val clazzTo = clazz.effectiveToDate ?: return membershipTo
        return if (clazzTo.isBefore(membershipTo)) clazzTo else membershipTo
    }

    private fun spanItem(
        row: ClazzMembership,
        span: ClazzTermSpan,
        segmentFrom: LocalDate,
        segmentTo: LocalDate,
        askedOn: LocalDate,
    ): StudentStudyTimelineItem = StudentStudyTimelineItem(
        termId = span.termId,
        termName = span.termName,
        year = span.year,
        ordinalInYear = span.ordinalInYear,
        termFromDate = span.termFromDate,
        termToDate = span.termToDate,
        membershipId = row.membershipId,
        clazzId = span.clazzId,
        clazzName = span.clazzName,
        campusId = span.campusId,
        campusName = span.campusName,
        clazzType = span.clazzType,
        membershipType = row.membershipType,
        validFrom = row.validFrom,
        validTo = row.validTo,
        segmentFrom = segmentFrom,
        segmentTo = segmentTo,
        derivedGradeLevel = span.derivedGradeLevel,
        derivedGrade = span.derivedGrade,
        derivedDisplayName = span.derivedDisplayName,
        graduationWarning = span.graduationWarning,
        graduationWarningText = span.graduationWarningText,
        effectiveStatus = MembershipEffectiveness.effectiveStatus(
            validFrom = row.validFrom,
            validTo = row.validTo,
            clazzEffectiveTo = span.effectiveToDate,
            asOfDate = askedOn,
        ),
        gradeOverride = row.gradeOverride,
        sourceCommandId = row.sourceCommandId,
        noTermCoverage = false,
    )

    private fun noTermItem(
        row: ClazzMembership,
        clazz: ClazzBrief,
        bound: RowBound,
        askedOn: LocalDate,
    ): StudentStudyTimelineItem = StudentStudyTimelineItem(
        termId = null,
        termName = null,
        year = null,
        ordinalInYear = null,
        termFromDate = null,
        termToDate = null,
        membershipId = row.membershipId,
        clazzId = clazz.clazzId,
        clazzName = clazz.name,
        campusId = clazz.campusId,
        // 校区名只有学期展开的供应侧（`ClazzTermSpan`）带；这条行没有学期，就不为它单独回查校区
        // （那会是一次"每行一次"的查询，违背 §3.3 的常数加载口径）。
        campusName = null,
        clazzType = clazz.clazzType,
        membershipType = row.membershipType,
        validFrom = row.validFrom,
        validTo = row.validTo,
        segmentFrom = bound.lower,
        segmentTo = bound.upper ?: bound.lower,
        derivedGradeLevel = null,
        derivedGrade = null,
        // 没有解释学期就没有年级：展示名回退班级名本身（与越界行的口径一致，R6）。
        derivedDisplayName = clazz.name,
        graduationWarning = false,
        graduationWarningText = null,
        effectiveStatus = MembershipEffectiveness.effectiveStatus(
            validFrom = row.validFrom,
            validTo = row.validTo,
            clazzEffectiveTo = clazz.effectiveToDate,
            asOfDate = askedOn,
        ),
        gradeOverride = row.gradeOverride,
        sourceCommandId = row.sourceCommandId,
        noTermCoverage = true,
    )

    /** 一条归属在本类里的有效区间（已按班级在读期与 `asOfDate` 收紧）。 */
    private data class RowBound(val lower: LocalDate, val upper: LocalDate?) {
        /** 上界缺失（无上界）视为"不早于下界"。 */
        fun upperIsBeforeLower(): Boolean = upper != null && upper.isBefore(lower)
    }

    private companion object {

        /** 轨迹行序（R9）：学年 → 学年内序号 → 学期号 → 归属 `validFrom` → 归属号；学年缺失的排最后。 */
        val SPAN_ITEM_ORDER: Comparator<StudentStudyTimelineItem> =
            compareBy<StudentStudyTimelineItem> { it.year ?: Int.MAX_VALUE }
                .thenBy { it.ordinalInYear ?: Int.MAX_VALUE }
                .thenBy { it.termId ?: Long.MAX_VALUE }
                .thenBy { it.validFrom }
                .thenBy { it.membershipId }
    }
}
