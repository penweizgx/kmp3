package com.kmpc.orgstructure.application.query

import com.kmpc.contracts.security.CampusContext
import com.kmpc.contracts.port.StaffDirectoryPort
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateFact
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateSource
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateState
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateType
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAccessException
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAction
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAuditFilter
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAuditPage
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarCampus
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarLifecycle
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarOrganization
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarRuleException
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarSnapshot
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarStore
import com.kmpc.orgstructure.domain.calendar.v2.MAX_CALENDAR_QUERY_DATES
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarDraftRow
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicReader
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarPublicYear
import com.kmpc.orgstructure.domain.calendar.v2.validateCalendarRange
import com.kmpc.orgstructure.domain.port.TenantIdProvider
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionOperations
import java.time.Instant
import java.time.LocalDate

const val CALENDAR_READ = "org:calendar:read"
const val CALENDAR_SET = "org:calendar:override"
const val CALENDAR_DELETE = "org:calendar:restore"
const val CALENDAR_LOGS = "org:calendar:logs"
const val CALENDAR_TENANT_SCOPE = "org:calendar:tenant-scope"
const val CAMPUS_LIFECYCLE = "org:campus:lifecycle"

class CampusCalendarAccess(
    private val staff: StaffDirectoryPort?,
    private val tenants: TenantIdProvider,
    private val campuses: CampusCalendarOrganization,
) {
    fun scope(principal: AccountPrincipal): CampusCalendarAccessScope {
        val tenantId = tenants.currentTenantId()
        if (principal.tenantId != tenantId) throw CampusCalendarAccessException()
        val all = principal.platformAdmin || CALENDAR_TENANT_SCOPE in principal.authorities
        val unitId = when {
            all -> null
            principal.templatePermissions != null -> principal.employeeId?.let {
                staff?.recheckEmployee(principal.accountId, tenantId, it)?.unitId
            }
            else -> staff?.employeeOf(principal.accountId, tenantId)?.unitId
        }
        val selected = CampusContext.currentId()
        return CampusCalendarAccessScope(tenantId, all && selected == null, selected ?: unitId, principal)
    }

    fun campus(scope: CampusCalendarAccessScope, campusId: Long, lock: Boolean = false): CampusCalendarCampus {
        if (!scope.includes(campusId)) throw CampusCalendarAccessException()
        return campuses.campus(campusId, lock) ?: throw CampusCalendarAccessException()
    }

    fun edit(
        scope: CampusCalendarAccessScope,
        campusId: Long,
        action: CampusCalendarAction,
        lock: Boolean = false,
    ): CampusCalendarCampus {
        scope.requireEdit(action)
        val campus = campus(scope, campusId, lock)
        if (campus.lifecycle == CampusCalendarLifecycle.DELETED) throw CampusCalendarAccessException()
        if (campus.lifecycle == CampusCalendarLifecycle.INACTIVE) throw CampusCalendarRuleException("CAMPUS_INACTIVE")
        return campus
    }
}

data class CampusCalendarAccessScope(
    val tenantId: Long,
    val all: Boolean,
    val unitId: Long?,
    private val principal: AccountPrincipal,
) {
    fun includes(campusId: Long): Boolean = all || unitId == campusId
    fun has(permission: String): Boolean = permission in principal.authorities
    fun require(permission: String) {
        if (!has(permission)) throw CampusCalendarAccessException()
    }

    fun requireEdit(action: CampusCalendarAction) {
        if (principal.platformAdmin) throw CampusCalendarAccessException()
        require(if (action == CampusCalendarAction.SET) CALENDAR_SET else CALENDAR_DELETE)
    }

    val canManage get() = !principal.platformAdmin && (has(CALENDAR_SET) || has(CALENDAR_DELETE))
}

data class CampusCalendarSelectable(
    val campusId: Long,
    val name: String,
    val lifecycle: CampusCalendarLifecycle,
    val canRead: Boolean,
    val canManage: Boolean,
    val canReadLogs: Boolean,
)

data class CalendarYearPublication(val year: Int, val published: Boolean, val publishedAt: Instant?)
data class PublishedNationalCalendar(
    val year: Int,
    val published: Boolean,
    val publishedAt: Instant?,
    val days: List<NationalCalendarDraftRow>,
)
data class CampusCalendarDetail(
    val fact: CalendarDateFact,
    val yearPublication: CalendarYearPublication,
    val definitionRevision: Long?,
)
data class CalendarDateSummary(
    val byState: Map<CalendarDateState, Int>,
    val byType: Map<CalendarDateType, Int>,
)
data class CampusCalendarRange(
    val days: List<CalendarDateFact>,
    val yearPublications: List<CalendarYearPublication>,
    val summary: CalendarDateSummary,
)

class CampusCalendarFacts(
    private val store: CampusCalendarStore,
    private val national: NationalCalendarPublicReader,
) {
    fun snapshot(
        campusId: Long,
        dates: List<LocalDate>,
        current: Boolean = false,
        platformSnapshot: Map<Int, NationalCalendarPublicYear>? = null,
    ): CampusCalendarSnapshot {
        val nationalYears = platformSnapshot ?: dates.map { it.year }.distinct().mapNotNull { year ->
            national.published(year, current)?.let { year to it }
        }.toMap()
        return CampusCalendarSnapshot(nationalYears, store.dates(campusId, dates, current))
    }

    fun published(year: Int): NationalCalendarPublicYear? = national.published(year)
}

