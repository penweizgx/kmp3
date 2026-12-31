package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.contracts.port.AttendanceCalendarWritePort
import com.kmpc.contracts.vo.CalendarDay
import com.kmpc.orgstructure.application.query.CampusCalendarFacts
import com.kmpc.orgstructure.domain.calendar.NationalCalendarPublicReader
import com.kmpc.orgstructure.domain.calendar.toLegacyDay
import com.kmpc.orgstructure.domain.port.CalendarMutationLock
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.*
import java.time.YearMonth
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.stereotype.Repository

/** 永久锁锚点没有业务日事实，避免空校历或首次写入绕过互斥。 */
@Entity
@Table(name = "t_calendar_guard")
@TenantTable(TenantTableScope.TENANT)
class CalendarSourceGuardEntity {
    @Id
    @Column(name = "id", nullable = false)
    var id: Long = 0
        private set
    fun create(year: Int) { id = year.toLong() }
}

@Repository
class CalendarSourceGuard(
    private val entityManager: EntityManager,
    private val facts: CampusCalendarFacts,
    private val national: NationalCalendarPublicReader,
    private val projection: TenantNationalCalendarProjection? = null,
) : CalendarMutationLock, AttendanceCalendarWritePort {
    override fun prepareYears(years: Collection<Int>) {
        projection?.prepareYears(years)
    }

    override fun lockYear(year: Int) = lock(year, LockModeType.PESSIMISTIC_WRITE)
    override fun lockYears(years: Collection<Int>) {
        national.lockSharedYears(years)
        years.distinct().sorted().forEach { lock(it, LockModeType.PESSIMISTIC_READ) }
    }

    private fun lock(year: Int, mode: LockModeType) {
        TenantContext.require()
        check(TransactionSynchronizationManager.isActualTransactionActive()) { "校历守卫必须加入调用者事务" }
        if (entityManager.find(CalendarSourceGuardEntity::class.java, year.toLong()) == null) {
            // 首次创建不先持 gap 共享锁，避免并发读者插入时互相升级锁。
            entityManager.createNativeQuery("insert into t_calendar_guard (id) values (:id) on duplicate key update id=id")
                .setParameter("id", year.toLong()).executeUpdate()
        }
        val current = entityManager.find(CalendarSourceGuardEntity::class.java, year.toLong(), mode)
            ?: error("年度校历锚点创建后不可见")
        entityManager.refresh(current, mode)
    }

    override fun currentMonth(campusId: Long, month: YearMonth): List<CalendarDay> {
        check(TransactionSynchronizationManager.isActualTransactionActive())
        val dates = (1..month.lengthOfMonth()).map(month::atDay)
        val snapshot = facts.snapshot(campusId, dates, current = true)
        return dates.map { snapshot.fact(it).toLegacyDay() }
    }
}
