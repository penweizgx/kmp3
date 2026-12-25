package com.kmpc.orgstructure.application.query

import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.LocalDate

enum class NationalCalendarAuditAction { IMPORT, REIMPORT, PUBLISH }

data class NationalCalendarAuditFilter(
    val year: Int?,
    val date: LocalDate?,
    val actorId: Long?,
    val occurredFrom: Instant?,
    val occurredTo: Instant?,
    val action: NationalCalendarAuditAction?,
    val page: Int,
    val size: Int,
)

data class NationalCalendarAuditEntry(
    val id: Long,
    val year: Int,
    val actorId: Long,
    val occurredAt: Instant,
    val action: NationalCalendarAuditAction,
    val revisionBefore: Long?,
    val revisionAfter: Long,
    val daysBefore: List<Map<String, String>>?,
    val daysAfter: List<Map<String, String>>,
)

data class NationalCalendarAuditPage(
    val items: List<NationalCalendarAuditEntry>,
    val total: Long,
    val page: Int,
    val size: Int,
) {
    val totalPages: Int get() = ((total + size - 1) / size).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

fun interface NationalCalendarAuditQuery {
    fun find(filter: NationalCalendarAuditFilter): NationalCalendarAuditPage
}

open class NationalCalendarAuditService(private val query: NationalCalendarAuditQuery) {
    @Transactional("platformTransactionManager", readOnly = true)
    open fun find(filter: NationalCalendarAuditFilter): NationalCalendarAuditPage = query.find(filter)
}
