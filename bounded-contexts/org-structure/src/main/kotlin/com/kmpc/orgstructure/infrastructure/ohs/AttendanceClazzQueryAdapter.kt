package com.kmpc.orgstructure.infrastructure.ohs

import com.kmpc.contracts.port.AttendanceClazzQueryPort
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.vo.ClazzBrief
import com.kmpc.orgstructure.domain.clazz.CampusQueryPort
import com.kmpc.platform.persistence.tenant.TenantContext
import jakarta.persistence.EntityManager
import org.springframework.transaction.annotation.Transactional

@Transactional("tenantTransactionManager", readOnly = true)
open class AttendanceClazzQueryAdapter(
    private val entityManager: EntityManager,
    private val campuses: CampusQueryPort,
    private val clazzes: ClazzQueryPort,
) : AttendanceClazzQueryPort {
    override fun campusExists(campusId: Long): Boolean = campuses.exists(campusId)

    override fun clazzesInCampus(campusId: Long): List<ClazzBrief> {
        TenantContext.require()
        val ids = entityManager.createQuery(
            "select c.id from ClazzEntity c where c.campusId = :campus order by c.id", Long::class.javaObjectType,
        ).setParameter("campus", campusId).resultList
        if (ids.isEmpty()) return emptyList()
        return clazzes.clazzBriefs(ids).also { result ->
            check(result.map { it.clazzId }.toSet() == ids.toSet()) { "校区班级选项读取不完整" }
        }.sortedBy { it.clazzId }
    }
}
