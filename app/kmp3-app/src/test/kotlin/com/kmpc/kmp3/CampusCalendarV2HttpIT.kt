package com.kmpc.kmp3

import com.kmpc.contracts.port.AttendanceCalendarWritePort
import com.kmpc.contracts.vo.DayType
import com.kmpc.kmp3.support.AttendanceHttpWorld
import com.kmpc.kmp3.support.expectStatus
import com.kmpc.kmp3.support.json
import com.kmpc.kmp3.support.jsonInt
import com.kmpc.kmp3.support.jsonList
import com.kmpc.kmp3.support.jsonText
import com.kmpc.platform.persistence.tenant.TenantContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate
import java.time.YearMonth
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@SpringBootTest(properties = ["kmp.calendar.v2.enabled=true", "kmp.calendar.national-publication.enabled=true"])
@AutoConfigureMockMvc
class CampusCalendarV2HttpIT {
    @Autowired private lateinit var mvc: MockMvc
    @Autowired private lateinit var dataSource: DataSource
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var transactions: PlatformTransactionManager
    @Autowired private lateinit var attendanceCalendar: AttendanceCalendarWritePort

    private lateinit var world: AttendanceHttpWorld
    private val reservedYears = mutableSetOf<Int>()
    private val campusPath get() = "$ORG/v2/campuses/${world.campusId}"

    @BeforeEach
    fun provision() {
        world = AttendanceHttpWorld(mvc, dataSource)
        world.provision("校历组合根验证", "主校区", "第二校区", "日历用班级", studentNames = listOf("日历验收学生"), prepareAttendanceDay = false)
    }

    @AfterEach
    fun cleanup() {
        try {
            reservedYears.forEach { year ->
                val predicate = "event_type = 'NationalCalendarYearPublishedEvt' and aggregate_id = ?"
                jdbc.update("delete from p_consumed_event where event_id in (select event_id from p_outbox_event where $predicate)", year.toString())
                jdbc.update("delete from p_outbox_event where $predicate", year.toString())
                listOf("publication_preview", "publication_audit", "draft_audit", "day").forEach { table ->
                    jdbc.update("delete from p_national_calendar_$table where calendar_year_id = ?", year)
                }
                jdbc.update("delete from p_national_calendar_year where id = ?", year)
                jdbc.update("delete from p_national_calendar_guard where id = ?", year)
            }
        } finally {
            world.cleanup()
        }
    }

