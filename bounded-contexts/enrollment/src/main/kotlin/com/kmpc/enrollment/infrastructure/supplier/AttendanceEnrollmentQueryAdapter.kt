package com.kmpc.enrollment.infrastructure.supplier

import com.kmpc.contracts.security.CampusContext
import com.kmpc.contracts.port.AttendanceEnrollmentQueryPort
import com.kmpc.contracts.port.AttendancePrimaryMembership
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.vo.ClazzBrief
import com.kmpc.enrollment.domain.membership.MembershipEffectiveness
import com.kmpc.enrollment.domain.membership.MembershipType
import com.kmpc.enrollment.domain.membership.clazzNotAssignable
import com.kmpc.enrollment.domain.port.StudentRepository
import com.kmpc.enrollment.infrastructure.persistence.ClazzMembershipEntity
import com.kmpc.platform.persistence.tenant.TenantContext
import jakarta.persistence.EntityManager
import java.time.LocalDate
import org.springframework.transaction.annotation.Transactional

/** 在租户分表内查询归属，按组织端口提供的班级在读期截断。 */
@Transactional("tenantTransactionManager", readOnly = true)
open class AttendanceEnrollmentQueryAdapter(
    private val entityManager: EntityManager,
    private val students: StudentRepository,
    private val clazzes: ClazzQueryPort,
) : AttendanceEnrollmentQueryPort, com.kmpc.contracts.port.AttendanceEnrollmentWritePort {

    override fun lockStudent(studentId: Long): Boolean = students.lockForUpdate(studentId) != null

    override fun currentPrimaryMemberships(studentId: Long, from: LocalDate, to: LocalDate): List<AttendancePrimaryMembership> {
        requireWindow(from, to)
        val rows = readMemberships("studentId", studentId, from, to, true)
        if (rows.isEmpty()) return emptyList()
        val snapshots = clazzes.clazzBriefs(rows.map { it.clazzId }.distinct()).associateBy { it.clazzId }
        return project(rows, snapshots, from, to)
    }

    override fun primaryMembershipsForClazz(
        clazzId: Long,
        from: LocalDate,
        to: LocalDate,
    ): List<AttendancePrimaryMembership> {
        requireWindow(from, to)
        val clazz = clazzes.clazzBriefs(listOf(clazzId)).singleOrNull() ?: clazzNotAssignable(clazzId)
        val memberships = readMemberships("clazzId", clazzId, from, to)
        return project(memberships, mapOf(clazzId to clazz), from, to)
    }

    override fun primaryMembershipsForStudent(
        studentId: Long,
        from: LocalDate,
        to: LocalDate,
    ): List<AttendancePrimaryMembership> {
        requireWindow(from, to)
        val memberships = readMemberships("studentId", studentId, from, to)
        if (memberships.isEmpty()) return emptyList()
        val clazzesById = clazzes.clazzBriefs(memberships.map { it.clazzId }.distinct())
            .associateBy { it.clazzId }
        return project(memberships, clazzesById, from, to)
    }

    override fun studentExists(studentId: Long): Boolean {
        TenantContext.require()
        return students.findById(studentId) != null
    }

    private fun requireWindow(from: LocalDate, to: LocalDate) {
        TenantContext.require()
        require(from <= to) { "主班归属查询的开始日期不得晚于结束日期" }
    }

    private fun readMemberships(
        scopeField: String,
        scopeId: Long,
        from: LocalDate,
        to: LocalDate,
        current: Boolean = false,
    ): List<ClazzMembershipEntity> = entityManager.createQuery(
        "select m from ClazzMembershipEntity m" +
            " where m.$scopeField = :scopeId" +
            " and m.membershipType = :membershipType" +
            " and m.validFrom <= :to" +
            " and (m.validTo is null or m.validTo >= :from)" +
            " order by m.studentId asc, m.validFrom asc, m.id asc",
        ClazzMembershipEntity::class.java,
    )
        .setParameter("scopeId", scopeId)
        .setParameter("membershipType", MembershipType.PRIMARY)
        .setParameter("from", from)
        .setParameter("to", to)
        .apply { if (current) lockMode = jakarta.persistence.LockModeType.PESSIMISTIC_READ }
        .resultList.also { rows ->
            if (current) rows.forEach { entityManager.refresh(it, jakarta.persistence.LockModeType.PESSIMISTIC_READ) }
        }

    private fun project(
        memberships: List<ClazzMembershipEntity>,
        clazzesById: Map<Long, ClazzBrief>,
        from: LocalDate,
        to: LocalDate,
    ): List<AttendancePrimaryMembership> {
        val names = memberships.map { it.studentId }.distinct().chunked(500)
            .flatMap(students::findByIds)
            .associate { it.studentId to it.name }
        val result = memberships.mapNotNull { membership ->
            if (CampusContext.currentId() != null && membership.studentId !in names) return@mapNotNull null
            val clazz = checkNotNull(clazzesById[membership.clazzId]) {
                "主班归属引用的班级不可用：membershipId=${membership.id}, clazzId=${membership.clazzId}"
            }
            val clazzFrom = checkNotNull(clazz.effectiveFromDate) {
                "班级缺少在读起点：clazzId=${clazz.clazzId}"
            }
            check(clazz.endTermId == null || clazz.effectiveToDate != null) {
                "班级已设置结束学期但缺少在读终点：clazzId=${clazz.clazzId}"
            }
            val effectiveFrom = maxOf(from, membership.validFrom, clazzFrom)
            val effectiveEnd = MembershipEffectiveness.effectiveEndDate(membership.validTo, clazz.effectiveToDate)
            val effectiveTo = minOf(to, effectiveEnd ?: to)
            if (effectiveFrom > effectiveTo) return@mapNotNull null
            AttendancePrimaryMembership(
                membershipId = membership.id,
                studentId = membership.studentId,
                studentName = names[membership.studentId],
                clazzId = clazz.clazzId,
                campusId = clazz.campusId,
                membershipFrom = membership.validFrom,
                membershipTo = membership.validTo,
                effectiveFrom = effectiveFrom,
                effectiveTo = effectiveTo,
            )
        }
        for (history in result.groupBy { it.studentId }.values) {
            val ordered = history.sortedBy { it.effectiveFrom }
            for ((previous, next) in ordered.zipWithNext()) {
                check(previous.effectiveTo < next.effectiveFrom) {
                    "学生存在重叠的主班考勤区间：studentId=${next.studentId}, " +
                        "membershipIds=${previous.membershipId},${next.membershipId}"
                }
            }
        }
        return result
    }
}
