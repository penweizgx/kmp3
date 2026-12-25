package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.orgstructure.application.command.NationalCalendarYearService
import com.kmpc.orgstructure.application.command.NationalCalendarPublicationService
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateType
import com.kmpc.orgstructure.domain.calendar.v2.InvalidNationalCalendarDraftException
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarDraftRow
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarRevisionConflictException
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYearInPastException
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYearNotDraftException
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarYearState
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.AfterEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

@SpringBootTest(classes = [
    AcademicTermRepositoryIntegrationTest.TestApplication::class,
    NationalCalendarYearIntegrationTest.ClockConfig::class,
])
class NationalCalendarYearIntegrationTest {
    @TestConfiguration
    class ClockConfig {
        @Bean
        @Primary
        fun nationalCalendarYearTestClock() = TestClock()
    }

    class TestClock : Clock() {
        var now: Instant = Instant.parse("2026-10-01T00:00:00Z")

        override fun instant(): Instant = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = Clock.fixed(now, zone)
    }

    @Autowired private lateinit var clock: TestClock
    @Autowired private lateinit var years: NationalCalendarYearService
    @Autowired private lateinit var publications: NationalCalendarPublicationService
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var transactions: PlatformTransactionManager

    private val reservedYears = mutableSetOf<Long>()

    @AfterEach
    fun cleanReservedYears() {
        clock.now = Instant.parse("2026-10-01T00:00:00Z")
        reservedYears.forEach { id ->
            jdbc.update("delete from p_outbox_event where event_type = ? and aggregate_id = ?", PUBLISHED_EVENT, id.toString())
            jdbc.update("delete from p_national_calendar_publication_preview where calendar_year_id = ?", id)
            jdbc.update("delete from p_national_calendar_publication_audit where calendar_year_id = ?", id)
            jdbc.update("delete from p_national_calendar_draft_audit where calendar_year_id = ?", id)
            jdbc.update("delete from p_national_calendar_day where calendar_year_id = ?", id)
            jdbc.update("delete from p_national_calendar_year where id = ?", id)
            jdbc.update("delete from p_national_calendar_guard where id = ?", id)
        }
    }

    @Test
    fun `国家年度跨租户同源 整年替换校验及回滚保留旧数据`() {
        val year = reserve(9891)
        assertEquals(NationalCalendarYearState.UNIMPORTED, years.findYear(year).state)
        val original = holiday(year, 1)
        val replacement = holiday(year, 2)
        TenantContext.runWith(TestTenants.ORG_A) { replaceDraft(year, null, listOf(original)) }
        TenantContext.runWith(TestTenants.ORG_B) { assertEquals(listOf(original), years.findYear(year).days) }

        assertFailsWith<InvalidNationalCalendarDraftException> {
            replaceDraft(year, 1, listOf(replacement, replacement))
        }
        assertEquals(listOf(original), years.findYear(year).days)
        assertEquals(1L, years.findYear(year).revision)
        assertEquals(1L, auditCount(year))

        TransactionTemplate(transactions).apply {
            isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
        }.executeWithoutResult { status ->
            replaceDraft(year, 1, listOf(replacement))
            assertEquals(listOf(replacement), years.findYear(year).days)
            assertEquals(2L, auditCount(year))
            status.setRollbackOnly()
        }
        assertEquals(listOf(original), years.findYear(year).days)
        assertEquals(1L, years.findYear(year).revision)
        assertEquals(1L, auditCount(year))

        replaceDraft(year, 1, listOf(replacement))
        assertEquals(listOf(replacement), years.findYear(year).days)
        assertEquals(2L, years.findYear(year).revision)
        assertFailsWith<NationalCalendarRevisionConflictException> { publications.preview(year, 1, ACTOR_ACCOUNT_ID) }
        assertEquals(NationalCalendarYearState.DRAFT, years.findYear(year).state)
    }

    @Test
    fun `中国元旦关闭当年发布入口且保留旧正式版本和草稿`() {
        val year = reserve(9881)
        clock.now = Instant.parse("9881-12-31T15:59:58Z")
        replaceDraft(year, null, emptyList())
        val preview = publications.preview(year, 1, ACTOR_ACCOUNT_ID)
        val receipt = publications.confirm(year, preview.previewToken, true, ACTOR_ACCOUNT_ID)
        val published = years.findYear(year)
        assertEquals(NationalCalendarYearState.PUBLISHED, published.state)
        assertEquals(2L, published.publishedRevision)
        assertEquals(emptyList(), published.days)
        assertEquals(2L, receipt.revision)
        replaceDraft(year, 2, listOf(holiday(year, 1)))
        val pending = publications.preview(year, 3, ACTOR_ACCOUNT_ID)

        clock.now = Instant.parse("9881-12-31T16:00:00Z")
        assertFailsWith<NationalCalendarYearInPastException> { replaceDraft(year, 3, emptyList()) }
        assertFailsWith<NationalCalendarYearInPastException> { publications.preview(year, 3, ACTOR_ACCOUNT_ID) }
        assertFailsWith<NationalCalendarYearInPastException> { publications.confirm(year, pending.previewToken, true, ACTOR_ACCOUNT_ID) }
        val lockedDraft = years.findYear(year)
        assertEquals(false, years.canMaintain(lockedDraft))
        assertEquals(2L, lockedDraft.publishedRevision)
        assertEquals(3L, lockedDraft.revision)
        assertEquals(listOf(holiday(year, 1)), lockedDraft.days)
        assertEquals(1L, publicationAuditCount(year))
        assertEquals(1L, outboxEventCount(year))
    }

