package com.kmpc.enrollment.application.query

import com.kmpc.contracts.security.CampusContext
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.enrollment.domain.membership.MembershipEffectiveness
import com.kmpc.enrollment.domain.membership.MembershipEffectiveStatus
import com.kmpc.enrollment.domain.membership.MembershipType
import com.kmpc.enrollment.domain.membership.academicTermNotFound
import com.kmpc.enrollment.domain.membership.clazzNotFound
import com.kmpc.enrollment.domain.port.BusinessClock
import com.kmpc.enrollment.domain.port.ClazzMembershipRepository
import com.kmpc.enrollment.domain.port.StudentRepository
import java.time.LocalDate

/**
 * 班级名册查询服务（端点 53 / RM5）：按明确的 `asOfDate` 或 `termId`（固定取学期末日）解析横截面，
 * 批量加载学生姓名并委托 `ClazzQueryPort.resolveClazzTerm` 与 [MembershipEffectiveness] 派生。
 * 详述见 `docs/backend/design-notes/enrollment.md` §3.2。
 */
open class ClazzRosterQueryService(
    private val memberships: ClazzMembershipRepository,
    private val students: StudentRepository,
    private val clazzes: ClazzQueryPort,
    private val businessClock: BusinessClock,
) {

    /**
     * 取名册。
     *
     * @param clazzId 目标班级（必填；不接受按班级名查——名册是"这个班的"，名字有歧义）
     * @param termId 显式学期 id；给出时横截面 = 该学期最后一天（H5）
     * @param asOfDate 业务时点；`null` = 业务今天。与 `termId` 同时给出时**以 `termId` 为准**
     *   （契约：两者"二选一"，同时给不报错，`termId` 语义更强——它指的是整段学期）
     */
    open fun roster(clazzId: Long, termId: Long?, asOfDate: LocalDate?): ClazzRosterView {
        val clazz = clazzes.clazzBriefs(listOf(clazzId)).firstOrNull() ?: clazzNotFound(clazzId)
        val askedOn = asOfDate ?: businessClock.today()
        CampusContext.currentId()?.let { if (clazz.campusId != it) clazzNotFound(clazzId) }
        val term = clazzes.resolveClazzTerm(clazzId, termId, askedOn) ?: run {
            // 班级刚刚确认存在，因此这里只剩一种业务解释：显式 termId 不存在。
            if (termId != null) academicTermNotFound(termId)
            // 没传 termId 却解析不出来 = 供应方违反端口契约（解析必须落到某个真实学期上）。
            error("班级存在时学期解析不应为 null：clazzId=$clazzId、asOfDate=$askedOn")
        }
        val crossSection = if (termId != null) term.toDate else askedOn

        val rows = memberships.findRoster(clazzId, crossSection)
        val names = students.findByIds(rows.map { it.studentId }).associate { it.studentId to it.name }

        val current = if (CampusContext.currentId() == null) rows else rows.filter { it.studentId in names }
        val items = current.map { row ->
            val effectiveStatus = MembershipEffectiveness.effectiveStatus(
                validFrom = row.validFrom,
                validTo = row.validTo,
                clazzEffectiveTo = clazz.effectiveToDate,
                asOfDate = crossSection,
            )
            ClazzRosterItem(
                membershipId = row.membershipId,
                studentId = row.studentId,
                // 学籍缺失 ⇒ 如实留空（见 ClazzRosterItem 的 KDoc），不隐藏这一行。
                studentName = names[row.studentId],
                clazzId = row.clazzId,
                membershipType = row.membershipType,
                validFrom = row.validFrom,
                validTo = row.validTo,
                gradeOverride = row.gradeOverride,
                effectiveEndDate = MembershipEffectiveness.effectiveEndDate(row.validTo, clazz.effectiveToDate),
                effectiveStatus = effectiveStatus,
            )
        }

        // 只数还"在读"的行；已到期的老关系留在明细里提醒收口，但不占人数。
        val active = items.filter { it.effectiveStatus == MembershipEffectiveStatus.ACTIVE }
        return ClazzRosterView(
            clazzId = clazzId,
            clazzName = clazz.name,
            asOfDate = crossSection,
            resolvedTermId = term.termId,
            primaryCount = active.count { it.membershipType == MembershipType.PRIMARY },
            auxiliaryCount = active.count { it.membershipType == MembershipType.AUXILIARY },
            items = items,
        )
    }
}
