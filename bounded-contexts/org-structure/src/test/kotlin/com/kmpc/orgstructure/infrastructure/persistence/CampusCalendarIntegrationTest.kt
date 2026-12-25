package com.kmpc.orgstructure.infrastructure.persistence

import com.kmpc.contracts.port.AttendanceCalendarWritePort
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.contracts.vo.DayType
import com.kmpc.orgstructure.application.command.CampusCalendarChangeService
import com.kmpc.orgstructure.application.command.CampusCalendarConfirmation
import com.kmpc.orgstructure.application.command.CampusCalendarPreviewCommand
import com.kmpc.orgstructure.application.command.NationalCalendarPublicationService
import com.kmpc.orgstructure.application.command.NationalCalendarYearService
import com.kmpc.orgstructure.application.query.CALENDAR_DELETE
import com.kmpc.orgstructure.application.query.CALENDAR_LOGS
import com.kmpc.orgstructure.application.query.CALENDAR_READ
import com.kmpc.orgstructure.application.query.CALENDAR_SET
import com.kmpc.orgstructure.application.query.CALENDAR_TENANT_SCOPE
import com.kmpc.orgstructure.application.query.CAMPUS_LIFECYCLE
import com.kmpc.orgstructure.application.query.CampusCalendarQueryService
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateState
import com.kmpc.orgstructure.domain.calendar.v2.CalendarDateType
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAction
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarAuditFilter
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarConflictException
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarDefinition
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarLifecycle
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarRuleException
import com.kmpc.orgstructure.domain.calendar.v2.CampusCalendarSelection
import com.kmpc.orgstructure.domain.calendar.v2.NationalCalendarDraftRow
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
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
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest(
    classes = [AcademicTermRepositoryIntegrationTest.TestApplication::class, CampusCalendarIntegrationTest.ClockConfig::class],
    properties = ["kmp.calendar.v2.enabled=true"],
)
class CampusCalendarIntegrationTest {
    @Autowired private lateinit var commands: CampusCalendarChangeService
    @Autowired private lateinit var queries: CampusCalendarQueryService
    @Autowired private lateinit var attendance: AttendanceCalendarWritePort
    @Autowired private lateinit var years: NationalCalendarYearService
    @Autowired private lateinit var publications: NationalCalendarPublicationService
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var dataSource: DataSource
    @Autowired private lateinit var transactions: PlatformTransactionManager
    @Autowired private lateinit var clock: TestClock

    private val reservedYears = mutableSetOf<Int>()
    private var campusInserted = false

    @TestConfiguration
    class ClockConfig {
        @Bean
        @Primary
        fun campusCalendarIntegrationClock() = TestClock()
    }

    class TestClock : Clock() {
        @Volatile var now: Instant = Instant.parse("2026-01-01T00:00:00Z")
        override fun instant(): Instant = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = Clock.fixed(now, zone)
    }

    @BeforeEach
    fun prepare() {
        clock.now = Instant.parse("2026-01-01T00:00:00Z")
        MySqlTestSupport.ensureTenantClones(dataSource, TestTables.ORG_TEMPLATES + TestTables.OUTBOX_TENANT_TEMPLATES, listOf(TENANT))
        for (year in listOf(9874, 9875, 9876)) {
            assertEquals(0L, count("select count(*) from p_national_calendar_guard where id = ?", year))
            assertEquals(0L, count("select count(*) from p_national_calendar_year where id = ?", year))
            reservedYears += year
        }
        jdbc.update(
            "insert into t_org_node_$TENANT (id,org_node_type,node_name,opt_created_at,opt_modified_at) values (?,'CAMPUS',?,1,1)",
            CAMPUS, "日历集成测试校区",
        )
        campusInserted = true
    }

