package com.kmpc.kmp3

import com.jayway.jsonpath.JsonPath
import com.kmpc.kmp3.support.AttendanceHttpWorld
import com.kmpc.kmp3.support.expectStatus
import com.kmpc.kmp3.support.jsonInt
import com.kmpc.kmp3.support.jsonList
import com.kmpc.kmp3.support.jsonText
import com.kmpc.orgstructure.application.command.NationalCalendarYearService
import com.kmpc.orgstructure.application.command.NationalCalendarPublicationService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest
@AutoConfigureMockMvc
class NationalCalendarDraftHttpIT {
    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var dataSource: DataSource
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var years: NationalCalendarYearService
    @Autowired private lateinit var publications: NationalCalendarPublicationService

    private lateinit var world: AttendanceHttpWorld
    private lateinit var token: String
    private var actorAccountId: Long = 0
    private var reservedYear: Int? = null

    @BeforeEach
    fun createAccount() {
        world = AttendanceHttpWorld(mockMvc, dataSource)
        val phone = AttendanceHttpWorld.nextPhone()
        actorAccountId = world.register(phone)
        token = world.login(phone)
    }

    @AfterEach
    fun cleanFixture() {
        try {
            reservedYear?.let { year ->
                jdbc.update(
                    "delete from p_consumed_event where event_id in " +
                        "(select event_id from p_outbox_event where event_type = ? and aggregate_id = ?)",
                    PUBLISHED_EVENT,
                    year.toString(),
                )
                jdbc.update("delete from p_outbox_event where event_type = ? and aggregate_id = ?", PUBLISHED_EVENT, year.toString())
                jdbc.update("delete from p_national_calendar_publication_preview where calendar_year_id = ?", year)
                jdbc.update("delete from p_national_calendar_publication_audit where calendar_year_id = ?", year)
                jdbc.update("delete from p_national_calendar_draft_audit where calendar_year_id = ?", year)
                jdbc.update("delete from p_national_calendar_day where calendar_year_id = ?", year)
                jdbc.update("delete from p_national_calendar_year where id = ?", year)
                jdbc.update("delete from p_national_calendar_guard where id = ?", year)
            }
        } finally {
            world.cleanup()
        }
    }

    @Test
    fun `国家草稿仅平台权限可读写 老租户日历不返回草稿`() {
        val year = reserve(9895)
        val url = "$PATH/$year"
        val body = draft(null, day(year, 1, "新年"))
        world.getJson(url).expectStatus(401)
        world.postJson("$url/draft", body).expectStatus(401)
        world.getJson(url, token).expectStatus(403)
        world.postJson("$url/draft", body, token).expectStatus(403)

        world.grantPlatformOperator(actorAccountId)
        val tenant = world.onboard("国家日历权限测试机构", token).tenantId
        world.awaitTenantActive(tenant)
        world.getJson(url, token, asTenant = tenant).expectStatus(403)
        world.postJson("$url/draft", body, token, asTenant = tenant).expectStatus(403)

        val initial = world.getJson(url, token).expectStatus(200)
        assertEquals("UNIMPORTED", initial.jsonText("$.data.state"))
        val data = JsonPath.read<Map<String, Any?>>(initial.contentAsString, "$.data")
        assertTrue(data.containsKey("revision"))
        assertNull(data["revision"])
        assertTrue(initial.jsonList("$.data.days").isEmpty())

        assertEquals("DRAFT", world.postJson("$url/draft", body, token).expectStatus(200).jsonText("$.data.state"))
        assertEquals("新年", world.getJson(url, token).expectStatus(200).jsonText("$.data.days[0].holidayName"))
        val tenantRead = world.getJson("/api/org/calendar/national/years/$year", token, asTenant = tenant).expectStatus(200)
        assertEquals("false", tenantRead.jsonText("$.data.published"))
        assertTrue(tenantRead.jsonList("$.data.days").isEmpty())
    }

