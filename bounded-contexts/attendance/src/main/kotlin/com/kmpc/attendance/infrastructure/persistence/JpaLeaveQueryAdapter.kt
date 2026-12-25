package com.kmpc.attendance.infrastructure.persistence

import com.kmpc.attendance.application.leave.*
import com.kmpc.attendance.domain.leave.LeaveApplicationStatus
import com.kmpc.attendance.domain.leave.EffectiveLeaveStatus
import com.kmpc.attendance.domain.leave.LeaveType
import jakarta.persistence.EntityManager
import java.time.LocalDate

/** 请假查询端口的 JPA 实现：只读，显式租户与校区条件，计数与分页同一 where。 */
class JpaLeaveQueryAdapter(private val entityManager: EntityManager) : LeaveQueryPort {

    override fun applications(
        filter: LeaveQueryFilter,
        status: LeaveApplicationStatus?,
    ): Pair<List<LeaveApplicationRow>, Long> {
        val bindings = mutableListOf<Pair<String, Any>>()
        val where = StringBuilder(" where a.tenantId = :tenant and a.campusId = :campus")
        bindings += "tenant" to filter.tenantId
        bindings += "campus" to filter.campusId
        filter.studentId?.let { where.append(" and a.studentId = :student"); bindings += "student" to it }
        status?.let { where.append(" and a.status = :status"); bindings += "status" to it }
        filter.from?.let { where.append(" and a.toDate >= :from"); bindings += "from" to it }
        filter.to?.let { where.append(" and a.fromDate <= :to"); bindings += "to" to it }
        val total = bindings.fold(
            entityManager.createQuery("select count(a) from LeaveApplicationEntity a$where", Long::class.java),
        ) { q, (n, v) -> q.setParameter(n, v) }.singleResult
        val rows = bindings.fold(
            entityManager.createQuery("select a from LeaveApplicationEntity a$where order by a.fromDate desc, a.id desc", LeaveApplicationEntity::class.java),
        ) { q, (n, v) -> q.setParameter(n, v) }.setFirstResult((filter.page - 1) * filter.size).setMaxResults(filter.size).resultList
        return rows.map { row ->
            LeaveApplicationRow(
                row.id, row.tenantId, row.campusId, row.studentId, row.fromDate, row.toDate, row.type, row.reason,
                row.sourceType, row.status, row.decidedAt?.toString(), row.decidedBy, row.decisionReason, row.optVersion.toLong(),
            )
        } to total
    }

    override fun application(tenantId: Long, campusId: Long, applicationId: Long): LeaveApplicationRow? =
        entityManager.createQuery(
            "select a from LeaveApplicationEntity a where a.tenantId=:t and a.campusId=:c and a.id=:id",
            LeaveApplicationEntity::class.java,
        ).setParameter("t", tenantId).setParameter("c", campusId).setParameter("id", applicationId)
            .resultList.singleOrNull()?.let { row ->
                LeaveApplicationRow(
                    row.id, row.tenantId, row.campusId, row.studentId, row.fromDate, row.toDate, row.type, row.reason,
                    row.sourceType, row.status, row.decidedAt?.toString(), row.decidedBy, row.decisionReason, row.optVersion.toLong(),
                )
            }

    override fun effectiveLeaves(
        filter: LeaveQueryFilter,
        type: LeaveType?,
        status: EffectiveLeaveStatus?,
    ): Pair<List<EffectiveLeaveRow>, Long> {
        val bindings = mutableListOf<Pair<String, Any>>()
        val where = StringBuilder(" where e.tenantId = :tenant and e.campusId = :campus")
        bindings += "tenant" to filter.tenantId
        bindings += "campus" to filter.campusId
        filter.studentId?.let { where.append(" and e.studentId = :student"); bindings += "student" to it }
        type?.let { where.append(" and e.type = :type"); bindings += "type" to it }
        status?.let { where.append(" and e.status = :status"); bindings += "status" to it }
        filter.from?.let { where.append(" and e.toDate >= :from"); bindings += "from" to it }
        filter.to?.let { where.append(" and e.fromDate <= :to"); bindings += "to" to it }
        val total = bindings.fold(
            entityManager.createQuery("select count(e) from EffectiveLeaveEntity e$where", Long::class.java),
        ) { q, (n, v) -> q.setParameter(n, v) }.singleResult
        val rows = bindings.fold(
            entityManager.createQuery("select e from EffectiveLeaveEntity e$where order by e.fromDate desc, e.id desc", EffectiveLeaveEntity::class.java),
        ) { q, (n, v) -> q.setParameter(n, v) }.setFirstResult((filter.page - 1) * filter.size).setMaxResults(filter.size).resultList
        return rows.map(::row) to total
    }

    override fun effectiveLeave(tenantId: Long, campusId: Long, recordId: Long): EffectiveLeaveRow? =
        entityManager.createQuery(
            "select e from EffectiveLeaveEntity e where e.tenantId=:t and e.campusId=:c and e.id=:id",
            EffectiveLeaveEntity::class.java,
        ).setParameter("t", tenantId).setParameter("c", campusId).setParameter("id", recordId)
            .resultList.singleOrNull()?.let(::row)

    override fun coveredDates(recordIds: Collection<Long>): Map<Long, List<LocalDate>> {
        if (recordIds.isEmpty()) return emptyMap()
        return entityManager.createQuery(
            "select c from EffectiveLeaveCoverageEntity c where c.recordId in :ids order by c.coverageDate",
            EffectiveLeaveCoverageEntity::class.java,
        ).setParameter("ids", recordIds.distinct()).resultList.groupBy({ it.recordId }, { it.coverageDate })
    }

    private fun row(e: EffectiveLeaveEntity) = EffectiveLeaveRow(
        e.id, e.tenantId, e.campusId, e.studentId, e.type, e.status, e.fromDate, e.toDate,
        e.sourceType, e.sourceApplicationId, e.parentRecordId, e.endedOn, e.optVersion.toLong(),
    )
}
