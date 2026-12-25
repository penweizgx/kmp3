package com.kmpc.orgstructure.domain.calendar.v2

import com.kmpc.platform.domain.requireInvariant
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

enum class NationalCalendarYearState { UNIMPORTED, DRAFT, PUBLISHED }

data class NationalCalendarDraftRow(val date: LocalDate, val type: CalendarDateType, val holidayName: String?)

enum class NationalCalendarDraftIssue { WRONG_YEAR, DUPLICATE_DATE, INVALID_TYPE, MISSING_HOLIDAY_NAME }

data class NationalCalendarDraftError(val rowNumber: Int, val issue: NationalCalendarDraftIssue)

class InvalidNationalCalendarDraftException(val errors: List<NationalCalendarDraftError>) :
    RuntimeException("国家日历草稿有 ${errors.size} 处校验错误")

class NationalCalendarRevisionConflictException(val currentRevision: Long?) :
    RuntimeException("国家日历年度修订已变化")

class NationalCalendarYearInPastException : RuntimeException("国家日历所属年度已结束")

class NationalCalendarYear private constructor(
    val year: Int,
    val state: NationalCalendarYearState,
    val revision: Long?,
    val publishedRevision: Long?,
    val publishedAt: Instant?,
    private val definitions: Map<LocalDate, CalendarDateDefinition>,
) {
    val days: List<NationalCalendarDraftRow>
        get() = definitions.map { (date, definition) -> NationalCalendarDraftRow(date, definition.type, definition.description) }

    fun replaceDraft(expectedRevision: Long?, rows: List<NationalCalendarDraftRow>): NationalCalendarYear {
        verifyRevision(expectedRevision)
        val replacement = validateDraft(year, rows)
        if (state != NationalCalendarYearState.UNIMPORTED && replacement == definitions) return this
        return NationalCalendarYear(year, NationalCalendarYearState.DRAFT, (revision ?: 0) + 1, publishedRevision, publishedAt, replacement)
    }

    fun publish(expectedRevision: Long, publishedAt: Instant): NationalCalendarYear {
        requireInvariant(state == NationalCalendarYearState.DRAFT, "仅待发布的国家日历可发布")
        verifyRevision(expectedRevision)
        val newRevision = expectedRevision + 1
        return NationalCalendarYear(year, NationalCalendarYearState.PUBLISHED, newRevision, newRevision, publishedAt, definitions)
    }

    fun canMaintain(at: Instant): Boolean = year >= at.atOffset(ZoneOffset.ofHours(8)).year

    fun requireMaintainable(at: Instant) {
        if (!canMaintain(at)) throw NationalCalendarYearInPastException()
    }

    fun draftPreviewFacts(): List<CalendarDateFact> {
        requireInvariant(state == NationalCalendarYearState.DRAFT, "仅待发布的国家日历可生成发布预览")
        val nationalDays = days.associateBy { it.date }
        val firstDate = LocalDate.of(year, 1, 1)
        val lastDate = LocalDate.of(year, 12, 31)
        return generateSequence(firstDate) { date -> date.plusDays(1).takeIf { it <= lastDate } }
            .map { date ->
                val naturalType = when (date.dayOfWeek) {
                    DayOfWeek.SATURDAY, DayOfWeek.SUNDAY -> CalendarDateType.WEEKEND
                    else -> CalendarDateType.WEEKDAY
                }
                val national = nationalDays[date]?.let { CalendarDateDefinition(it.type, it.holidayName) }
                CalendarDateFact(date, CalendarDateDefinition(naturalType), national, null)
            }
            .toList()
    }

    internal fun publishedDefinition(date: LocalDate): CalendarDateDefinition? =
        if (state == NationalCalendarYearState.PUBLISHED) definitions[date] else null

    private fun verifyRevision(expectedRevision: Long?) {
        if (expectedRevision != revision) throw NationalCalendarRevisionConflictException(revision)
    }

    companion object {
        fun unimported(year: Int): NationalCalendarYear {
            requireInvariant(year in 1000..9999, "国家日历年度超出日期存储范围：$year")
            return NationalCalendarYear(year, NationalCalendarYearState.UNIMPORTED, null, null, null, emptyMap())
        }

        fun restore(
            year: Int,
            state: NationalCalendarYearState,
            revision: Long,
            rows: List<NationalCalendarDraftRow>,
            publishedRevision: Long?,
            publishedAt: Instant?,
        ): NationalCalendarYear {
            check(state != NationalCalendarYearState.UNIMPORTED && revision > 0) { "无效的国家日历持久状态" }
            return NationalCalendarYear(year, state, revision, publishedRevision, publishedAt, validateDraft(year, rows))
        }

        private fun validateDraft(
            year: Int,
            rows: List<NationalCalendarDraftRow>,
        ): Map<LocalDate, CalendarDateDefinition> {
            val seen = mutableSetOf<LocalDate>()
            val errors = buildList {
                rows.forEachIndexed { index, row ->
                    val rowNumber = index + 1
                    if (row.date.year != year) add(NationalCalendarDraftError(rowNumber, NationalCalendarDraftIssue.WRONG_YEAR))
                    if (!seen.add(row.date)) add(NationalCalendarDraftError(rowNumber, NationalCalendarDraftIssue.DUPLICATE_DATE))
                    if (row.type.source != CalendarDateSource.NATIONAL) {
                        add(NationalCalendarDraftError(rowNumber, NationalCalendarDraftIssue.INVALID_TYPE))
                    }
                    if (row.holidayName.isNullOrBlank()) {
                        add(NationalCalendarDraftError(rowNumber, NationalCalendarDraftIssue.MISSING_HOLIDAY_NAME))
                    }
                }
            }
            if (errors.isNotEmpty()) throw InvalidNationalCalendarDraftException(errors)
            return rows.sortedBy { it.date }.associate { it.date to CalendarDateDefinition(it.type, it.holidayName?.trim()) }
        }
    }
}
