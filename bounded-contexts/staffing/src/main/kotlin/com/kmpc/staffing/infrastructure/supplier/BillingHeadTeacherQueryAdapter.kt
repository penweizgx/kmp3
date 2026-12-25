package com.kmpc.staffing.infrastructure.supplier

import com.kmpc.contracts.port.BillingHeadTeacherQueryPort
import com.kmpc.contracts.vo.TeachingType
import com.kmpc.platform.persistence.tenant.TenantContext
import jakarta.persistence.EntityManager
import java.time.LocalDate
import org.springframework.transaction.annotation.Transactional

@Transactional("tenantTransactionManager", readOnly = true)
open class BillingHeadTeacherQueryAdapter(private val entityManager: EntityManager) : BillingHeadTeacherQueryPort {
    override fun clazzIds(employeeId: Long, date: LocalDate): Set<Long> {
        TenantContext.require()
        return entityManager.createQuery(
            "select t.clazzId from EmployeeEntity e join e.teachings t" +
                " where e.id = :employee and e.status = 'ACTIVE' and t.teachingType = :type" +
                " and t.fromDate <= :date and (t.endDate is null or t.endDate >= :date)",
            Long::class.javaObjectType,
        )
            .setParameter("employee", employeeId)
            .setParameter("type", TeachingType.HEAD_TEACHER.name)
            .setParameter("date", date)
            .resultList.toSet()
    }
}