open class CampusCalendarQueryService(
    private val access: CampusCalendarAccess,
    private val organization: CampusCalendarOrganization,
    private val store: CampusCalendarStore,
    private val facts: CampusCalendarFacts,
    private val platformNational: NationalCalendarPublicReader,
    private val transactions: TransactionOperations,
) {
    @Transactional("tenantTransactionManager", readOnly = true)
    open fun list(principal: AccountPrincipal, includeAuditOnly: Boolean): List<CampusCalendarSelectable> {
        val scope = access.scope(principal)
        val mayViewDeleted = includeAuditOnly && scope.all && scope.has(CALENDAR_LOGS)
        return organization.campuses(mayViewDeleted).filter { scope.includes(it.campusId) }
            .mapNotNull { campus ->
                val canRead = scope.has(CALENDAR_READ) && campus.lifecycle != CampusCalendarLifecycle.DELETED
                val canManage = scope.canManage && campus.lifecycle == CampusCalendarLifecycle.ACTIVE
                val canReadLogs = scope.has(CALENDAR_LOGS)
                if (!canRead && !canManage && !canReadLogs) null else CampusCalendarSelectable(
                    campus.campusId, campus.name, campus.lifecycle, canRead, canManage, canReadLogs,
                )
            }
    }

    open fun national(principal: AccountPrincipal, year: Int): PublishedNationalCalendar {
        access.scope(principal).require(CALENDAR_READ)
        val published = platformNational.published(year)
        return PublishedNationalCalendar(year, published != null, published?.publishedAt, published?.year?.days.orEmpty())
    }

    open fun detail(principal: AccountPrincipal, campusId: Long, day: LocalDate): CampusCalendarDetail {
        requireReadable(principal, campusId)
        val national = readNationalYears(listOf(day.year))
        return checkNotNull(transactions.execute {
            val snapshot = facts.snapshot(campusId, listOf(day), platformSnapshot = national)
            CampusCalendarDetail(
                snapshot.fact(day),
                publication(day.year, snapshot.national[day.year]),
                snapshot.campus[day]?.revision,
            )
        })
    }

    open fun range(
        principal: AccountPrincipal,
        campusId: Long,
        from: LocalDate,
        to: LocalDate,
        state: CalendarDateState?,
        type: CalendarDateType?,
        source: CalendarDateSource?,
    ): CampusCalendarRange {
        requireReadable(principal, campusId)
        validateCalendarRange(from, to, MAX_CALENDAR_QUERY_DATES)
        val dates = from.datesUntil(to.plusDays(1)).toList()
        val national = readNationalYears((from.year..to.year).toList())
        return checkNotNull(transactions.execute {
            rangeWithin(campusId, dates, state, type, source, national)
        })
    }

    private fun rangeWithin(
        campusId: Long,
        dates: List<LocalDate>,
        state: CalendarDateState?,
        type: CalendarDateType?,
        source: CalendarDateSource?,
        national: Map<Int, NationalCalendarPublicYear>,
    ): CampusCalendarRange {
        val snapshot = facts.snapshot(campusId, dates, platformSnapshot = national)
        val days = dates.map(snapshot::fact).filter {
            (state == null || it.effective.state == state) &&
                (type == null || it.effective.type == type) &&
                (source == null || it.effective.source == source)
        }
        return CampusCalendarRange(
            days,
            (dates.first().year..dates.last().year).map { publication(it, snapshot.national[it]) },
            CalendarDateSummary(
                days.groupingBy { it.effective.state }.eachCount(),
                days.groupingBy { it.effective.type }.eachCount(),
            ),
        )
    }

    @Transactional("tenantTransactionManager", readOnly = true)
    open fun logs(principal: AccountPrincipal, campusId: Long, filter: CampusCalendarAuditFilter): CampusCalendarAuditPage {
        val scope = access.scope(principal)
        scope.require(CALENDAR_LOGS)
        val campus = access.campus(scope, campusId)
        if (campus.lifecycle == CampusCalendarLifecycle.DELETED && !scope.all) throw CampusCalendarAccessException()
        return store.logs(campusId, filter)
    }

    @Transactional("tenantTransactionManager", readOnly = true)
    open fun requireReadable(principal: AccountPrincipal, campusId: Long) {
        val scope = access.scope(principal)
        scope.require(CALENDAR_READ)
        if (access.campus(scope, campusId).lifecycle == CampusCalendarLifecycle.DELETED) throw CampusCalendarAccessException()
    }

    private fun readNationalYears(years: Collection<Int>): Map<Int, NationalCalendarPublicYear> =
        years.mapNotNull { year -> platformNational.published(year)?.let { year to it } }.toMap()

    private fun publication(year: Int, published: NationalCalendarPublicYear?) =
        CalendarYearPublication(year, published != null, published?.publishedAt)
}