    @Test
    fun `并发首次导入和并发发布各只提交一次`() {
        val year = reserve(9892)
        val imports = race { attempt -> replaceDraft(year, null, listOf(holiday(year, attempt))) }
        assertEquals(1, imports.count { it.isSuccess })
        val importConflict = assertIs<NationalCalendarRevisionConflictException>(imports.single { it.isFailure }.exceptionOrNull())
        assertEquals(1L, importConflict.currentRevision)
        val winningDraft = imports.single { it.isSuccess }.getOrThrow().days
        assertEquals(winningDraft, years.findYear(year).days)

        val previews = listOf(
            publications.preview(year, 1, ACTOR_ACCOUNT_ID),
            publications.preview(year, 1, ACTOR_ACCOUNT_ID),
        )
        val attempts = race { attempt ->
            publications.confirm(year, previews[attempt - 1].previewToken, true, ACTOR_ACCOUNT_ID)
        }
        assertEquals(1, attempts.count { it.isSuccess })
        assertIs<NationalCalendarYearNotDraftException>(attempts.single { it.isFailure }.exceptionOrNull())
        val winningReceipt = attempts.single { it.isSuccess }.getOrThrow()
        val publication = years.findYear(year)
        assertEquals(NationalCalendarYearState.PUBLISHED, publication.state)
        assertEquals(2L, publication.revision)
        assertEquals(winningDraft, publication.days)
        val winnerIndex = attempts.indexOfFirst { it.isSuccess }
        assertEquals(winningReceipt, publications.confirm(year, previews[winnerIndex].previewToken, true, ACTOR_ACCOUNT_ID))
        assertEquals(1L, publicationAuditCount(year))
        assertEquals(1L, outboxEventCount(year))
    }

    @Test
    fun `发布状态审计凭证回执和平台事件加入同一事务`() {
        val year = reserve(9877)
        replaceDraft(year, null, listOf(holiday(year, 1)))
        val preview = publications.preview(year, 1, ACTOR_ACCOUNT_ID)

        TransactionTemplate(transactions).apply {
            isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
        }.executeWithoutResult { status ->
            assertEquals(2L, publications.confirm(year, preview.previewToken, true, ACTOR_ACCOUNT_ID).revision)
            status.setRollbackOnly()
        }

        assertEquals(NationalCalendarYearState.DRAFT, years.findYear(year).state)
        assertEquals(0L, publicationAuditCount(year))
        assertEquals(0L, outboxEventCount(year))
        assertEquals(2L, publications.confirm(year, preview.previewToken, true, ACTOR_ACCOUNT_ID).revision)
        assertEquals(1L, publicationAuditCount(year))
        assertEquals(1L, outboxEventCount(year))
    }

    @Test
    fun `不同年度并发首次导入空草稿和并发重导均可完成`() {
        val annualYears = listOf(reserve(9893), reserve(9894))
        race { attempt -> replaceDraft(annualYears[attempt - 1], null, emptyList()) }
            .forEach { assertEquals(1L, it.getOrThrow().revision) }
        race { attempt ->
            val year = annualYears[attempt - 1]
            replaceDraft(year, 1, listOf(holiday(year, 1)))
        }.forEach { assertEquals(2L, it.getOrThrow().revision) }
        annualYears.forEach { assertEquals(listOf(holiday(it, 1)), years.findYear(it).days) }
    }

    private fun reserve(year: Int): Int {
        val id = year.toLong()
        val guardCount = jdbc.queryForObject(
            "select count(*) from p_national_calendar_guard where id = ?", Long::class.javaObjectType, id,
        )
        assertEquals(0L, guardCount, "测试年份 $year 已被占用")
        val annualCount = jdbc.queryForObject(
            "select count(*) from p_national_calendar_year where id = ?", Long::class.javaObjectType, id,
        )
        assertEquals(0L, annualCount, "测试年份 $year 已被占用")
        reservedYears.add(id)
        return year
    }

    private fun holiday(year: Int, day: Int) =
        NationalCalendarDraftRow(LocalDate.of(year, 1, day), CalendarDateType.NATIONAL_HOLIDAY, "测试节日")

    private fun replaceDraft(year: Int, revision: Long?, rows: List<NationalCalendarDraftRow>) =
        years.replaceDraft(year, revision, rows, actorAccountId = ACTOR_ACCOUNT_ID)

    private fun auditCount(year: Int) = jdbc.queryForObject(
        "select count(*) from p_national_calendar_draft_audit where calendar_year_id = ?", Long::class.javaObjectType, year,
    )

    private fun publicationAuditCount(year: Int) = jdbc.queryForObject(
        "select count(*) from p_national_calendar_publication_audit where calendar_year_id = ?",
        Long::class.javaObjectType,
        year,
    )

    private fun outboxEventCount(year: Int) = jdbc.queryForObject(
        "select count(*) from p_outbox_event where event_type = ? and aggregate_id = ?",
        Long::class.javaObjectType,
        PUBLISHED_EVENT,
        year.toString(),
    )

    private fun <T> race(action: (Int) -> T): List<Result<T>> {
        val start = CountDownLatch(1)
        val ready = CountDownLatch(2)
        return Executors.newFixedThreadPool(2).use { pool ->
            val attempts = (1..2).map { attempt ->
                pool.submit(Callable {
                    ready.countDown()
                    check(start.await(5, TimeUnit.SECONDS))
                    runCatching { action(attempt) }
                })
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            attempts.map { it.get(20, TimeUnit.SECONDS) }
        }
    }

    private companion object {
        const val ACTOR_ACCOUNT_ID = 7_300_000_001L
        const val PUBLISHED_EVENT = "NationalCalendarYearPublishedEvt"
    }
}
