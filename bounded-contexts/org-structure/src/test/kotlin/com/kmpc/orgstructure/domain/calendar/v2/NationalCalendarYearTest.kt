package com.kmpc.orgstructure.domain.calendar.v2

import com.kmpc.platform.domain.InvariantViolationException
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class NationalCalendarYearTest {
    @Test
    fun `一次返回错年 重复 非法类型和空名称 原草稿仍完整`() {
        val original = holiday(LocalDate.of(2024, 2, 29))
        val draft = NationalCalendarYear.unimported(2024).replaceDraft(null, listOf(original))
        val malformed = listOf(
            holiday(LocalDate.of(2025, 1, 1)),
            original,
            original.copy(type = CalendarDateType.WEEKEND, holidayName = "  "),
        )

        val error = assertFailsWith<InvalidNationalCalendarDraftException> { draft.replaceDraft(1, malformed) }
        assertEquals(
            listOf(
                NationalCalendarDraftError(1, NationalCalendarDraftIssue.WRONG_YEAR),
                NationalCalendarDraftError(3, NationalCalendarDraftIssue.DUPLICATE_DATE),
                NationalCalendarDraftError(3, NationalCalendarDraftIssue.INVALID_TYPE),
                NationalCalendarDraftError(3, NationalCalendarDraftIssue.MISSING_HOLIDAY_NAME),
            ),
            error.errors,
        )
        assertEquals(listOf(original), draft.days)
        assertEquals(1L, draft.revision)
    }

    @Test
    fun `相同定义重导保持修订 新定义整体替换并使旧预览失效`() {
        val first = holiday(LocalDate.of(2024, 1, 1))
        val second = holiday(LocalDate.of(2024, 1, 2))
        val draft = NationalCalendarYear.unimported(2024).replaceDraft(null, listOf(first, second))
        assertSame(draft, draft.replaceDraft(1, listOf(second, first.copy(holidayName = "  测试节日  "))))

        val replacement = draft.replaceDraft(1, listOf(second))
        assertEquals(listOf(second), replacement.days)
        val stale = assertFailsWith<NationalCalendarRevisionConflictException> { replacement.publish(1, Instant.EPOCH) }
        assertEquals(2L, stale.currentRevision)
    }

    @Test
    fun `已发布空年度可基于原修订建立草稿并再次发布`() {
        val unimported = NationalCalendarYear.unimported(2000)
        assertNull(unimported.revision)
        assertFailsWith<InvariantViolationException> { unimported.publish(1, Instant.EPOCH) }

        val publication = unimported.replaceDraft(null, emptyList()).publish(1, Instant.EPOCH)
        assertEquals(NationalCalendarYearState.PUBLISHED, publication.state)
        assertEquals(2L, publication.revision)
        assertEquals(emptyList(), publication.days)
        assertSame(publication, publication.replaceDraft(2, emptyList()))
        val reimported = publication.replaceDraft(2, listOf(holiday(LocalDate.of(2000, 1, 1))))
        assertEquals(NationalCalendarYearState.DRAFT, reimported.state)
        assertEquals(2L, reimported.publishedRevision)
        assertEquals(Instant.EPOCH, reimported.publishedAt)
        val republished = reimported.publish(3, Instant.EPOCH.plusSeconds(1))
        assertEquals(4L, republished.publishedRevision)
        assertEquals(Instant.EPOCH.plusSeconds(1), republished.publishedAt)
        assertFailsWith<InvariantViolationException> { publication.publish(2, Instant.EPOCH) }
    }

    private fun holiday(date: LocalDate) = NationalCalendarDraftRow(date, CalendarDateType.NATIONAL_HOLIDAY, "测试节日")
}
