package com.kmpc.enrollment.application.query

import com.kmpc.contracts.security.CampusContext
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.vo.ClazzBrief
import com.kmpc.enrollment.domain.membership.MembershipEffectiveness
import com.kmpc.enrollment.domain.port.ClazzMembershipRepository
import java.time.LocalDate
import org.slf4j.LoggerFactory

/*
 * "学生在某时点的当前主班"投影的**唯一实现**。
 *
 * 端点 47（学生列表）与端点 61（按电话反查家长）都要这一列，且契约要求两处**逐字同口径**
 * （计划 §6.3：0 条 = 未分班、1 条 = 取之、>1 条 = `null` + warn）。因此把这段派生从
 * `StudentQueryService` 的私有方法提出来共用，而不是复制一份——复制出来的第二份一旦与
 * 第一份在"班级快照缺失怎么办"这类边界上分叉，两个页面就会对同一份数据给出不同答案，
 * 而这是**没有测试会发现的**（两边各自看都自洽）。
 *
 * 它是 `application` 层的**内部协作对象**（`internal`），不是端口：
 * 派生规则仍来自领域（`MembershipEffectiveness`），跨上下文事实仍走 `ClazzQueryPort`
 * （**不直读 `t_clazz*`**，Q13 的守卫钉住这一点）。
 */

/** 列表里的"当前主班"：id 必有（事实），展示名可能给不出来（装饰）。 */
internal data class PrimaryClazz(val clazzId: Long, val displayName: String?)

/**
 * 一批学生在 [LocalDate] 当天的"当前主班"。**没有**条目的学生 = 未分班。
 *
 * @param memberships 归属仓储（批量取当天有效的 `PRIMARY` 归属）
 * @param clazzes 班级快照端口（跨上下文，提供 `effectiveToDate` 与展示名）
 */
internal class PrimaryClazzProjection(
    private val memberships: ClazzMembershipRepository,
    private val clazzes: ClazzQueryPort,
) {

    /**
     * 返回值里的 `displayName` 允许为 `null`（班级侧的派生可能给不出展示名，例如该班
     * 静态年级为空且解释学期解析不到），此时 `clazzId` **照常返回**：id 是事实，
     * 展示名是装饰，为了装饰而丢掉事实是本末倒置（名册的 `studentName` 可空同一取舍）。
     */
    fun of(studentIds: Collection<Long>, asOfDate: LocalDate): Map<Long, PrimaryClazz> =
        effectiveByStudent(studentIds, asOfDate).active.mapNotNull { (id, rows) ->
            rows.singleOrNull()?.let { id to it }
        }.toMap()

    fun assignedOrUnknown(studentIds: Collection<Long>, asOfDate: LocalDate): Set<Long> {
        val result = effectiveByStudent(studentIds, asOfDate)
        return result.active.keys + result.unknown
    }

    private data class Candidates(val active: Map<Long, List<PrimaryClazz>>, val unknown: Set<Long>)

    private fun effectiveByStudent(studentIds: Collection<Long>, asOfDate: LocalDate): Candidates {
        if (studentIds.isEmpty()) return Candidates(emptyMap(), emptySet())
        val effective = memberships.findEffectivePrimaryByStudentIds(studentIds.toSet(), asOfDate)
        if (effective.isEmpty()) return Candidates(emptyMap(), emptySet())
        val campus = CampusContext.currentId()
        val briefs = clazzes.clazzBriefs(effective.map { it.clazzId }.toSet())
            .filter { campus == null || it.campusId == campus }
            .associateBy { it.clazzId }
        val unknown = mutableSetOf<Long>()
        val active = buildMap {
            for ((studentId, rows) in effective.groupBy { it.studentId }) {
                val usable = rows.filter { row -> briefs[row.clazzId] != null }
                val stillActive = usable.filter { row ->
                    val brief = briefs.getValue(row.clazzId)
                    MembershipEffectiveness.isActive(
                        validFrom = row.validFrom,
                        validTo = row.validTo,
                        clazzEffectiveTo = brief.effectiveToDate,
                        asOfDate = asOfDate,
                    )
                }
                val missing = rows.size - usable.size
                if (missing > 0) {
                    unknown += studentId
                    log.warn(
                        "主班投影拿不到班级快照：studentId={}、asOfDate={}、缺失的 clazzIds={}",
                        studentId,
                        asOfDate,
                        rows.filter { briefs[it.clazzId] == null }.map { it.clazzId },
                    )
                }
                if (usable.any { row ->
                        val brief = briefs.getValue(row.clazzId)
                        brief.endTermId != null && brief.effectiveToDate == null
                    }) unknown += studentId
                if (stillActive.size > 1) {
                    log.warn(
                        "学生在 {} 有 {} 条有效主班归属：studentId={}、membershipIds={}",
                        asOfDate,
                        stillActive.size,
                        studentId,
                        stillActive.map { it.membershipId },
                    )
                }
                if (stillActive.isNotEmpty()) {
                    put(studentId, stillActive.map { row ->
                        PrimaryClazz(row.clazzId, briefs.getValue(row.clazzId).displayNameOrNull())
                    })
                }
            }
        }
        return Candidates(active, unknown)
    }

    private fun ClazzBrief.displayNameOrNull(): String? = displayName.takeIf { it.isNotBlank() }

    private companion object {
        private val log = LoggerFactory.getLogger(PrimaryClazzProjection::class.java)
    }
}