    @AfterEach
    fun clean() {
        if (campusInserted) {
            jdbc.update("delete from t_campus_calendar_preview_$TENANT where campus_id = ?", CAMPUS)
            jdbc.update("delete from t_campus_calendar_audit_$TENANT where campus_id = ?", CAMPUS)
            jdbc.update("delete from t_campus_calendar_day_$TENANT where campus_id = ?", CAMPUS)
            jdbc.update("delete from t_outbox_event_$TENANT where aggregate_id = ? and event_type = ?", CAMPUS.toString(), CAMPUS_EVENT)
            jdbc.update("delete from t_org_node_$TENANT where id = ?", CAMPUS)
        }
        for (year in reservedYears) {
            jdbc.update("delete from t_calendar_guard_$TENANT where id = ?", year)
            jdbc.update("delete from p_outbox_event where aggregate_id = ? and event_type = ?", year.toString(), NATIONAL_EVENT)
            jdbc.update("delete from p_national_calendar_publication_preview where calendar_year_id = ?", year)
            jdbc.update("delete from p_national_calendar_publication_audit where calendar_year_id = ?", year)
            jdbc.update("delete from p_national_calendar_draft_audit where calendar_year_id = ?", year)
            jdbc.update("delete from p_national_calendar_day where calendar_year_id = ?", year)
            jdbc.update("delete from p_national_calendar_year where id = ?", year)
            jdbc.update("delete from p_national_calendar_guard where id = ?", year)
        }
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TestTables.ORG_TEMPLATES)
    }

    @Test
    fun `跨年整批回滚 重试与备注变化的日志和事件保持原子`() = tenant {
        val last = LocalDate.of(9874, 12, 31)
        val first = last.plusDays(1)
        val selection = CampusCalendarSelection(from = last, to = first)
        val initial = commands.preview(principal, CAMPUS, set(selection, "停课"))
        val token = assertNotNull(initial.previewToken)
        transaction().executeWithoutResult { tx ->
            assertEquals(2, confirm(token).changedCount)
            assertEquals(2L, auditTotal())
            assertEquals(1L, events())
            tx.setRollbackOnly()
        }
        assertNull(queries.detail(principal, CAMPUS, last).definitionRevision)
        assertNull(queries.detail(principal, CAMPUS, first).definitionRevision)
        assertEquals(0L, auditTotal())
        assertEquals(0L, events())

        val completed = confirm(token)
        assertEquals(2, completed.changedCount)
        assertEquals(completed, confirm(token))
        assertEquals(2L, auditTotal())
        assertEquals(1L, events())
        val noOp = commands.preview(principal, CAMPUS, set(selection, "停课"))
        assertEquals(2, confirm(assertNotNull(noOp.previewToken)).skippedCount)
        assertEquals(2L, auditTotal())
        assertEquals(1L, events())
        val remarkOnly = commands.preview(principal, CAMPUS, set(selection, "更新说明"))
        assertEquals(listOf(last, first), remarkOnly.conflicts)
        assertEquals("OVERWRITE_CONFIRMATION_REQUIRED", assertFailsWith<CampusCalendarRuleException> {
            confirm(assertNotNull(remarkOnly.previewToken))
        }.reason)
        assertEquals(0, confirm(assertNotNull(remarkOnly.previewToken), overwrite = true).effectiveChangedCount)
        assertEquals(4L, auditTotal())
        assertEquals(1L, events())
        val page = queries.logs(principal, CAMPUS, logFilter(completed.batchId))
        assertEquals(2L, page.total)
        assertTrue(page.items.all { it.before == null && it.after?.remark == "停课" })
    }

    @Test
    fun `并发修订 组织停用与中国自然日切换都阻止过期确认`() = tenant {
        val day = LocalDate.of(9876, 1, 1)
        clock.now = Instant.parse("9876-01-01T15:59:55Z")
        val selection = CampusCalendarSelection(dates = listOf(day))
        val initial = commands.preview(principal, CAMPUS, set(selection, "校区放假"))
        val token = assertNotNull(initial.previewToken)
        assertFalse(initial.historyConfirmationRequired)
        clock.now = clock.now.plusSeconds(10)
        assertEquals("HISTORY_CHANGED", assertFailsWith<CampusCalendarConflictException> { confirm(token) }.reason)

        val historical = commands.preview(principal, CAMPUS, set(selection, "校区放假"))
        val other = commands.preview(principal, CAMPUS, set(selection, "不同定义"))
        assertTrue(historical.historyConfirmationRequired)
        val historicalToken = assertNotNull(historical.previewToken)
        assertEquals("HISTORY_CONFIRMATION_REQUIRED", assertFailsWith<CampusCalendarRuleException> {
            confirm(historicalToken)
        }.reason)
        assertEquals(CampusCalendarLifecycle.INACTIVE, commands.setActive(principal, CAMPUS, false).lifecycle)
        assertEquals(
            "CAMPUS_INACTIVE",
            assertFailsWith<CampusCalendarRuleException> { confirm(historicalToken, history = true, reason = "补录原因") }.reason,
        )
        assertEquals(CampusCalendarLifecycle.ACTIVE, commands.setActive(principal, CAMPUS, true).lifecycle)
        confirm(historicalToken, history = true, reason = "补录原因")
        assertEquals("PREVIEW_STALE", assertFailsWith<CampusCalendarConflictException> {
            confirm(assertNotNull(other.previewToken), history = true, reason = "补录原因")
        }.reason)
        val stored = queries.logs(principal, CAMPUS, logFilter()).items.single()
        assertEquals("校区放假", stored.after?.remark)
        assertEquals("补录原因", stored.operationReason)

        val staleDetail = set(selection, "重写").copy(checkDefinitionRevision = true)
        val stale = assertFailsWith<CampusCalendarConflictException> { commands.preview(principal, CAMPUS, staleDetail) }
        assertEquals("DETAIL_REVISION_CHANGED", stale.reason)
        assertEquals(1L, stale.currentRevision)
    }

    @Test
    fun `国家发布与校区写等待考勤共享锁 发布后同时更新两套读取`() {
        val date = LocalDate.of(9875, 1, 3)
        val year = date.year
        val month = YearMonth.from(date)
        val campusPreview = tenant {
            commands.preview(principal, CAMPUS, set(CampusCalendarSelection(dates = listOf(date)), "校区假日"))
        }
        years.replaceDraft(year, null, listOf(NationalCalendarDraftRow(date, CalendarDateType.NATIONAL_HOLIDAY, "国家假日")), ACTOR)
        val draft = publications.preview(year, 1, ACTOR)
        val fromNational = Callable { publications.confirm(year, draft.previewToken, true, ACTOR) }
        assertBlockedWhileAttendanceHolds(month, fromNational) {
            assertNull(tenant { queries.detail(principal, CAMPUS, date).fact.national })
        }
        tenant {
            assertEquals("PREVIEW_STALE", assertFailsWith<CampusCalendarConflictException> {
                confirm(assertNotNull(campusPreview.previewToken))
            }.reason)
            assertEquals(CalendarDateType.NATIONAL_HOLIDAY, queries.detail(principal, CAMPUS, date).fact.effective.type)
            transaction().executeWithoutResult {
                attendance.lockYears(listOf(year))
                assertEquals(DayType.HOLIDAY, attendance.currentMonth(CAMPUS, month).single { it.date == date }.type)
            }
        }
        val newPreview = tenant {
            commands.preview(principal, CAMPUS, set(CampusCalendarSelection(dates = listOf(date)), "校区假日"))
        }
        assertBlockedWhileAttendanceHolds(month, Callable {
            tenant { confirm(assertNotNull(newPreview.previewToken)) }
        }) {
            assertNull(tenant { queries.detail(principal, CAMPUS, date).fact.campus })
        }
        tenant {
            assertEquals(CalendarDateState.REST, queries.detail(principal, CAMPUS, date).fact.effective.state)
            transaction().executeWithoutResult {
                attendance.lockYears(listOf(year))
                assertEquals(DayType.CAMPUS_HOLIDAY, attendance.currentMonth(CAMPUS, month).single { it.date == date }.type)
            }
        }
    }

    @Test
    fun `考勤锁后当前读不用已经建立的 MySQL 可重复读快照`() {
        val date = LocalDate.of(9876, 1, 2)
        val campusDate = date.plusDays(1)
        val year = date.year
        val month = YearMonth.from(date)
        val selection = CampusCalendarSelection(dates = listOf(campusDate))
        tenant {
            val preview = commands.preview(principal, CAMPUS, set(selection, "原校园假日"))
            confirm(assertNotNull(preview.previewToken))
        }
        years.replaceDraft(year, null, listOf(NationalCalendarDraftRow(date, CalendarDateType.NATIONAL_HOLIDAY, "新发布")), ACTOR)
        val draft = publications.preview(year, 1, ACTOR)
        Executors.newSingleThreadExecutor().use { pool ->
            tenant {
                TransactionTemplate(transactions).apply {
                    isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
                }.executeWithoutResult {
                    assertNull(queries.detail(principal, CAMPUS, date).fact.national)
                    assertEquals(CalendarDateType.DESIGNATED_REST_DAY, queries.detail(principal, CAMPUS, campusDate).fact.effective.type)
                    pool.submit(Callable {
                        publications.confirm(year, draft.previewToken, true, ACTOR)
                        tenant {
                            val update = set(selection, "补班").copy(
                                definition = CampusCalendarDefinition(CalendarDateType.DESIGNATED_NORMAL_DAY, "补班"),
                            )
                            val preview = commands.preview(principal, CAMPUS, update)
                            confirm(assertNotNull(preview.previewToken), overwrite = true)
                        }
                    }).get(10, TimeUnit.SECONDS)
                    attendance.lockYears(listOf(year))
                    val calendar = attendance.currentMonth(CAMPUS, month).associateBy { day -> day.date }
                    assertEquals(DayType.HOLIDAY, calendar.getValue(date).type)
                    assertEquals(DayType.CAMPUS_WORKDAY, calendar.getValue(campusDate).type)
                }
            }
        }
    }

    private fun <T> assertBlockedWhileAttendanceHolds(month: YearMonth, work: Callable<T>, verifyPending: () -> Unit) {
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        Executors.newFixedThreadPool(2).use { pool ->
            val guard = pool.submit {
                tenant {
                    transaction().executeWithoutResult {
                        attendance.lockYears(listOf(month.year))
                        attendance.currentMonth(CAMPUS, month)
                        locked.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                }
            }
            try {
                assertTrue(locked.await(5, TimeUnit.SECONDS))
                val contender = pool.submit(Callable {
                    entered.countDown()
                    work.call()
                })
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertFailsWith<TimeoutException> { contender.get(300, TimeUnit.MILLISECONDS) }
                verifyPending()
                release.countDown()
                contender.get(10, TimeUnit.SECONDS)
            } finally {
                release.countDown()
                guard.get(10, TimeUnit.SECONDS)
            }
        }
    }

    private fun set(dates: CampusCalendarSelection, remark: String) = CampusCalendarPreviewCommand(
        CampusCalendarAction.SET, dates, CampusCalendarDefinition(CalendarDateType.DESIGNATED_REST_DAY, remark), false, null,
    )

    private fun confirm(token: String, overwrite: Boolean = false, history: Boolean = false, reason: String? = null) =
        commands.confirm(principal, CAMPUS, CampusCalendarConfirmation(token, overwrite, history, reason))

    private fun transaction() = TransactionTemplate(transactions).apply {
        isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
    }

    private fun events(): Long = count(
        "select count(*) from t_outbox_event_$TENANT where aggregate_id = ? and event_type = ?", CAMPUS.toString(), CAMPUS_EVENT,
    )

    private fun count(sql: String, vararg args: Any): Long =
        checkNotNull(jdbc.queryForObject(sql, Long::class.javaObjectType, *args))

    private fun auditTotal(): Long = queries.logs(principal, CAMPUS, logFilter()).total
    private fun logFilter(batch: Long? = null) = CampusCalendarAuditFilter(null, batch, null, null, null, null, 1, 20)
    private fun <T> tenant(action: () -> T): T = TenantContext.runWith(TENANT, action)

    private companion object {
        const val TENANT = TestTenants.ORG_A
        const val CAMPUS = 9_000_501_005_01L
        const val ACTOR = 7_300_000_021L
        const val CAMPUS_EVENT = "CampusEffectiveCalendarChangedEvt"
        const val NATIONAL_EVENT = "NationalCalendarYearPublishedEvt"
        val principal = AccountPrincipal(
            ACTOR, TENANT, 900_050_100_021L, "校区日历测试员",
            setOf(CALENDAR_TENANT_SCOPE, CALENDAR_READ, CALENDAR_SET, CALENDAR_DELETE, CALENDAR_LOGS, CAMPUS_LIFECYCLE),
            "campus-calendar-test",
        )
    }
}
