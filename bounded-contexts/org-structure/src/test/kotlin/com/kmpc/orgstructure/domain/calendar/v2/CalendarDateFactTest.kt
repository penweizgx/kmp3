package com.kmpc.orgstructure.domain.calendar.v2

import com.kmpc.platform.domain.InvariantViolationException
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CalendarDateFactTest {
    @Test
    fun `校区指定正常和休息日需要备注`() {
        assertFailsWith<InvariantViolationException> { CalendarDateDefinition(CalendarDateType.DESIGNATED_NORMAL_DAY) }
        assertFailsWith<InvariantViolationException> { CalendarDateDefinition(CalendarDateType.DESIGNATED_REST_DAY, "  ") }
        assertEquals(
            CalendarDateState.NORMAL,
            CalendarDateDefinition(CalendarDateType.DESIGNATED_NORMAL_DAY, "周末补课").state,
        )
    }

    @Test
    fun `国家草稿不可见 而发布后周末补班保留自然周末事实`() {
        val saturday = LocalDate.of(2026, 1, 3)
        val draft = NationalCalendarYear.unimported(2026).replaceDraft(
            null, listOf(NationalCalendarDraftRow(saturday, CalendarDateType.NATIONAL_MAKEUP_WORKDAY, "新年")),
        )

        val before = composeCalendarDate(saturday, draft, null)
        assertTrue(before.isWeekend)
        assertNull(before.national)
        assertEquals(CalendarDateState.REST, before.effective.state)

        val after = composeCalendarDate(saturday, draft.publish(1, Instant.EPOCH), null)
        assertTrue(after.isWeekend)
        assertEquals(CalendarDateType.WEEKEND, after.natural.type)
        assertEquals(CalendarDateSource.NATIONAL, after.effective.source)
        assertEquals(CalendarDateState.NORMAL, after.effective.state)
        assertEquals("新年", after.effective.description)
    }

    @Test
    fun `校区寒假与国家放假同为休息仍保留两层 删除定义后回到国家层`() {
        val monday = LocalDate.of(2026, 1, 5)
        val published = NationalCalendarYear.unimported(2026).replaceDraft(
            null, listOf(NationalCalendarDraftRow(monday, CalendarDateType.NATIONAL_HOLIDAY, "调控安排")),
        ).publish(1, Instant.EPOCH)
        val campus = CalendarDateDefinition(CalendarDateType.WINTER_BREAK)

        val withCampus = composeCalendarDate(monday, published, campus)
        assertFalse(withCampus.isWeekend)
        assertEquals(CalendarDateType.WEEKDAY, withCampus.natural.type)
        assertEquals(CalendarDateType.NATIONAL_HOLIDAY, withCampus.national?.type)
        assertEquals(CalendarDateState.REST, withCampus.effective.state)
        assertEquals(CalendarDateSource.CAMPUS, withCampus.effective.source)
        assertEquals(CalendarDateType.WINTER_BREAK, withCampus.effective.type)
        assertEquals(withCampus.national, composeCalendarDate(monday, published, null).effective)
    }
}
