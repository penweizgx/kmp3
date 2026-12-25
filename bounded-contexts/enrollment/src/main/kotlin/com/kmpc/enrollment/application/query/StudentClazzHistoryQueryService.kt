package com.kmpc.enrollment.application.query

import com.kmpc.contracts.security.CampusContext
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.enrollment.domain.membership.MembershipEffectiveness
import com.kmpc.enrollment.domain.membership.MembershipType
import com.kmpc.enrollment.domain.membership.clazzNotFound
import com.kmpc.enrollment.domain.port.BusinessClock
import com.kmpc.enrollment.domain.port.ClazzMembershipRepository
import com.kmpc.enrollment.domain.port.StudentRepository
import com.kmpc.enrollment.domain.student.studentNotFound
import java.time.LocalDate

/**
 * 学生班级历史查询服务（端点 54 / RM4）：只读无学籍状态守卫，经 [ClazzQueryPort.clazzTermDerivations] 取 org 侧年级派生。
 * 行级 `resolvedTermId` 逐班解析，根级取首条关系解析结果（空列表为 `null`）；排序由仓储保证。
 * 详述见 `docs/backend/design-notes/enrollment.md` §3.3。
 */
open class StudentClazzHistoryQueryService(
    private val memberships: ClazzMembershipRepository,
    private val students: StudentRepository,
    private val clazzes: ClazzQueryPort,
    private val businessClock: BusinessClock,
) {

    /**
     * 取学生班级历史。
     *
     * @param studentId 目标学生（必填；不存在 ⇒ `50001`）
     * @param from 只保留 `validFrom >= from` 的行（含）
     * @param to 只保留 `validFrom <= to` 的行（含）
     * @param membershipType 只保留该类型的行
     * @param termId 显式解释学期；不存在 ⇒ `20004`（由供应方抛出，本类不吞）
     * @param asOfDate 业务时点；`null` = 业务今天
     */
    open fun history(
        studentId: Long,
        from: LocalDate?,
        to: LocalDate?,
        membershipType: MembershipType?,
        termId: Long?,
        asOfDate: LocalDate?,
    ): StudentClazzHistoryView {
        val student = students.findById(studentId) ?: studentNotFound(studentId)
        val askedOn = asOfDate ?: businessClock.today()

        val rows = memberships.findHistory(studentId, from, to, membershipType)

        // 一次批量取班级事实（在读期 + 班名 + 校区 + 类型），不逐行取。
        val clazzIds = rows.map { it.clazzId }.distinct()
        val campus = CampusContext.currentId()
        val briefs = clazzes.clazzBriefs(clazzIds)
            .filter { campus == null || it.campusId == campus }
            .associateBy { it.clazzId }
        val derivations = clazzes.clazzTermDerivations(clazzIds, termId, askedOn).associateBy { it.clazzId }

        val items = rows.map { row ->
            val clazz = briefs[row.clazzId] ?: clazzNotFound(row.clazzId)
            val derivation = derivations[row.clazzId] ?: clazzNotFound(row.clazzId)
            StudentClazzHistoryItem(
                membershipId = row.membershipId,
                clazzId = row.clazzId,
                clazzName = clazz.name,
                campusId = clazz.campusId,
                clazzType = clazz.clazzType,
                membershipType = row.membershipType,
                validFrom = row.validFrom,
                validTo = row.validTo,
                gradeOverride = row.gradeOverride,
                derivedGrade = derivation.derivedGrade,
                derivedDisplayName = derivation.derivedDisplayName,
                resolvedTermId = derivation.resolvedTermId,
                effectiveStatus = MembershipEffectiveness.effectiveStatus(
                    validFrom = row.validFrom,
                    validTo = row.validTo,
                    clazzEffectiveTo = clazz.effectiveToDate,
                    asOfDate = askedOn,
                ),
                sourceCommandId = row.sourceCommandId,
                graduationWarning = derivation.graduationWarning,
                graduationWarningText = derivation.graduationWarningText,
            )
        }

        return StudentClazzHistoryView(
            studentId = studentId,
            studentName = student.name,
            asOfDate = askedOn,
            // 首条关系所属班级的解释结果（见类 KDoc）；没有关系就没有解释学期。
            resolvedTermId = rows.firstOrNull()?.let { derivations[it.clazzId] }?.resolvedTermId,
            items = items,
        )
    }
}