    @Test
    fun `整年校验和修订错误不改变定义及审计 同内容重导不登记`() {
        val year = reserve(9896)
        world.grantPlatformOperator(actorAccountId)
        val url = "$PATH/$year"

        val invalidYear = world.getJson("$PATH/0999", token).expectStatus(400)
        assertEquals(90001, invalidYear.jsonInt("$.code"))
        assertFieldErrors(invalidYear.contentAsString, "year")

        val malformed = world.postJson("$url/draft", "{", token).expectStatus(400)
        assertEquals(90002, malformed.jsonInt("$.code"))
        val missing = world.postJson("$url/draft", """{"days":{}}""", token).expectStatus(400)
        assertEquals(90001, missing.jsonInt("$.code"))
        assertFieldErrors(missing.contentAsString, "expectedRevision", "days")
        val wrongTypes = world.postJson(
            "$url/draft",
            """{"expectedRevision":1,"days":[{"date":"$year-02-30","type":0,"holidayName":false}]}""",
            token,
        ).expectStatus(400)
        assertFieldErrors(wrongTypes.contentAsString, "expectedRevision", "days[0].date", "days[0].type", "days[0].holidayName")
        val overlong = world.postJson("$url/draft", draft(null, day(year, 1, "节".repeat(21_846))), token).expectStatus(400)
        assertFieldErrors(overlong.contentAsString, "days[0].holidayName")

        val first = world.postJson("$url/draft", draft(null, day(year, 2, " 节日乙 "), day(year, 1, "节日甲")), token)
            .expectStatus(200)
        assertEquals("1", revision(first.contentAsString))
        assertEquals("$year-01-01", first.jsonText("$.data.days[0].date"))
        assertEquals("节日乙", first.jsonText("$.data.days[1].holidayName"))

        val same = world.postJson("$url/draft", draft("1", day(year, 1, "节日甲"), day(year, 2, "节日乙")), token)
            .expectStatus(200)
        assertEquals("1", revision(same.contentAsString))
        assertEquals(1L, auditCount(year))

        val oversizedPublication = world.postJson(
            "$url/draft",
            draft("1", day(year, 1, "节".repeat(11_000)), day(year, 2, "假".repeat(11_000))),
            token,
        ).expectStatus(400)
        assertFieldErrors(oversizedPublication.contentAsString, "days")
        assertEquals("1", revision(world.getJson(url, token).expectStatus(200).contentAsString))
        assertEquals(1L, auditCount(year))

        val badRows = world.postJson(
            "$url/draft",
            draft("1", day(year - 1, 1, "跨年"), day(year, 1, "首条"), day(year, 1, "重复", "WEEKDAY")),
            token,
        ).expectStatus(400)
        assertEquals(90001, badRows.jsonInt("$.code"))
        assertFieldErrors(badRows.contentAsString, "days[0].date", "days[2].date", "days[2].type")
        val stale = world.postJson("$url/draft", draft(null), token).expectStatus(400)
        assertEquals(90009, stale.jsonInt("$.code"))
        assertEquals("DRAFT_REVISION_CHANGED", stale.jsonText("$.data.reason"))
        assertEquals("1", JsonPath.read<Any>(stale.contentAsString, "$.data.currentRevision"))
        assertEquals(1L, auditCount(year))

        val replacement = world.postJson("$url/draft", draft("1"), token).expectStatus(200)
        assertEquals("2", revision(replacement.contentAsString))
        assertTrue(replacement.jsonList("$.data.days").isEmpty())
        val rows = jdbc.queryForList(
            """
            select actor_account_id, imported_at, revision_before, revision_after,
                json_length(days_before) as before_count, json_length(days_after) as after_count,
                json_unquote(json_extract(days_before, '$[0].holidayName')) as before_name,
                json_unquote(json_extract(days_after, '$[0].holidayName')) as after_name
            from p_national_calendar_draft_audit where calendar_year_id = ? order by revision_after
            """.trimIndent(),
            year,
        )
        assertEquals(2, rows.size)
        assertTrue(rows.all { it["actor_account_id"] == actorAccountId && it["imported_at"] != null })
        assertNull(rows[0]["revision_before"])
        assertNull(rows[0]["before_count"])
        assertEquals("节日甲", rows[0]["after_name"])
        assertEquals(1L, rows[1]["revision_before"])
        assertEquals(2L, rows[1]["revision_after"])
        assertEquals("节日甲", rows[1]["before_name"])
        assertEquals(0, (rows[1]["after_count"] as Number).toInt())
    }