    @Test
    fun `国家发布及再次发布即时更新校区和考勤并使旧筛选预览失效`() {
        val year = 9876
        reserveYear(year)
        reserveYear(year - 1)
        val date = "$year-01-01"
        val previous = "${year - 1}-12-31"
        val platformYear = "/api/platform/calendar/national/years/$year"
        assertEquals("WEEKEND", dayType(date))
        assertEquals(DayType.HOLIDAY, attendanceType(date))

        world.postJson(
            "$platformYear/draft",
            json("expectedRevision" to null, "days" to listOf(mapOf(
                "date" to date, "type" to "NATIONAL_MAKEUP_WORKDAY", "holidayName" to "联调补班",
            ))),
            world.operatorToken,
        ).expectStatus(200)
        assertEquals("false", get("$ORG/v2/national/years/$year").jsonText("$.data.published"))
        assertTrue(get("$ORG/v2/national/years/$year").jsonList("$.data.days").isEmpty())
        assertEquals("WEEKEND", dayType(date))
        val filtered = post(
            "$campusPath/changes/preview",
            json(
                "action" to "SET",
                "selection" to mapOf("from" to previous, "to" to date, "effectiveStates" to listOf("REST")),
                "definition" to mapOf("type" to "WINTER_BREAK"),
            ),
        ).expectStatus(200)
        assertTrue(filtered.jsonList("$.data.selectedDates").contains(date))

        val nationalPreview = world.postJson(
            "$platformYear/publication/preview", json("expectedRevision" to "1"), world.operatorToken,
        ).expectStatus(200).jsonText("$.data.previewToken")
        world.postJson(
            "$platformYear/publication/confirm",
            json("previewToken" to nationalPreview, "publishConfirmed" to true),
            world.operatorToken,
        ).expectStatus(200)
        assertEquals("NATIONAL_MAKEUP_WORKDAY", dayType(date))
        assertEquals("true", get("$campusPath/days/$date").jsonText("$.data.fact.isWeekend"))
        assertEquals(DayType.ADJUSTED_WORKDAY, attendanceType(date))
        val legacy = "$ORG/campuses/${world.campusId}"
        assertTrue(get("$legacy/months/$year-01/attendance-days").jsonList("$.data.days").contains(date))
        assertEquals(
            "PREVIEW_STALE",
            confirm(filtered.jsonText("$.data.previewToken"), 400).jsonText("$.data.reason"),
        )

        val changed = confirm(preview("SET", listOf(previous, date, date), "WINTER_BREAK").jsonText("$.data.previewToken"))
        assertEquals(2, changed.jsonInt("$.data.changedCount"))
        assertEquals("WINTER_BREAK", dayType(date))
        assertEquals(DayType.CAMPUS_HOLIDAY, attendanceType(date))
        assertFalse(get("$legacy/months/$year-01/attendance-days").jsonList("$.data.days").contains(date))
        assertEquals(2, get("$campusPath/days?from=$previous&to=$date&type=WINTER_BREAK").jsonInt("$.data.summary.byType.WINTER_BREAK"))
        val batch = changed.jsonText("$.data.batchId")
        assertEquals(2, get("$campusPath/logs?batchId=$batch").jsonList("$.data.items").size)
        val oldWrite = post("$legacy/overrides", json("fromDate" to date, "toDate" to date, "type" to "CAMPUS_WORKDAY"))
            .expectStatus(400)
        assertEquals("LEGACY_CALENDAR_WRITE_DISABLED", oldWrite.jsonText("$.data.reason"))

        confirm(preview("DELETE", listOf(date)).jsonText("$.data.previewToken"))
        assertEquals("NATIONAL_MAKEUP_WORKDAY", dayType(date))
        assertEquals(DayType.ADJUSTED_WORKDAY, attendanceType(date))

        val originalPublication = get("$ORG/v2/national/years/$year")
        world.postJson(
            "$platformYear/draft", json("expectedRevision" to "2", "days" to emptyList<Any>()), world.operatorToken,
        ).expectStatus(200)
        val unchanged = get("$ORG/v2/national/years/$year")
        assertEquals(originalPublication.jsonText("$.data.publishedAt"), unchanged.jsonText("$.data.publishedAt"))
        assertEquals(originalPublication.jsonList("$.data.days"), unchanged.jsonList("$.data.days"))
        assertEquals("NATIONAL_MAKEUP_WORKDAY", dayType(date))
        assertEquals(DayType.ADJUSTED_WORKDAY, attendanceType(date))
        val replacement = world.postJson(
            "$platformYear/publication/preview", json("expectedRevision" to "3"), world.operatorToken,
        ).expectStatus(200).jsonText("$.data.previewToken")
        val revised = world.postJson(
            "$platformYear/publication/confirm",
            json("previewToken" to replacement, "publishConfirmed" to true),
            world.operatorToken,
        ).expectStatus(200)
        assertEquals("4", revised.jsonText("$.data.revision"))
        val after = get("$ORG/v2/national/years/$year")
        assertEquals("true", after.jsonText("$.data.published"))
        assertTrue(after.jsonList("$.data.days").isEmpty())
        assertEquals("WEEKEND", dayType(date))
        assertEquals(DayType.HOLIDAY, attendanceType(date))
        val logs = world.getJson(
            "/api/platform/calendar/national/logs?date=$date&action=PUBLISH", world.operatorToken,
        ).expectStatus(200)
        assertEquals("2", logs.jsonText("$.data.total"))
        assertEquals("联调补班", logs.jsonText("$.data.items[0].daysBefore[0].holidayName"))
        assertTrue(logs.jsonList("$.data.items[0].daysAfter").isEmpty())
    }

