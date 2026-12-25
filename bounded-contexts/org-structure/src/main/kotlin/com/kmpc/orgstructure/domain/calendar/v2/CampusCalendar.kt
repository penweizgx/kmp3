package com.kmpc.orgstructure.domain.calendar.v2

import com.kmpc.contracts.vo.CalendarDay
import com.kmpc.contracts.vo.DayType
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit

private const val MAX_MUTATION_DATES = 366
const val MAX_CALENDAR_QUERY_DATES = 732
const val MAX_CALENDAR_TEXT_BYTES = 1024

enum class CampusCalendarAction { SET, DELETE }
enum class CampusCalendarAuditAction { CREATE, UPDATE, DELETE }
enum class CampusCalendarLifecycle { ACTIVE, INACTIVE, DELETED }

data class CampusCalendarCampus(val campusId: Long, val name: String, val lifecycle: CampusCalendarLifecycle)

data class CampusCalendarDefinition(val type: CalendarDateType, val remark: String?) {
    fun normalize(): CampusCalendarDefinition {
        if (type.source != CalendarDateSource.CAMPUS) invalidCalendarField("definition.type", "请选择校区日期类型")
        val text = normalizeCalendarText(remark, "definition.remark")
        if (type in setOf(CalendarDateType.DESIGNATED_NORMAL_DAY, CalendarDateType.DESIGNATED_REST_DAY) && text == null) {
            invalidCalendarField("definition.remark", "指定正常日和指定休息日必须填写备注")
        }
        return copy(remark = text)
    }

    fun toDateDefinition(): CalendarDateDefinition = CalendarDateDefinition(type, remark)
}

data class CampusCalendarSelection(
    val from: LocalDate? = null,
    val to: LocalDate? = null,
    val dates: List<LocalDate>? = null,
    val weekdays: Set<DayOfWeek>? = null,
    val effectiveStates: Set<CalendarDateState>? = null,
) {
    fun candidates(): List<LocalDate> {
        if ((from == null) != (to == null)) invalidCalendarField("selection", "请同时填写开始和结束日期")
        val explicit = dates?.distinct()?.sorted()
        return when {
            from != null && to != null -> {
                validateCalendarRange(from, to)
                if (explicit == null) {
                    validateCalendarRange(from, to, MAX_MUTATION_DATES)
                    from.datesUntil(to.plusDays(1)).toList()
                } else {
                    explicit.filter { it in from..to }.also(::validateCandidateCount)
                }
            }
            explicit != null -> explicit.also(::validateCandidateCount)
            else -> invalidCalendarField("selection", "请选择日期范围或离散日期")
        }
    }

    fun matches(fact: CalendarDateFact): Boolean =
        (weekdays == null || fact.weekday in weekdays) &&
            (effectiveStates == null || fact.effective.state in effectiveStates)

    private fun validateCandidateCount(dates: List<LocalDate>) {
        if (dates.size > MAX_MUTATION_DATES) {
            throw InvalidCampusCalendarException("selection", "最多支持 366 个候选日期", "SELECTION_TOO_LARGE")
        }
    }
}

fun validateCalendarRange(from: LocalDate, to: LocalDate, maxDays: Int? = null) {
    if (to < from) invalidCalendarField("to", "结束日期不能早于开始日期")
    if (maxDays != null && ChronoUnit.DAYS.between(from, to) >= maxDays) {
        throw InvalidCampusCalendarException("to", "最多支持 ${maxDays} 个自然日", "SELECTION_TOO_LARGE")
    }
}

fun normalizeCalendarText(raw: String?, field: String): String? {
    val value = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
    if (value.toByteArray(Charsets.UTF_8).size > MAX_CALENDAR_TEXT_BYTES) {
        invalidCalendarField(field, "最多支持 1024 个 UTF-8 字节")
    }
    return value
}

class InvalidCampusCalendarException(val field: String, message: String, val reason: String? = null) : RuntimeException(message)
class CampusCalendarConflictException(val reason: String, val currentRevision: Long? = null) : RuntimeException(reason)
class CampusCalendarRuleException(val reason: String) : RuntimeException(reason)
class CampusCalendarAccessException : RuntimeException()

fun invalidCalendarField(field: String, message: String): Nothing = throw InvalidCampusCalendarException(field, message)

data class CampusCalendarDayVersion(val revision: Long, val definition: CampusCalendarDefinition?)

data class CampusCalendarSnapshot(
    val national: Map<Int, NationalCalendarPublicYear>,
    val campus: Map<LocalDate, CampusCalendarDayVersion>,
) {
    fun fact(date: LocalDate): CalendarDateFact =
        fact(date, campus[date]?.definition)

    fun fact(date: LocalDate, definition: CampusCalendarDefinition?): CalendarDateFact =
        composeCalendarDate(date, national[date.year]?.year, definition?.toDateDefinition())
}

data class NationalCalendarPublicYear(val year: NationalCalendarYear, val publishedAt: Instant?)

data class CampusCalendarChange(val date: LocalDate, val before: CalendarDateFact, val after: CalendarDateFact)

data class CampusCalendarPlan(
    val selectedDates: List<LocalDate>,
    val conflicts: List<LocalDate>,
    val changes: List<CampusCalendarChange>,
    val skippedDates: List<LocalDate>,
) {
    fun historicalDates(businessDate: LocalDate): List<LocalDate> = changes.map { it.date }.filter { it < businessDate }
}

