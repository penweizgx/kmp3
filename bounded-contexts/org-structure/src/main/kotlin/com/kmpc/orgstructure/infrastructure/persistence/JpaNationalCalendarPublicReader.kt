package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateType
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarDraftRow
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicReader
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicYear
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYear
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYearState
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.Id
import jakarta.persistence.LockModeType
import jakarta.persistence.Table
import org.hibernate.query.NativeQuery
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Instant
import java.time.LocalDate

@Entity
@Table(name = "p_national_calendar_guard")
@TenantTable(TenantTableScope.PLATFORM)
class NationalCalendarGuardEntity {
    @Id
    var id: Long = 0
        private set
}

class JpaNationalCalendarPublicReader(private val entityManager: EntityManager) : NationalCalendarPublicReader {
    fun publishedYears(): List<Int> = entityManager.createQuery(
        "select y.id from NationalCalendarYearEntity y where y.publishedRevision is not null and y.optDeleted = 0 order by y.id",
        Long::class.javaObjectType,
    ).resultList.map { it.toInt() }

    override fun lockSharedYears(years: Collection<Int>) {
        check(TransactionSynchronizationManager.isActualTransactionActive()) { "国家日历共享锁必须加入调用者事务" }
        years.distinct().sorted().forEach { year ->
            val key = year.toLong()
            if (entityManager.find(NationalCalendarGuardEntity::class.java, key) == null) {
                entityManager.createNativeQuery("insert into p_national_calendar_guard (id) values (:id) on duplicate key update id = id")
                    .setParameter("id", key).executeUpdate()
            }
            val guard = checkNotNull(entityManager.find(NationalCalendarGuardEntity::class.java, key, LockModeType.PESSIMISTIC_READ))
            entityManager.refresh(guard, LockModeType.PESSIMISTIC_READ)
        }
    }

    override fun published(year: Int, current: Boolean): NationalCalendarPublicYear? {
        // 单条标量查询读取同一版本的年度与日期，写事务仍用锁定读绕过 RR 历史快照。
        val rows = entityManager.createNativeQuery(
            """
            select y.published_revision, d.calendar_date, d.day_type, d.holiday_name, y.published_at
            from p_national_calendar_year y
            left join p_national_calendar_day d on d.calendar_year_id = y.id and d.definition_layer = 'PUBLISHED'
            where y.id = :year and y.published_revision is not null and y.opt_deleted = 0
            order by d.calendar_date
            ${if (current) "for share" else ""}
            """.trimIndent(),
        ).unwrap(NativeQuery::class.java)
            .addScalar("published_revision", Long::class.javaObjectType)
            .addScalar("calendar_date", LocalDate::class.java)
            .addScalar("day_type", String::class.java)
            .addScalar("holiday_name", String::class.java)
            .addScalar("published_at", Instant::class.java)
            .setParameter("year", year.toLong())
            .resultList.map { it as Array<*> }
        val annual = rows.firstOrNull() ?: return null
        val days = rows.mapNotNull { row ->
            val date = row[1] as LocalDate? ?: return@mapNotNull null
            NationalCalendarDraftRow(date, CalendarDateType.valueOf(row[2] as String), row[3] as String)
        }
        val revision = annual[0] as Long
        val publishedAt = annual[4] as Instant?
        val calendar = NationalCalendarYear.restore(year, NationalCalendarYearState.PUBLISHED, revision, days, revision, publishedAt)
        return NationalCalendarPublicYear(calendar, publishedAt)
    }
}
