package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateType
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarDraftRow
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicReader
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicYear
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYear
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYearState
import com.kmpc.orgstructure.domain.event.NationalCalendarPublishedDay
import com.kmpc.orgstructure.domain.event.NationalCalendarYearPublishedEvt
import com.kmpc.orgstructure.domain.event.toPublishedDay
import com.kmpc.orgstructure.domain.port.CalendarMutationLock
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionSynchronizationManager
import tools.jackson.databind.ObjectMapper
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

/** 平台发布版本按租户投影，更新与校区写入共用年度锁。 */
class TenantNationalCalendarProjection(
    private val platform: JpaNationalCalendarPublicReader,
    private val tenantJdbc: JdbcTemplate,
    private val transactions: TransactionOperations,
    private val guard: () -> CalendarMutationLock,
    private val json: ObjectMapper,
) : NationalCalendarPublicReader {

    fun prepareAll() = prepareYears(platform.publishedYears())

    fun prepareYears(years: Collection<Int>) {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) { "国家日历预取必须早于租户事务" }
        val snapshots = years.distinct().sorted().mapNotNull { platform.published(it) }
        if (snapshots.isEmpty()) return
        transactions.executeWithoutResult {
            snapshots.forEach { snapshot ->
                val year = snapshot.year
                val revision = checkNotNull(year.revision)
                if ((published(year.year)?.year?.revision ?: 0) < revision) {
                    install(year.year, revision, requireNotNull(snapshot.publishedAt), year.days.map { it.toPublishedDay() })
                }
            }
        }
    }

    fun install(event: NationalCalendarYearPublishedEvt) {
        transactions.executeWithoutResult {
            install(event.year, event.revision, event.publishedAt, event.days)
        }
    }

    private fun install(year: Int, revision: Long, publishedAt: Instant, days: List<NationalCalendarPublishedDay>) {
        guard().lockYear(year)
        if ((published(year, current = true)?.year?.revision ?: 0) >= revision) return
        val timestamp = LocalDateTime.ofInstant(publishedAt, ZoneOffset.UTC)
        val encodedDays = json.writeValueAsString(days)
        tenantJdbc.update(
            """
            insert into t_national_calendar_snapshot (year_id, published_revision, published_at, days)
            values (?, ?, ?, ?)
            on duplicate key update published_revision = ?, published_at = ?, days = ?
            """.trimIndent(),
            year, revision, timestamp, encodedDays, revision, timestamp, encodedDays,
        )
    }

    override fun lockSharedYears(years: Collection<Int>) {
        // 年度快照与当前事务共用租户校历锁，调用方负责获取它。
    }

    override fun published(year: Int, current: Boolean): NationalCalendarPublicYear? {
        val lock = if (current) " for share" else ""
        return tenantJdbc.query(
            "select published_revision, published_at, days from t_national_calendar_snapshot where year_id = ?$lock",
            { row, _ ->
                val revision = row.getLong(1)
                val publishedAt = row.getObject(2, LocalDateTime::class.java).toInstant(ZoneOffset.UTC)
                val days = json.readValue(row.getString(3), Array<NationalCalendarPublishedDay>::class.java).map {
                    NationalCalendarDraftRow(LocalDate.parse(it.date), CalendarDateType.valueOf(it.type), it.holidayName)
                }
                NationalCalendarPublicYear(
                    NationalCalendarYear.restore(year, NationalCalendarYearState.PUBLISHED, revision, days, revision, publishedAt),
                    publishedAt,
                )
            },
            year,
        ).singleOrNull()
    }
}
