package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateType
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAudit
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAuditFilter
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAuditPage
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarCampus
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarDayVersion
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarDefinition
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarLifecycle
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarOrganization
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarPreviewRecord
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarReceipt
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarStore
import com.kmpc.platform.domain.id.IdGenerator
import jakarta.persistence.EntityManager
import jakarta.persistence.EntityNotFoundException
import jakarta.persistence.LockModeType
import jakarta.persistence.Query
import org.hibernate.query.NativeQuery
import java.time.Instant
import java.time.LocalDate

class JpaCampusCalendars(private val entityManager: EntityManager, private val ids: IdGenerator) : CampusCalendarStore {
    override fun dates(
        campusId: Long,
        dates: List<LocalDate>,
        current: Boolean,
    ): Map<LocalDate, CampusCalendarDayVersion> {
        if (dates.isEmpty()) return emptyMap()
        if (current) return currentDates(campusId, dates)
        return entityManager.createQuery(
            "select d from CampusCalendarDayEntity d where d.campusId = :campus and d.date in :dates",
            CampusCalendarDayEntity::class.java,
        ).setParameter("campus", campusId)
            .setParameter("dates", dates)
            .resultList
            .associate { day ->
                day.date to CampusCalendarDayVersion(day.revision, day.type?.let { CampusCalendarDefinition(it, day.remark) })
            }
    }

    private fun currentDates(campusId: Long, dates: List<LocalDate>): Map<LocalDate, CampusCalendarDayVersion> =
        entityManager.createNativeQuery(
            """
            select calendar_date, revision, day_type, remark
            from t_campus_calendar_day
            where campus_id = :campus and calendar_date in (:dates) and opt_deleted = 0
            for share
            """.trimIndent(),
        ).unwrap(NativeQuery::class.java)
            .addScalar("calendar_date", LocalDate::class.java)
            .addScalar("revision", Long::class.javaObjectType)
            .addScalar("day_type", String::class.java)
            .addScalar("remark", String::class.java)
            .setParameter("campus", campusId)
            .setParameterList("dates", dates)
            .resultList.associate { row ->
                val values = row as Array<*>
                val definition = (values[2] as String?)?.let { CampusCalendarDefinition(CalendarDateType.valueOf(it), values[3] as String?) }
                (values[0] as LocalDate) to CampusCalendarDayVersion(values[1] as Long, definition)
            }

    override fun saveDefinitions(campusId: Long, revisions: Map<LocalDate, Long>, definition: CampusCalendarDefinition?) {
        if (revisions.isEmpty()) return
        val existing = entityManager.createQuery(
            "select d from CampusCalendarDayEntity d where d.campusId = :campus and d.date in :dates",
            CampusCalendarDayEntity::class.java,
        ).setParameter("campus", campusId).setParameter("dates", revisions.keys).resultList
            .associateBy(CampusCalendarDayEntity::date)
        revisions.forEach { (day, revision) ->
            val entity = existing[day]
            if (entity == null) {
                entityManager.persist(CampusCalendarDayEntity.create(ids.nextId(), campusId, day).apply { revise(revision, definition) })
            } else {
                entity.revise(revision, definition)
            }
        }
    }

    override fun clearExpiredPreviews(campusId: Long, now: Instant) {
        entityManager.createQuery("delete from CampusCalendarPreviewEntity p where p.campusId = :campus and p.expiresAt <= :now")
            .setParameter("campus", campusId).setParameter("now", now).executeUpdate()
    }

    override fun savePreview(preview: CampusCalendarPreviewRecord) {
        entityManager.persist(CampusCalendarPreviewEntity.create(ids.nextId(), preview))
    }

    private fun previewEntity(tokenHash: String, lock: Boolean): CampusCalendarPreviewEntity? =
        entityManager.createQuery(
            "select p from CampusCalendarPreviewEntity p where p.tokenHash = :hash",
            CampusCalendarPreviewEntity::class.java,
        ).setParameter("hash", tokenHash)
            .also { if (lock) it.setLockMode(LockModeType.PESSIMISTIC_WRITE) }
            .resultList.firstOrNull()
            ?.also { if (lock) entityManager.refresh(it, LockModeType.PESSIMISTIC_WRITE) }

    override fun preview(tokenHash: String, lock: Boolean): CampusCalendarPreviewRecord? =
        previewEntity(tokenHash, lock)?.toRecord()

    override fun completePreview(tokenHash: String, receipt: CampusCalendarReceipt, confirmationFingerprint: String) {
        checkNotNull(previewEntity(tokenHash, false)).complete(receipt, confirmationFingerprint)
    }

