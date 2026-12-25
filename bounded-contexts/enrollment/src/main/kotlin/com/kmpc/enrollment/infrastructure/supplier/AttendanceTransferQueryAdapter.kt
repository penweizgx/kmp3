package com.kmpc.enrollment.infrastructure.supplier

import com.kmpc.contracts.port.AttendanceTransfer
import com.kmpc.contracts.port.AttendanceTransferQueryPort
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.enrollment.domain.membership.MembershipType
import com.kmpc.enrollment.infrastructure.persistence.ClazzMembershipEntity
import com.kmpc.platform.persistence.tenant.TenantContext
import jakarta.persistence.EntityManager
import java.time.LocalDate
import org.springframework.transaction.annotation.Transactional

@Transactional("tenantTransactionManager", readOnly = true)
open class AttendanceTransferQueryAdapter(
    private val entityManager: EntityManager,
    private val clazzes: ClazzQueryPort,
) : AttendanceTransferQueryPort {
    override fun transfersForStudent(studentId: Long, from: LocalDate, to: LocalDate): List<AttendanceTransfer> {
        TenantContext.require()
        require(from <= to)
        val candidates = entityManager.createQuery(
            "select m from ClazzMembershipEntity m where m.studentId = :student" +
                " and m.membershipType = :primary" +
                " and m.validFrom between :from and :to order by m.validFrom, m.id",
            ClazzMembershipEntity::class.java,
        ).setParameter("student", studentId).setParameter("primary", MembershipType.PRIMARY)
            .setParameter("from", from).setParameter("to", to).resultList
        val missing = candidates.filter { it.transferredFromMembershipId == null }
        if (missing.isNotEmpty()) {
            val commandIds = missing.mapNotNull { row -> runCatching { java.util.UUID.fromString(row.sourceCommandId) }.getOrNull() }
            if (commandIds.isNotEmpty()) {
                val commands = entityManager.createQuery(
                    "select c from EnrollmentCommandEntity c where c.commandId in :ids and c.commandName = :name and c.commandStatus = 'COMPLETED'",
                    com.kmpc.enrollment.infrastructure.persistence.EnrollmentCommandEntity::class.java,
                ).setParameter("ids", commandIds).setParameter("name", "EC3_TRANSFER_STUDENT").resultList
                val legacy = missing.filter { row -> commands.any { it.commandId.toString() == row.sourceCommandId && it.aggregateId == row.id.toString() } }
                if (legacy.isNotEmpty()) throw com.kmpc.contracts.response.BizException(
                    com.kmpc.contracts.response.ErrorCode.ATTENDANCE_SOURCE_UNAVAILABLE,
                    data = mapOf("reasonCode" to "LEGACY_TRANSFER_PROVENANCE_MISSING", "studentId" to studentId, "membershipIds" to legacy.map { it.id }),
                )
            }
        }
        val targets = candidates.filter { it.transferredFromMembershipId != null }
        if (targets.isEmpty()) return emptyList()
        val sourceIds = targets.map { requireNotNull(it.transferredFromMembershipId) }.distinct()
        val sources = entityManager.createQuery(
            "select m from ClazzMembershipEntity m where m.id in :ids", ClazzMembershipEntity::class.java,
        ).setParameter("ids", sourceIds).resultList.associateBy { it.id }
        val campuses = clazzes.clazzBriefs((targets.map { it.clazzId } + sources.values.map { it.clazzId }).distinct())
            .associate { it.clazzId to it.campusId }
        return targets.mapNotNull { target ->
            val source = checkNotNull(sources[target.transferredFromMembershipId]) { "调班来源归属缺失" }
            check(source.studentId == studentId && target.studentId == studentId) { "调班来源学生不一致" }
            check(source.membershipType == target.membershipType) { "调班来源类型不一致" }
            check(source.clazzId != target.clazzId && source.validFrom <= target.validFrom &&
                source.validTo == target.validFrom.minusDays(1)) { "调班来源日期或班级不一致" }
            if (target.membershipType != MembershipType.PRIMARY) return@mapNotNull null
            val sourceCampus = checkNotNull(campuses[source.clazzId]) { "调班来源班级缺失" }
            val targetCampus = checkNotNull(campuses[target.clazzId]) { "调班目标班级缺失" }
            if (sourceCampus != targetCampus) return@mapNotNull null
            AttendanceTransfer(studentId, targetCampus, source.id, target.id, source.clazzId, target.clazzId, target.validFrom)
        }
    }
}
