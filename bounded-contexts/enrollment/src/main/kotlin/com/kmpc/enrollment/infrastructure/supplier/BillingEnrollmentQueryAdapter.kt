package com.kmpc.enrollment.infrastructure.supplier

import com.kmpc.contracts.security.CampusContext
import com.kmpc.contracts.port.BillingEnrollmentQueryPort
import com.kmpc.contracts.port.BillingStudent
import com.kmpc.contracts.vo.ClazzBrief
import com.kmpc.enrollment.domain.membership.MembershipType
import com.kmpc.enrollment.domain.student.StudentStatus
import com.kmpc.enrollment.infrastructure.persistence.ClazzMembershipEntity
import com.kmpc.enrollment.infrastructure.persistence.StudentEntity
import com.kmpc.platform.persistence.tenant.TenantContext
import jakarta.persistence.EntityManager
import java.time.LocalDate
import java.util.Locale
import org.springframework.transaction.annotation.Transactional

@Transactional("tenantTransactionManager", readOnly = true)
open class BillingEnrollmentQueryAdapter(private val entityManager: EntityManager) : BillingEnrollmentQueryPort {
    override fun students(
        campusClazzes: List<ClazzBrief>,
        today: LocalDate,
        studentId: Long?,
        keyword: String?,
        departed: Boolean?,
    ): List<BillingStudent> {
        TenantContext.require()
        if (campusClazzes.isEmpty()) return emptyList()
        val campus = CampusContext.currentId()
        val byId = campusClazzes.filter { campus == null || it.campusId == campus }.associateBy { it.clazzId }
        if (byId.isEmpty()) return emptyList()
        val term = keyword?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val query = entityManager.createQuery(
            "select s, m from StudentEntity s, ClazzMembershipEntity m" +
                " where s.id = m.studentId and m.clazzId in :classes and m.membershipType = :type" +
                " and m.validFrom <= :today" +
                (if (campus == null) "" else " and s.campusId = :campus") +
                (if (studentId == null) "" else " and s.id = :student") +
                (if (departed == null) "" else " and s.status = :status") +
                (if (term == null) "" else " and (locate(:term, lower(s.name)) > 0 or locate(:term, str(s.id)) > 0)") +
                " order by s.id, m.validFrom desc, m.id desc",
            Array<Any>::class.java,
        )
            .setParameter("classes", byId.keys)
            .setParameter("type", MembershipType.PRIMARY)
            .setParameter("today", today)
        campus?.let { query.setParameter("campus", it) }
        studentId?.let { query.setParameter("student", it) }
        departed?.let { query.setParameter("status", if (it) StudentStatus.LEFT else StudentStatus.ACTIVE) }
        term?.let { query.setParameter("term", it) }

        return query.resultList.groupBy { (it[0] as StudentEntity).id }.values.mapNotNull { rows ->
            val student = rows.first()[0] as StudentEntity
            val history = rows.mapNotNull { row ->
                val membership = row[1] as ClazzMembershipEntity
                val clazz = byId.getValue(membership.clazzId)
                val start = maxOf(membership.validFrom, clazz.effectiveFromDate ?: membership.validFrom)
                val end = minOf(membership.validTo ?: LocalDate.MAX, clazz.effectiveToDate ?: LocalDate.MAX)
                if (start > today || start > end) null else ClassPeriod(clazz, start, end)
            }
            if (history.isEmpty()) return@mapNotNull null
            val left = student.status == StudentStatus.LEFT
            val visibleClazz = if (left) {
                history.first().clazz
            } else {
                val active = history.filter { today in it.start..it.end }
                check(active.size <= 1) { "学生 ${student.id} 在校区内存在多条生效主班归属" }
                active.singleOrNull()?.clazz
            }
            BillingStudent(
                id = student.id,
                studentNo = student.id.toString(),
                name = student.name,
                clazzId = visibleClazz?.clazzId,
                clazzName = visibleClazz?.displayName,
                enrolledOn = null,
                departedOn = null,
                departed = left,
            )
        }
    }

    private data class ClassPeriod(val clazz: ClazzBrief, val start: LocalDate, val end: LocalDate)
}
