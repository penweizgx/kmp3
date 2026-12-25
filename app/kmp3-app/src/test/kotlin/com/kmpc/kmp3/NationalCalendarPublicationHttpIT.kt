package com.kmpc.kmp3

import com.kmpc.kmp3.support.AttendanceHttpWorld
import com.kmpc.kmp3.support.expectStatus
import com.kmpc.kmp3.support.jsonInt
import com.kmpc.kmp3.support.jsonList
import com.kmpc.kmp3.support.jsonText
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
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@SpringBootTest(properties = ["kmp.calendar.national-publication.enabled=true"])
@AutoConfigureMockMvc
class NationalCalendarPublicationHttpIT {
    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var dataSource: DataSource
    @Autowired private lateinit var jdbc: JdbcTemplate

    private lateinit var world: AttendanceHttpWorld
    private lateinit var ownerToken: String
    private lateinit var otherToken: String
    private lateinit var ownerPhone: String
    private lateinit var otherPhone: String
    private var ownerAccountId: Long = 0
    private var otherAccountId: Long = 0
    private val reservedYears = mutableSetOf<Int>()

    @BeforeEach
    fun createPlatformAccounts() {
        world = AttendanceHttpWorld(mockMvc, dataSource)
        ownerPhone = AttendanceHttpWorld.nextPhone()
        ownerAccountId = world.register(ownerPhone)
        world.grantPlatformOperator(ownerAccountId)
        ownerToken = world.login(ownerPhone)

        otherPhone = AttendanceHttpWorld.nextPhone()
        otherAccountId = world.register(otherPhone)
        otherToken = world.login(otherPhone)
    }

