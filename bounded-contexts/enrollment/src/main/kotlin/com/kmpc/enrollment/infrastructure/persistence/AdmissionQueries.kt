package com.kmpc.enrollment.infrastructure.persistence

import com.kmpc.contracts.port.BillingAdmission
import com.kmpc.contracts.port.BillingAdmissionPage
import com.kmpc.contracts.port.BillingAdmissionPort
import com.kmpc.enrollment.application.admission.AdmissionPage
import com.kmpc.enrollment.domain.admission.AdmissionProfile
import com.kmpc.enrollment.domain.admission.AdmissionStage
import com.kmpc.enrollment.domain.admission.invalidAdmission
import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType
import java.time.Instant
import java.time.LocalDate
import org.springframework.transaction.annotation.Transactional

@Transactional("tenantTransactionManager", readOnly = true)
open class AdmissionQueries(private val em: EntityManager) : BillingAdmissionPort {
    fun rows(campusId: Long, filter: AdmissionRowFilter, page: Int, size: Int): AdmissionPage<AdmissionEntity> {
        validatePagination(page, size)
        val values = linkedMapOf<String, Any>("campus" to campusId)
        val conditions = mutableListOf("a.campusId = :campus")
        filter.stage?.let {
            conditions += "a.stage = :stage"
            values["stage"] = it
        }
        if (filter.unlinked) conditions += "a.studentId is null"
        if (filter.collectable) conditions += "a.stage in :collectable"
        if (filter.collectable) values["collectable"] = listOf(AdmissionStage.PHONE, AdmissionStage.VISIT, AdmissionStage.INTENT)
        filter.phones?.let {
            conditions += "a.phoneKey in :phones"
            values["phones"] = it
        }
        filter.ageYears?.let {
            val maxBirthMonth = filter.currentMonth - 12 * it
            conditions += "a.ageBaseMonth > :minBirth and a.ageBaseMonth <= :maxBirth"
            values["minBirth"] = maxBirthMonth - 12
            values["maxBirth"] = maxBirthMonth
        }
        filter.keyword?.trim()?.takeIf(String::isNotEmpty)?.let { text ->
            if (text.length > 100) invalidAdmission("keyword", "查询关键词过长")
            val alternatives = mutableListOf("locate(:keyword, a.nickname) = 1")
            values["keyword"] = text
            text.trimStart('#').toLongOrNull()?.let {
                alternatives += "a.id = :id"
                values["id"] = it
            }
            AdmissionProfile.phoneKey(text)?.let {
                alternatives += "a.phoneKey = :phone"
                values["phone"] = it
            }
            conditions += alternatives.joinToString(" or ", "(", ")")
        }
        val source = " from AdmissionEntity a where " + conditions.joinToString(" and ")
        val query = em.createQuery("select a${source} order by a.registeredAt desc, a.id desc", AdmissionEntity::class.java)
        val count = em.createQuery("select count(a)$source", java.lang.Long::class.java)
        values.forEach { (key, value) ->
            query.setParameter(key, value)
            count.setParameter(key, value)
        }
        val total = count.singleResult.toLong()
        return AdmissionPage(query.setFirstResult(page * size).setMaxResults(size).resultList, page, size, total)
    }

    fun latestNotes(ids: List<Long>): Map<Long, Instant> {
        if (ids.isEmpty()) return emptyMap()
        return em.createQuery(
            "select n.admissionId, max(n.createdAt) from AdmissionNoteEntity n where n.admissionId in :ids group by n.admissionId",
            Array<Any>::class.java,
        ).setParameter("ids", ids).resultList.associate { (it[0] as Long) to (it[1] as Instant) }
    }

    fun notes(id: Long, page: Int, size: Int): AdmissionPage<AdmissionNoteEntity> {
        validatePagination(page, size)
        val source = " from AdmissionNoteEntity n where n.admissionId = :id"
        val rows = em.createQuery("select n$source order by n.createdAt desc, n.id desc", AdmissionNoteEntity::class.java)
            .setParameter("id", id).setFirstResult(page * size).setMaxResults(size).resultList
        val total = em.createQuery("select count(n)$source", java.lang.Long::class.java).setParameter("id", id).singleResult
        return AdmissionPage(rows, page, size, total.toLong())
    }

    override fun candidates(campusId: Long, today: LocalDate, keyword: String?, page: Int, size: Int): BillingAdmissionPage {
        val result = rows(campusId, AdmissionRowFilter(keyword = keyword, collectable = true), page, size)
        return BillingAdmissionPage(result.items.map { it.billing(today) }, result.total)
    }

    @Transactional("tenantTransactionManager")
    override fun find(campusId: Long, admissionId: Long, today: LocalDate, lock: Boolean): BillingAdmission? {
        val query = em.createQuery(
            "select a from AdmissionEntity a where a.id = :id and a.campusId = :campus", AdmissionEntity::class.java,
        ).setParameter("id", admissionId).setParameter("campus", campusId)
        if (lock) query.lockMode = LockModeType.PESSIMISTIC_WRITE
        return query.resultList.singleOrNull()?.billing(today)
    }

    override fun linkedAdmissionIds(campusId: Long, studentId: Long): List<Long> =
        em.createQuery(
            "select a.id from AdmissionEntity a where a.campusId = :campus and a.studentId = :student order by a.id",
            Long::class.javaObjectType,
        ).setParameter("campus", campusId).setParameter("student", studentId).resultList

    private fun AdmissionEntity.billing(today: LocalDate): BillingAdmission {
        val profile = profile()
        val age = profile.age(registeredOn, today)
        return BillingAdmission(id, optVersion.toLong(), campusId, registeredOn, profile.nickname, profile.phone,
            age.years, age.months, age.basis.name, stage.name, studentId)
    }
}

data class AdmissionRowFilter(
    val keyword: String? = null,
    val stage: AdmissionStage? = null,
    val ageYears: Int? = null,
    val currentMonth: Int = 0,
    val phones: Set<String>? = null,
    val unlinked: Boolean = false,
    val collectable: Boolean = false,
)

internal fun validatePagination(page: Int, size: Int) {
    if (size !in 1..100) invalidAdmission("size", "每页数量须为 1 至 100")
    if (page < 0 || page > Int.MAX_VALUE / size) invalidAdmission("page", "页码超出范围")
}