    override fun appendAudit(entry: CampusCalendarAudit) {
        entityManager.persist(CampusCalendarAuditEntity.create(entry))
    }

    override fun logs(campusId: Long, filter: CampusCalendarAuditFilter): CampusCalendarAuditPage {
        val fields = mapOf(
            "date" to filter.date, "batchId" to filter.batchId, "actorId" to filter.actorId,
            "occurredFrom" to filter.occurredFrom, "occurredTo" to filter.occurredTo, "action" to filter.action,
        ).filterValues { it != null }
        val clauses = mapOf(
            "date" to "e.date = :date", "batchId" to "e.batchId = :batchId", "actorId" to "e.actorId = :actorId",
            "occurredFrom" to "e.occurredAt >= :occurredFrom", "occurredTo" to "e.occurredAt <= :occurredTo", "action" to "e.action = :action",
        )
        val where = (listOf("e.campusId = :campus") + fields.keys.map(clauses::getValue)).joinToString(" and ")
        fun bind(query: Query) {
            query.setParameter("campus", campusId)
            fields.forEach { (key, value) -> query.setParameter(key, value) }
        }
        val total = entityManager.createQuery("select count(e) from CampusCalendarAuditEntity e where $where", java.lang.Long::class.java)
            .also(::bind).singleResult.toLong()
        val offset = (filter.page - 1L) * filter.size
        val entries = if (offset >= total) emptyList() else entityManager.createQuery(
            "select e from CampusCalendarAuditEntity e where $where order by e.occurredAt desc, e.id desc",
            CampusCalendarAuditEntity::class.java,
        ).also(::bind).setFirstResult(offset.toInt()).setMaxResults(filter.size)
            .resultList.map(CampusCalendarAuditEntity::toDomain)
        return CampusCalendarAuditPage(filter.page, filter.size, total, entries)
    }
}

class JpaCampusCalendarOrganization(private val entityManager: EntityManager) : CampusCalendarOrganization {
    override fun campuses(includeDeleted: Boolean): List<CampusCalendarCampus> {
        val current = entityManager.createQuery(
            "select e from OrgNodeEntity e where e.type = :type and e.optDeleted = 0 order by e.name, e.id",
            OrgNodeEntity::class.java,
        ).setParameter("type", OrgNodeType.CAMPUS).resultList.map(::toCampus)
        if (!includeDeleted) return current
        return (current + deletedCampuses()).sortedWith(compareBy(CampusCalendarCampus::name, CampusCalendarCampus::campusId))
    }

    override fun campus(id: Long, lock: Boolean): CampusCalendarCampus? {
        val current = findCampus(id, lock)?.let(::toCampus)
        return current ?: if (lock) null else deletedCampuses(id).singleOrNull()
    }

    override fun setActive(id: Long, active: Boolean): CampusCalendarCampus {
        val entity = checkNotNull(findCampus(id, true))
        entity.setCalendarLifecycleActive(active)
        return toCampus(entity)
    }

    private fun findCampus(id: Long, lock: Boolean): OrgNodeEntity? = try {
        entityManager.find(OrgNodeEntity::class.java, id, if (lock) LockModeType.PESSIMISTIC_WRITE else LockModeType.NONE)
            ?.also { if (lock) entityManager.refresh(it, LockModeType.PESSIMISTIC_WRITE) }
            ?.takeIf { it.type == OrgNodeType.CAMPUS && !it.isLogicallyDeleted }
    } catch (_: EntityNotFoundException) {
        null
    }

    // ORM 隐藏软删除组织。历史授权检查仅需读取稳定 ID 与名称，表名仍交给租户 SQL 路由。
    private fun deletedCampuses(id: Long? = null): List<CampusCalendarCampus> {
        val restriction = if (id == null) "" else " and id = :id"
        val query = entityManager.createNativeQuery(
            "select id, node_name from t_org_node where org_node_type = 'CAMPUS' and opt_deleted <> 0$restriction",
        )
        id?.let { query.setParameter("id", it) }
        return query.resultList.map { row ->
            val values = row as Array<*>
            CampusCalendarCampus((values[0] as Number).toLong(), values[1] as String, CampusCalendarLifecycle.DELETED)
        }
    }

    private fun toCampus(entity: OrgNodeEntity) = CampusCalendarCampus(
        entity.id, entity.name,
        if (entity.campusActive) CampusCalendarLifecycle.ACTIVE else CampusCalendarLifecycle.INACTIVE,
    )
}