    @AfterEach
    fun cleanFixtures() {
        try {
            reservedYears.forEach { year ->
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
    fun `发布预览按权限与操作者绑定 确认幂等且审计和Outbox各写一次`() {
        val year = reserve(9887)
        val url = "$PATH/$year"
        val draft = """{"expectedRevision":null,"days":[{"date":"$year-01-01","type":"NATIONAL_HOLIDAY","holidayName":"元旦"}]}"""

        world.postJson("$url/publication/preview", """{"expectedRevision":"1"}""").expectStatus(401)
        world.postJson("$url/publication/confirm", """{"previewToken":"opaque","publishConfirmed":true}""").expectStatus(401)
        world.postJson("$url/publication/preview", """{"expectedRevision":"1"}""", otherToken).expectStatus(403)
        world.postJson("$url/publication/confirm", """{"previewToken":"opaque","publishConfirmed":true}""", otherToken).expectStatus(403)

        val logs = "/api/platform/calendar/national/logs"
        world.getJson("$logs?year=$year").expectStatus(401)
        world.getJson("$logs?year=$year", otherToken).expectStatus(403)
        world.postJson("$url/draft", draft, ownerToken).expectStatus(200)
        val stale = world.postJson("$url/publication/preview", """{"expectedRevision":"2"}""", ownerToken)
            .expectStatus(400)
        assertEquals(90009, stale.jsonInt("$.code"))
        assertEquals("DRAFT_REVISION_CHANGED", stale.jsonText("$.data.reason"))

        val preview = world.postJson("$url/publication/preview", """{"expectedRevision":"1"}""", ownerToken)
            .expectStatus(200)
        assertEquals("DRAFT", preview.jsonText("$.data.state"))
        assertEquals("1", preview.jsonText("$.data.revision"))
        assertEquals(365, preview.jsonList("$.data.calendar").size)
        assertEquals(1, preview.jsonInt("$.data.specialDateCount"))
        val previewToken = preview.jsonText("$.data.previewToken")
        assertTrue(Regex("[A-Za-z0-9_-]{43}").matches(previewToken))

        // 用另一个平台管理员验证凭证绑定：先授平台权限，再通过登录后的账号身份发起确认。
        world.grantPlatformOperator(otherAccountId)
        otherToken = world.login(otherPhone)
        world.postJson(
            "$url/publication/confirm",
            confirm(previewToken, true),
            otherToken,
        ).expectStatus(403)

        val unconfirmed = world.postJson("$url/publication/confirm", confirm(previewToken, false), ownerToken)
            .expectStatus(400)
        assertEquals("PUBLISH_CONFIRMATION_REQUIRED", unconfirmed.jsonText("$.data.reason"))

        val receipt = world.postJson("$url/publication/confirm", confirm(previewToken, true), ownerToken).expectStatus(200)
        assertEquals("PUBLISHED", receipt.jsonText("$.data.state"))
        assertEquals("2", receipt.jsonText("$.data.revision"))
        val replay = world.postJson("$url/publication/confirm", confirm(previewToken, true), ownerToken).expectStatus(200)
        assertEquals(receipt.jsonText("$.data.publishedAt"), replay.jsonText("$.data.publishedAt"))
        val changed = world.postJson("$url/publication/confirm", confirm(previewToken, false), ownerToken).expectStatus(400)
        assertEquals("CONFIRMATION_INPUT_CHANGED", changed.jsonText("$.data.reason"))

        val filtered = world.getJson("$logs?date=$year-01-01&actorId=$ownerAccountId&size=1", ownerToken).expectStatus(200)
        assertEquals("2", filtered.jsonText("$.data.total"))
        assertEquals(2, filtered.jsonInt("$.data.totalPages"))
        assertEquals("PUBLISH", filtered.jsonText("$.data.items[0].action"))
        assertEquals("元旦", filtered.jsonText("$.data.items[0].daysAfter[0].holidayName"))
        assertEquals(
            "IMPORT",
            world.getJson("$logs?date=$year-01-01&size=1&page=2", ownerToken).expectStatus(200).jsonText("$.data.items[0].action"),
        )
        val ignored = world.getJson("$logs?year=$year&action=REIMPORT", ownerToken).expectStatus(200)
        assertEquals("0", ignored.jsonText("$.data.total"))
        assertTrue(ignored.jsonList("$.data.items").isEmpty())

        val storedHash = checkNotNull(
            jdbc.queryForObject(
                "select preview_token_hash from p_national_calendar_publication_preview where calendar_year_id = ?",
                String::class.java,
                year,
            ),
        )
        assertEquals(64, storedHash.length)
        assertNotEquals(previewToken, storedHash)
        assertEquals(
            1L,
            jdbc.queryForObject(
                "select count(*) from p_national_calendar_publication_audit where calendar_year_id = ? and actor_account_id = ?",
                Long::class.javaObjectType,
                year,
                ownerAccountId,
            ),
        )
        assertEquals(
            1L,
            jdbc.queryForObject(
                "select count(*) from p_outbox_event where event_type = ? and aggregate_id = ?",
                Long::class.javaObjectType,
                PUBLISHED_EVENT,
                year.toString(),
            ),
        )
        assertEquals(
            1,
            jdbc.queryForObject(
                "select json_length(days_snapshot) from p_national_calendar_publication_audit where calendar_year_id = ?",
                Int::class.javaObjectType,
                year,
            ),
        )
    }

    @Test
    fun `过期预览凭证不可确认`() {
        val year = reserve(9889)
        val url = "$PATH/$year"
        world.postJson("$url/draft", """{"expectedRevision":null,"days":[]}""", ownerToken).expectStatus(200)
        val preview = world.postJson("$url/publication/preview", """{"expectedRevision":"1"}""", ownerToken).expectStatus(200)
        val previewToken = preview.jsonText("$.data.previewToken")
        jdbc.update(
            "update p_national_calendar_publication_preview set expires_at = UTC_TIMESTAMP(6) - interval 1 second " +
                "where calendar_year_id = ?",
            year,
        )

        val expired = world.postJson("$url/publication/confirm", confirm(previewToken, true), ownerToken).expectStatus(400)
        assertEquals(90009, expired.jsonInt("$.code"))
        assertEquals("PREVIEW_EXPIRED", expired.jsonText("$.data.reason"))
        assertEquals(0L, jdbc.queryForObject(
            "select count(*) from p_national_calendar_publication_audit where calendar_year_id = ?",
            Long::class.javaObjectType,
            year,
        ))
    }

    @Test
    fun `过去年度平台接口只允许查询`() {
        val year = reserve(1882)
        val url = "$PATH/$year"
        val annual = world.getJson(url, ownerToken).expectStatus(200)
        assertEquals("false", annual.jsonText("$.data.canMaintain"))
        assertEquals("UNIMPORTED", annual.jsonText("$.data.state"))
        val closed = listOf(
            "$url/draft" to """{"expectedRevision":null,"days":[]}""",
            "$url/publication/preview" to """{"expectedRevision":"1"}""",
            "$url/publication/confirm" to confirm("opaque", true),
        )
        closed.forEach { (path, body) ->
            val response = world.postJson(path, body, ownerToken).expectStatus(400)
            assertEquals(90008, response.jsonInt("$.code"))
            assertEquals("NATIONAL_YEAR_IN_PAST", response.jsonText("$.data.reason"))
        }
    }

    private fun reserve(year: Int): Int {
        assertEquals(0L, jdbc.queryForObject("select count(*) from p_national_calendar_year where id = ?", Long::class.javaObjectType, year))
        assertEquals(0L, jdbc.queryForObject("select count(*) from p_national_calendar_guard where id = ?", Long::class.javaObjectType, year))
        reservedYears += year
        return year
    }

    private fun confirm(token: String, confirmed: Boolean) =
        """{"previewToken":"$token","publishConfirmed":$confirmed}"""

    private companion object {
        const val PATH = "/api/platform/calendar/national/years"
        const val PUBLISHED_EVENT = "NationalCalendarYearPublishedEvt"
    }
}
