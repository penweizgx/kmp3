package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.orgstructure.application.query.NationalCalendarAuditAction
import com.kmpc.orgstructure.application.query.NationalCalendarAuditEntry
import com.kmpc.orgstructure.application.query.NationalCalendarAuditFilter
import com.kmpc.orgstructure.application.query.NationalCalendarAuditPage
import com.kmpc.orgstructure.application.query.NationalCalendarAuditQuery
import jakarta.persistence.EntityManager

class JpaNationalCalendarAuditQuery(private val entityManager: EntityManager) : NationalCalendarAuditQuery {
    override fun find(filter: NationalCalendarAuditFilter): NationalCalendarAuditPage {
        val predicates = mutableListOf<String>()
        val params = mutableMapOf<String, Any>()
        fun add(predicate: String, name: String, value: Any?) {
            if (value != null) {
                predicates += predicate
                params[name] = value
            }
        }
        add("calendar_year_id = :year", "year", filter.year ?: filter.date?.year)
        add("actor_account_id = :actorId", "actorId", filter.actorId)
        add("occurred_at >= :fromTime", "fromTime", filter.occurredFrom)
        add("occurred_at <= :toTime", "toTime", filter.occurredTo)
        add("audit_action = :action", "action", filter.action?.name)
        add(
            "(JSON_SEARCH(before_days, 'one', :day, NULL, '$[*].date') IS NOT NULL OR " +
                "JSON_SEARCH(after_days, 'one', :day, NULL, '$[*].date') IS NOT NULL)",
            "day",
            filter.date?.toString(),
        )

        val where = if (predicates.isEmpty()) "" else predicates.joinToString(" AND ", prefix = " WHERE ")
        val source = AUDIT_SOURCE + where
        val count = entityManager.createNativeQuery("SELECT COUNT(*) FROM $source")
        val rows = entityManager.createNativeQuery(
            "SELECT id, audit_action FROM $source ORDER BY occurred_at DESC, id DESC",
        )
        params.forEach { (name, value) ->
            count.setParameter(name, value)
            rows.setParameter(name, value)
        }
        val total = (count.singleResult as Number).toLong()
        val entries = if (total == 0L) emptyList() else {
            rows.setFirstResult((filter.page - 1) * filter.size).setMaxResults(filter.size)
            val keys = rows.resultList.map { row ->
                val columns = row as Array<*>
                (columns[0] as Number).toLong() to NationalCalendarAuditAction.valueOf(columns[1].toString())
            }
            loadEntries(keys)
        }
        return NationalCalendarAuditPage(entries, total, filter.page, filter.size)
    }

    private fun loadEntries(keys: List<Pair<Long, NationalCalendarAuditAction>>): List<NationalCalendarAuditEntry> {
        val (publications, imports) = keys.partition { (_, action) -> action == NationalCalendarAuditAction.PUBLISH }
        val published = if (publications.isEmpty()) emptyMap() else entityManager.createQuery(
            "from NationalCalendarPublicationAuditEntity a where a.id in :ids",
            NationalCalendarPublicationAuditEntity::class.java,
        ).setParameter("ids", publications.map { it.first }).resultList.associateBy { it.id }
        val imported = if (imports.isEmpty()) emptyMap() else entityManager.createQuery(
            "from NationalCalendarDraftAuditEntity a where a.id in :ids",
            NationalCalendarDraftAuditEntity::class.java,
        ).setParameter("ids", imports.map { it.first }).resultList.associateBy { it.id }
        return keys.map { (id, action) ->
            when (action) {
                NationalCalendarAuditAction.PUBLISH -> published.getValue(id).let {
                    NationalCalendarAuditEntry(
                        id, it.calendarYearId.toInt(), it.actorAccountId, it.publishedAt, action,
                        it.revisionBefore, it.revisionAfter, it.daysBefore, it.daysSnapshot,
                    )
                }
                NationalCalendarAuditAction.IMPORT, NationalCalendarAuditAction.REIMPORT -> imported.getValue(id).let {
                    NationalCalendarAuditEntry(
                        id, it.calendarYearId.toInt(), it.actorAccountId, it.importedAt, action,
                        it.revisionBefore, it.revisionAfter, it.daysBefore, it.daysAfter,
                    )
                }
            }
        }
    }

    private companion object {
        // 只读取平台域固定表名，两类日志以同一顺序进行分页。
        val AUDIT_SOURCE = """
            (
                SELECT id, calendar_year_id, actor_account_id, imported_at AS occurred_at,
                       CASE WHEN revision_before IS NULL THEN 'IMPORT' ELSE 'REIMPORT' END AS audit_action,
                       days_before AS before_days, days_after AS after_days
                FROM p_national_calendar_draft_audit
                UNION ALL
                SELECT id, calendar_year_id, actor_account_id, published_at, 'PUBLISH', days_before, days_snapshot
                FROM p_national_calendar_publication_audit
            ) AS annual_audit
        """.trimIndent()
    }
}
