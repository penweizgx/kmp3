package com.kmpc.orgstructure.domain.calendar.v2

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CampusCalendarTest {
    @Test
    fun `范围与离散选日跨年取交集 再依据操作前有效状态和星期筛选`() {
        val first = LocalDate.of(2027, 12, 31)
        val second = first.plusDays(1)
        val selection = CampusCalendarSelection(
            from = first, to = second.plusDays(1),
            dates = listOf(second, first, first, first.minusDays(1)),
            weekdays = setOf(DayOfWeek.FRIDAY, DayOfWeek.SATURDAY),
            effectiveStates = setOf(CalendarDateState.NORMAL),
        )
        val national = NationalCalendarYear.unimported(2028).replaceDraft(
            null, listOf(NationalCalendarDraftRow(second, CalendarDateType.NATIONAL_MAKEUP_WORKDAY, "模拟补班")),
        ).publish(1, Instant.EPOCH)
        val snapshot = CampusCalendarSnapshot(mapOf(2028 to NationalCalendarPublicYear(national, Instant.EPOCH)), emptyMap())
        val replacement = CampusCalendarDefinition(CalendarDateType.WINTER_BREAK, null)
        val candidates = selection.candidates()
        val plan = planCampusCalendarChange(snapshot, selection, candidates, replacement)
        assertEquals(listOf(first, second), candidates)
        assertEquals(candidates, plan.selectedDates)
        assertEquals(CalendarDateType.NATIONAL_MAKEUP_WORKDAY, plan.changes.last().before.effective.type)
        assertEquals(CalendarDateType.WINTER_BREAK, plan.changes.last().after.effective.type)
        assertEquals(listOf(first), plan.historicalDates(second))
    }

    @Test
    fun `删除日历定义回落到自然层 零定义跳过且无需历史确认`() {
        val leap = LocalDate.of(2028, 2, 29)
        val earlier = leap.minusDays(1)
        val snapshot = CampusCalendarSnapshot(
            emptyMap(),
            mapOf(leap to CampusCalendarDayVersion(2, CampusCalendarDefinition(CalendarDateType.SPRING_BREAK, null))),
        )
        val selection = CampusCalendarSelection(dates = listOf(leap, earlier))
        val plan = planCampusCalendarChange(snapshot, selection, selection.candidates(), null)
        assertEquals(listOf(earlier), plan.skippedDates)
        assertEquals(listOf(leap), plan.changes.map { it.date })
        assertEquals(listOf(leap), plan.historicalDates(leap.plusDays(1)))
        assertFalse(plan.changes.single().after.isWeekend)
        assertEquals(CalendarDateSource.NATURAL, plan.changes.single().after.effective.source)
        assertNull(plan.changes.single().after.campus)
        assertNotNull(plan.changes.single().before.campus)
    }

    @Test
    fun `拒绝反向区间 超量候选及没有备注的指定日`() {
        val start = LocalDate.of(2028, 1, 1)
        assertFailsWith<InvalidCampusCalendarException> {
            CampusCalendarSelection(from = start, to = start.minusDays(1)).candidates()
        }
        val limit = assertFailsWith<InvalidCampusCalendarException> {
            CampusCalendarSelection(from = start, to = start.plusDays(366)).candidates()
        }
        assertEquals("SELECTION_TOO_LARGE", limit.reason)
        assertEquals("definition.remark", assertFailsWith<InvalidCampusCalendarException> {
            CampusCalendarDefinition(CalendarDateType.DESIGNATED_NORMAL_DAY, "   ").normalize()
        }.field)
        assertEquals("说明", CampusCalendarDefinition(CalendarDateType.DESIGNATED_NORMAL_DAY, " 说明 ").normalize().remark)
    }
}
