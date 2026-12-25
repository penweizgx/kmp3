package com.kmpc.staffing.infrastructure.supplier

import com.kmpc.contracts.port.AttendanceStaffingQueryPort
import com.kmpc.contracts.port.AttendanceTeaching
import com.kmpc.platform.persistence.tenant.TenantContext
import jakarta.persistence.EntityManager
import java.time.LocalDate
import org.springframework.transaction.annotation.Transactional

@Transactional(transactionManager = "tenantTransactionManager", readOnly = true)
open class AttendanceStaffingQueryAdapter(private val entityManager: EntityManager) : AttendanceStaffingQueryPort {
    override fun openTeachings(employeeId: Long): List<AttendanceTeaching> {
        TenantContext.require()
        return entityManager.createQuery(
            "select t.clazzId, t.fromDate from EmployeeEntity e join e.teachings t" +
                " where e.id = :employee and e.status = 'ACTIVE' and t.endDate is null order by t.clazzId, t.fromDate",
            Array<Any>::class.java,
        ).setParameter("employee", employeeId).resultList.map { row ->
            AttendanceTeaching((row[0] as Number).toLong(), row[1] as LocalDate)
        }
    }
}
