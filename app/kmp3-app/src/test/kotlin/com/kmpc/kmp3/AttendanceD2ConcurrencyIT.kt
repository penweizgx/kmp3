package com.kmpc.kmp3

import com.jayway.jsonpath.JsonPath
import com.kmpc.identityaccess.application.role.DefineRoleHandler
import com.kmpc.kmp3.support.AttendanceHttpWorld
import com.kmpc.kmp3.support.AttendanceRegressionWorld
import com.kmpc.kmp3.support.expectStatus
import com.kmpc.kmp3.support.jsonInt
import com.kmpc.kmp3.support.jsonText
import com.kmpc.platform.testing.MySqlTestSupport
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc

/** 可在用例内拨动的时钟，仅用于跨午夜状态切换。 */
class MutableTestClock : Clock() {
    @Volatile private var current: Instant = Instant.now()
    override fun instant(): Instant = current
    override fun getZone(): ZoneId = ZoneId.of("UTC")
    override fun withZone(zone: ZoneId): Clock = this
    fun set(instant: Instant) { current = instant }
}

/** 校区跨午夜：同一日期在午夜前后必须由待签转为未处理缺勤，业务日随校区时区推进。 */
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Import(AttendanceCrossMidnightIT.ClockConfig::class)
class AttendanceCrossMidnightIT {
    class ClockConfig { @Bean fun mutableTestClock(): Clock = MutableTestClock() }

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var dataSource: DataSource
    @Autowired private lateinit var defineRoles: DefineRoleHandler
    @Autowired private lateinit var clock: MutableTestClock

    private lateinit var world: AttendanceRegressionWorld

    @BeforeAll
    fun provisionWorld() {
        clock.set(Instant.now())
        world = AttendanceRegressionWorld(mockMvc, dataSource, defineRoles)
        world.provision()
    }

    @AfterAll
    fun cleanWorld() {
        clock.set(Instant.now())
        if (::world.isInitialized) world.cleanup()
    }

    @Test
    fun `跨当地午夜同一日期从待签转为未处理缺勤`() {
        val date = world.base.today
        val admin = world.actors.getValue("admin")
        clock.set(date.atTime(23, 59, 59).atZone(SHANGHAI).toInstant())
        val token = world.base.login(admin.phone, AttendanceHttpWorld.TEST_PASSWORD)
        val beforeMidnight = world.base.roster(date = date, token = token).expectStatus(200)
        assertEquals(date.toString(), beforeMidnight.jsonText("$.data.today"))
        assertEquals("PENDING_SIGN_IN", statusOf(beforeMidnight, world.baselineSignInId))

        clock.set(date.atTime(23, 59, 59).atZone(SHANGHAI).toInstant().plusSeconds(2))
        val afterMidnight = world.base.roster(date = date, token = token).expectStatus(200)
        assertEquals(date.plusDays(1).toString(), afterMidnight.jsonText("$.data.today"), "午夜后业务日必须推进")
        assertEquals("UNHANDLED_ABSENCE", statusOf(afterMidnight, world.baselineSignInId))
    }

    private fun statusOf(response: MockHttpServletResponse, studentId: Long): Any? =
        JsonPath.read<List<Map<String, Any?>>>(response.contentAsString, "$.data.items")
            .single { it["studentId"].toString() == studentId.toString() }["status"]

    private companion object { val SHANGHAI: ZoneId = ZoneId.of("Asia/Shanghai") }
}

/** 真实事务下同日"日写"与"次日生效调班"并发：按实际先后顺序断言契约，不预设谁赢。 */
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AttendanceWriteTransferRaceIT {
    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var dataSource: DataSource
    @Autowired private lateinit var defineRoles: DefineRoleHandler

    private lateinit var world: AttendanceRegressionWorld

    @BeforeAll
    fun provisionWorld() {
        world = AttendanceRegressionWorld(mockMvc, dataSource, defineRoles)
        world.provision()
    }

    @AfterAll
    fun cleanWorld() {
        if (::world.isInitialized) world.cleanup()
    }

    @Test
    fun `同日签到与次日生效调班并发时按实际顺序满足契约`() {
        val today = world.base.today
        // 学生今天才入班：调班完整性窗口只剩今天，与并发签到直接竞争。
        val student = world.createStudent("并发竞争学生", from = today)
        val membershipId = MySqlTestSupport.queryStrings(dataSource,
            "select id from t_clazz_membership_${world.base.tenantId} where student_id=$student and valid_to is null").single().toLong()
        val ready = CountDownLatch(2)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val write = pool.submit<Pair<Int, String>> {
                ready.countDown(); release.await(10, TimeUnit.SECONDS)
                val response = world.base.change(student, "SIGN_IN")
                Pair(response.status, response.contentAsString)
            }
            val transfer = pool.submit<Pair<Int, Int>> {
                ready.countDown(); release.await(10, TimeUnit.SECONDS)
                val response = world.transferRequest(student, membershipId, world.base.clazzId, world.otherClazzId, today.plusDays(1))
                Pair(response.status, if (response.status == 200) 0 else response.jsonInt("$.code"))
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            release.countDown()
            val (writeStatus, writeBody) = write.get(20, TimeUnit.SECONDS)
            assertEquals(200, writeStatus, "日写必须成功，实际：$writeStatus $writeBody")
            val (transferStatus, transferCode) = transfer.get(20, TimeUnit.SECONDS)
            when (transferStatus) {
                200 -> Unit // 日写先提交：调班看到今天已到校。
                400 -> {
                    assertEquals(60001, transferCode, "被阻塞时必须是 60001，实际：$transferStatus/$transferCode")
                    // 现状已到校后同一调班必须成功，证明拒绝依据的是当时的日事实。
                    world.transferRequest(student, membershipId, world.base.clazzId, world.otherClazzId, today.plusDays(1)).expectStatus(200)
                }
                else -> error("调班出现契约外状态：HTTP $transferStatus / code $transferCode")
            }
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
        assertEquals(1, MySqlTestSupport.count(dataSource, "t_attendance_day_${world.base.tenantId}",
            "student_id = $student and attendance_date = '$today'"), "并发后该生今天只能有一条日事实")
        val rows = world.membershipRows(student)
        assertEquals(2, rows.size, "学生最终应恰有两条主班归属（源 + 目标）")
        assertEquals(today.toString(), rows.single { it.getValue("clazzId") == world.base.clazzId.toString() }.getValue("validTo"))
        assertEquals(today.plusDays(1).toString(),
            rows.single { it.getValue("clazzId") == world.otherClazzId.toString() }.getValue("validFrom"))
    }
}
