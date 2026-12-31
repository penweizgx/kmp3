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

    override fun campusName(campusId: Long): String? {
        TenantContext.require()
        return entityManager.createQuery(
            "select n.name from OrgNodeEntity n where n.id = :id and n.type = :type",
            String::class.java,
        ).setParameter("id", campusId)
            .setParameter("type", com.kmpc.contracts.vo.OrgNodeType.CAMPUS)
            .resultList.singleOrNull()
    }

    override fun termNames(termIds: Collection<Long>): Map<Long, String> {
        if (termIds.isEmpty()) return emptyMap()
        TenantContext.require()
        return entityManager.createQuery(
            "select t.id, t.name from AcademicTermEntity t where t.id in :ids",
            Array<Any>::class.java,
        ).setParameter("ids", termIds.distinct())
            .resultList.associate { (it[0] as Long) to (it[1] as String) }
    }

    override fun campusIdsInTenant(): List<Long> {
        TenantContext.require()
        return entityManager.createQuery(
            "select n.id from OrgNodeEntity n where n.type = :type and n.campusActive = true order by n.id",
            Long::class.javaObjectType,
        ).setParameter("type", com.kmpc.contracts.vo.OrgNodeType.CAMPUS)
            .resultList
    }
}
