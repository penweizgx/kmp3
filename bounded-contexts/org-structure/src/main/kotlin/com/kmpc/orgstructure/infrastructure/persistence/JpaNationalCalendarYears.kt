package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYear
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYearPort
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYearState
import com.kmpc.platform.domain.id.IdGenerator
import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType
import jakarta.persistence.Tuple
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.Connection
import java.time.Instant

class JpaNationalCalendarYears(
    private val entityManager: EntityManager,
    private val ids: IdGenerator,
) : NationalCalendarYearPort {

    override fun findYear(year: Int): NationalCalendarYear? {
        val result = entityManager.createQuery(
            """
            select y as annual, d as day
            from NationalCalendarYearEntity y
            left join NationalCalendarDayEntity d on d.calendarYearId = y.id
                and ((y.state = :draftState and d.layer = :draftLayer)
                    or (y.state = :publishedState and d.layer = :publishedLayer))
            where y.id = :yearId
            order by d.calendarDate
            """.trimIndent(),
            Tuple::class.java,
        ).setParameter("yearId", year.toLong())
            .setParameter("draftState", NationalCalendarYearState.DRAFT)
            .setParameter("publishedState", NationalCalendarYearState.PUBLISHED)
            .setParameter("draftLayer", NationalCalendarDefinitionLayer.DRAFT)
            .setParameter("publishedLayer", NationalCalendarDefinitionLayer.PUBLISHED)
            .resultList
        val annual = result.firstOrNull()?.get("annual", NationalCalendarYearEntity::class.java) ?: return null
        return annual.toDomain(result.mapNotNull { it.get("day", NationalCalendarDayEntity::class.java)?.toDomain() })
    }

    override fun lockYear(year: Int): NationalCalendarYear? {
        check(TransactionSynchronizationManager.isActualTransactionActive()) { "国家日历锁必须加入调用者事务" }
        // 年度锚串行同年写入，READ COMMITTED 避免不同年度在空索引区间争用间隙锁。
        check(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel() == Connection.TRANSACTION_READ_COMMITTED) {
            "国家日历写事务必须显式使用 READ COMMITTED"
        }
        val yearId = year.toLong()
        entityManager.flush()
        // 独立平台锁锚在首次导入和空年度也提供同一个排他锁。
        entityManager.createNativeQuery(
            "insert into p_national_calendar_guard (id) values (:yearId) on duplicate key update id = id",
        ).setParameter("yearId", yearId).executeUpdate()
        val mode = LockModeType.PESSIMISTIC_WRITE
        val annual = entityManager.find(NationalCalendarYearEntity::class.java, yearId, mode) ?: return null
        entityManager.refresh(annual, mode)
        val days = entityManager.createQuery(
            "select d from NationalCalendarDayEntity d where d.calendarYearId = :yearId and d.layer = :layer order by d.calendarDate",
            NationalCalendarDayEntity::class.java,
        ).setParameter("yearId", yearId)
            .setParameter(
                "layer",
                if (annual.state == NationalCalendarYearState.DRAFT) NationalCalendarDefinitionLayer.DRAFT
                else NationalCalendarDefinitionLayer.PUBLISHED,
            ).setLockMode(LockModeType.PESSIMISTIC_READ).resultList
        return annual.toDomain(days.map(NationalCalendarDayEntity::toDomain))
    }

    override fun replaceDraft(
        previous: NationalCalendarYear,
        replacement: NationalCalendarYear,
        actorAccountId: Long,
        importedAt: Instant,
    ) {
        val yearId = replacement.year.toLong()
        if (previous.state == NationalCalendarYearState.UNIMPORTED) {
            entityManager.persist(NationalCalendarYearEntity().apply { update(replacement) })
        } else {
            annualEntity(yearId).update(replacement)
            deleteDays(yearId, NationalCalendarDefinitionLayer.DRAFT)
        }
        replacement.days.forEach { day ->
            entityManager.persist(NationalCalendarDayEntity.create(ids.nextId(), yearId, NationalCalendarDefinitionLayer.DRAFT, day))
        }
        entityManager.persist(
            NationalCalendarDraftAuditEntity.create(ids.nextId(), previous, replacement, actorAccountId, importedAt),
        )
    }

    override fun savePublishedYear(publication: NationalCalendarYear) {
        val yearId = publication.year.toLong()
        deleteDays(yearId, NationalCalendarDefinitionLayer.PUBLISHED)
        deleteDays(yearId, NationalCalendarDefinitionLayer.DRAFT)
        publication.days.forEach { day ->
            entityManager.persist(NationalCalendarDayEntity.create(ids.nextId(), yearId, NationalCalendarDefinitionLayer.PUBLISHED, day))
        }
        annualEntity(yearId).update(publication)
    }

    private fun deleteDays(yearId: Long, layer: NationalCalendarDefinitionLayer) {
        entityManager.createQuery("delete from NationalCalendarDayEntity d where d.calendarYearId = :yearId and d.layer = :layer")
            .setParameter("yearId", yearId)
            .setParameter("layer", layer)
            .executeUpdate()
    }

    private fun annualEntity(id: Long): NationalCalendarYearEntity =
        checkNotNull(entityManager.find(NationalCalendarYearEntity::class.java, id)) { "国家日历年度不存在：$id" }
}