fun planCampusCalendarChange(
    snapshot: CampusCalendarSnapshot,
    selection: CampusCalendarSelection,
    candidates: List<LocalDate>,
    replacement: CampusCalendarDefinition?,
): CampusCalendarPlan {
    val selected = candidates.map(snapshot::fact).filter(selection::matches)
    val changes = selected
        .filter { snapshot.campus[it.date]?.definition != replacement }
        .map { CampusCalendarChange(it.date, it, snapshot.fact(it.date, replacement)) }
    val changedDates = changes.mapTo(mutableSetOf()) { it.date }
    val conflicts = if (replacement == null) emptyList() else changes.filter { it.before.campus != null }.map { it.date }
    return CampusCalendarPlan(
        selected.map { it.date },
        conflicts,
        changes,
        selected.filterNot { it.date in changedDates }.map { it.date },
    )
}

fun CalendarDateFact.toLegacyDay(): CalendarDay {
    val type = when (effective.type) {
        CalendarDateType.WEEKDAY -> DayType.WORKING
        CalendarDateType.WEEKEND, CalendarDateType.NATIONAL_HOLIDAY -> DayType.HOLIDAY
        CalendarDateType.NATIONAL_MAKEUP_WORKDAY -> DayType.ADJUSTED_WORKDAY
        CalendarDateType.DESIGNATED_NORMAL_DAY -> DayType.CAMPUS_WORKDAY
        CalendarDateType.DESIGNATED_REST_DAY,
        CalendarDateType.WINTER_BREAK,
        CalendarDateType.SUMMER_BREAK,
        CalendarDateType.SPRING_BREAK,
        CalendarDateType.AUTUMN_BREAK -> DayType.CAMPUS_HOLIDAY
    }
    return CalendarDay(date, type, effective.description)
}

fun CalendarDateDefinition.toCampusDefinition(): CampusCalendarDefinition = CampusCalendarDefinition(type, description)

data class CampusCalendarPreviewResult(
    val previewToken: String?,
    val expiresAt: Instant?,
    val businessDate: LocalDate,
    val selectedDates: List<LocalDate>,
    val conflicts: List<LocalDate>,
    val changes: List<CampusCalendarChange>,
    val skippedDates: List<LocalDate>,
    val overwriteConfirmationRequired: Boolean,
    val historyConfirmationRequired: Boolean,
    val historicalDates: List<LocalDate>,
)

data class CampusCalendarReceipt(
    val batchId: Long?,
    val changedCount: Int,
    val skippedCount: Int,
    val effectiveChangedCount: Int,
)

data class CampusCalendarAudit(
    val id: Long,
    val campusId: Long,
    val campusName: String,
    val date: LocalDate,
    val batchId: Long,
    val actorId: Long,
    val occurredAt: Instant,
    val action: CampusCalendarAuditAction,
    val before: CampusCalendarDefinition?,
    val after: CampusCalendarDefinition?,
    val operationReason: String?,
)

data class CampusCalendarAuditFilter(
    val date: LocalDate?,
    val batchId: Long?,
    val actorId: Long?,
    val occurredFrom: Instant?,
    val occurredTo: Instant?,
    val action: CampusCalendarAuditAction?,
    val page: Int,
    val size: Int,
)

data class CampusCalendarAuditPage(val page: Int, val size: Int, val total: Long, val items: List<CampusCalendarAudit>)

data class CampusCalendarPreviewRecord(
    val tokenHash: String,
    val campusId: Long,
    val actorId: Long,
    val expiresAt: Instant,
    val action: CampusCalendarAction,
    val replacement: CampusCalendarDefinition?,
    val candidates: List<LocalDate>,
    val selectedDates: List<LocalDate>,
    val effectiveStates: Set<CalendarDateState>?,
    val weekdays: Set<DayOfWeek>?,
    val revisions: Map<LocalDate, Long>,
    val nationalRevisions: Map<Int, Long>,
    val historicalDates: List<LocalDate>,
    val receipt: CampusCalendarReceipt? = null,
    val confirmationFingerprint: String? = null,
)

interface CampusCalendarStore {
    fun dates(campusId: Long, dates: List<LocalDate>, current: Boolean): Map<LocalDate, CampusCalendarDayVersion>
    fun saveDefinitions(campusId: Long, revisions: Map<LocalDate, Long>, definition: CampusCalendarDefinition?)
    fun clearExpiredPreviews(campusId: Long, now: Instant)
    fun savePreview(preview: CampusCalendarPreviewRecord)
    fun preview(tokenHash: String, lock: Boolean = false): CampusCalendarPreviewRecord?
    fun completePreview(tokenHash: String, receipt: CampusCalendarReceipt, confirmationFingerprint: String)
    fun appendAudit(entry: CampusCalendarAudit)
    fun logs(campusId: Long, filter: CampusCalendarAuditFilter): CampusCalendarAuditPage
}

interface CampusCalendarOrganization {
    fun campuses(includeDeleted: Boolean = false): List<CampusCalendarCampus>
    fun campus(id: Long, lock: Boolean = false): CampusCalendarCampus?
    fun setActive(id: Long, active: Boolean): CampusCalendarCampus
}

interface NationalCalendarPublicReader {
    fun published(year: Int, current: Boolean = false): NationalCalendarPublicYear?
    fun lockSharedYears(years: Collection<Int>)
}