    @Test
    fun `修订冲突明确返回 null 且已发布年度支持重导`() {
        val year = reserve(9897)
        world.grantPlatformOperator(actorAccountId)
        val url = "$PATH/$year"
        val stale = world.postJson("$url/draft", draft("1"), token).expectStatus(400)
        assertEquals(90009, stale.jsonInt("$.code"))
        val staleData = JsonPath.read<Map<String, Any?>>(stale.contentAsString, "$.data")
        assertTrue(staleData.containsKey("currentRevision"))
        assertNull(staleData["currentRevision"])
        assertEquals(0L, auditCount(year))

        world.postJson("$url/draft", draft(null), token).expectStatus(200)
        val preview = publications.preview(year, 1, actorAccountId)
        publications.confirm(year, preview.previewToken, true, actorAccountId)
        val published = world.getJson(url, token).expectStatus(200)
        assertEquals("PUBLISHED", published.jsonText("$.data.state"))
        assertEquals("2", published.jsonText("$.data.publishedRevision"))
        assertEquals("true", published.jsonText("$.data.canMaintain"))
        world.postJson("$url/draft", draft("2"), token).expectStatus(200)
        assertEquals(1L, auditCount(year))
        val revised = world.postJson(
            "$url/draft",
            """{"expectedRevision":"2","days":[{"date":"$year-01-01","type":"NATIONAL_HOLIDAY","holidayName":"元旦"}]}""",
            token,
        ).expectStatus(200)
        assertEquals("DRAFT", revised.jsonText("$.data.state"))
        assertEquals("3", revised.jsonText("$.data.revision"))
        assertEquals("2", revised.jsonText("$.data.publishedRevision"))
        assertEquals(published.jsonText("$.data.publishedAt"), revised.jsonText("$.data.publishedAt"))
        assertEquals(2L, auditCount(year))
    }

    @Test
    fun `发布HTTP入口默认启用且非平台账号返回403`() {
        val preview = world.postJson(
            "$PATH/9898/publication/preview",
            """{"expectedRevision":"1"}""",
            token,
        )
        preview.expectStatus(403)
        world.postJson(
            "$PATH/9898/publication/confirm",
            """{"previewToken":"opaque","publishConfirmed":true}""",
            token,
        ).expectStatus(403)
    }

    private fun reserve(year: Int): Int {
        for (table in listOf("p_national_calendar_year", "p_national_calendar_guard")) {
            assertEquals(0L, jdbc.queryForObject("select count(*) from $table where id = ?", Long::class.javaObjectType, year))
        }
        reservedYear = year
        return year
    }

    private fun auditCount(year: Int) = jdbc.queryForObject(
        "select count(*) from p_national_calendar_draft_audit where calendar_year_id = ?", Long::class.javaObjectType, year,
    )

    private fun assertFieldErrors(content: String, vararg fields: String) {
        val errors = JsonPath.read<Map<String, String>>(content, "$.data.fieldErrors")
        assertEquals(fields.toSet(), errors.keys)
    }

    private fun revision(content: String): Any = JsonPath.read(content, "$.data.revision")

    private fun draft(revision: String?, vararg days: String): String {
        val expected = revision?.let { "\"$it\"" } ?: "null"
        return """{"expectedRevision":$expected,"days":[${days.joinToString()}]}"""
    }

    private fun day(year: Int, date: Int, name: String, type: String = "NATIONAL_HOLIDAY") =
        """{"date":"$year-01-${date.toString().padStart(2, '0')}","type":"$type","holidayName":"$name"}"""

    private companion object {
        const val PATH = "/api/platform/calendar/national/years"
        const val PUBLISHED_EVENT = "NationalCalendarYearPublishedEvt"
    }
}