    @Test
    fun `历史确认和生命周期保护校区定义 审计随稳定校区编号保留`() {
        val year = 1896
        reserveYear(year)
        val date = "$year-02-29"
        world.getJson("$campusPath/days/$date", world.noPermissionToken, world.tenantId).expectStatus(403)
        val otherTenant = world.onboard("隔离对照机构", world.operatorToken).tenantId
        world.awaitTenantActive(otherTenant)
        world.getJson("$campusPath/days/$date", world.operatorToken, otherTenant).expectStatus(403)
        world.postJson(
            "$campusPath/changes/preview", change("SET", listOf(date), "WINTER_BREAK"), world.operatorToken, world.tenantId,
        ).expectStatus(403)

        val historic = preview("SET", listOf(date), "WINTER_BREAK")
        assertEquals("true", historic.jsonText("$.data.historyConfirmationRequired"))
        val token = historic.jsonText("$.data.previewToken")
        assertEquals("HISTORY_CONFIRMATION_REQUIRED", confirm(token, 400).jsonText("$.data.reason"))
        val receipt = confirm(token, reason = "补录旧纸质校历")
        val batch = receipt.jsonText("$.data.batchId")
        assertEquals("补录旧纸质校历", get("$campusPath/logs?date=$date&batchId=$batch").jsonText("$.data.items[0].operationReason"))

        val next = preview("SET", listOf(date), "AUTUMN_BREAK").jsonText("$.data.previewToken")
        val lifecycle = "/api/org/campuses/${world.campusId}/lifecycle"
        post(lifecycle, json("active" to false)).expectStatus(200)
        assertEquals("WINTER_BREAK", dayType(date))
        assertEquals("CAMPUS_INACTIVE", confirm(next, 400, "核对旧校历").jsonText("$.data.reason"))
        post("$campusPath/changes/preview", change("DELETE", listOf(date))).expectStatus(400)
        post(lifecycle, json("active" to true)).expectStatus(200)
        confirm(preview("DELETE", listOf(date)).jsonText("$.data.previewToken"), reason = "核对旧校历")
        assertEquals("WEEKEND", dayType(date))

        TenantContext.runWithoutRouting {
            jdbc.update("update t_org_node_${world.tenantId} set opt_deleted = 1 where id = ?", world.campusId)
        }
        world.getJson("$campusPath/days/$date", world.campusAdminToken, world.tenantId).expectStatus(403)
        assertEquals(2, get("$campusPath/logs?date=$date").jsonList("$.data.items").size)
        assertEquals("补录旧纸质校历", get("$campusPath/logs?batchId=$batch").jsonText("$.data.items[0].operationReason"))
    }

    @Test
    fun `已有考勤记录不阻止历史校区维护且维护不改写考勤记录`() {
        val day = world.pastAttendanceDay
        val date = day.toString()
        val student = world.studentIds.single()
        if (!attendanceType(date).isAttendanceDay()) {
            val workday = post(
                "$campusPath/changes/preview",
                json(
                    "action" to "SET",
                    "selection" to mapOf("dates" to listOf(date)),
                    "definition" to mapOf("type" to "DESIGNATED_NORMAL_DAY", "remark" to "补录工作日"),
                ),
            ).expectStatus(200)
            confirm(workday.jsonText("$.data.previewToken"), reason = "核对原校历")
        }

        world.change(student, "SUPPLEMENT", date = day, reason = "补录到校").expectStatus(200)
        val before = attendanceEvidence(student, day)
        assertEquals("PRESENT", before["result"])
        val preview = preview("SET", listOf(date), "WINTER_BREAK")
        confirm(preview.jsonText("$.data.previewToken"), reason = "补录校区寒假")
        assertEquals(DayType.CAMPUS_HOLIDAY, attendanceType(date))
        assertEquals(before, attendanceEvidence(student, day))
    }

    private fun attendanceEvidence(student: Long, date: LocalDate): Map<String, Any?> = TenantContext.runWithoutRouting {
        jdbc.queryForMap(
            "select result, opt_version from t_attendance_day_${world.tenantId} where student_id = ? and attendance_date = ?",
            student,
            date,
        )
    }

    private fun reserveYear(year: Int) {
        assertEquals(0L, jdbc.queryForObject("select count(*) from p_national_calendar_guard where id = ?", Long::class.javaObjectType, year))
        reservedYears += year
    }

    private fun get(path: String) = world.getJson(path, world.campusAdminToken, world.tenantId).expectStatus(200)
    private fun post(path: String, body: String) = world.postJson(path, body, world.campusAdminToken, world.tenantId)
    private fun dayType(date: String) = get("$campusPath/days/$date").jsonText("$.data.fact.effective.type")

    private fun attendanceType(date: String): DayType {
        val day = LocalDate.parse(date)
        return TenantContext.runWith(world.tenantId) {
            checkNotNull(TransactionTemplate(transactions).execute {
                attendanceCalendar.lockYears(listOf(day.year))
                attendanceCalendar.currentMonth(world.campusId, YearMonth.from(day)).single { it.date == day }.type
            })
        }
    }

    private fun change(action: String, days: List<String>, type: String? = null) =
        json("action" to action, "selection" to mapOf("dates" to days), "definition" to type?.let { mapOf("type" to it) })

    private fun preview(action: String, days: List<String>, type: String? = null) =
        post("$campusPath/changes/preview", change(action, days, type)).expectStatus(200)

    private fun confirm(token: String, status: Int = 200, reason: String? = null) =
        post(
            "$campusPath/changes/confirm",
            json("previewToken" to token, "overwriteConfirmed" to true, "historyConfirmed" to (reason != null), "operationReason" to reason),
        ).expectStatus(status)

    private companion object {
        const val ORG = "/api/org/calendar"
    }
}
