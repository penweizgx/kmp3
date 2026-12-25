package com.kmpc.kmp3

import com.jayway.jsonpath.JsonPath
import com.kmpc.kmp3.support.AttendanceHttpWorld
import com.kmpc.kmp3.support.expectStatus
import com.kmpc.kmp3.support.json
import com.kmpc.kmp3.support.jsonBoolean
import com.kmpc.kmp3.support.jsonInt
import com.kmpc.kmp3.support.jsonList
import com.kmpc.kmp3.support.jsonText
import java.time.LocalDate
import java.util.UUID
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
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get

/**
 * 有效请假的调整/销假/拆分/作废：真实 HTTP + 真实 MySQL。
 *
 * 使用组合根测试号段（`9100001~9199999`）自建独立租户，与在线演示租户 `9090004` 物理隔离，
 * `@AfterAll` 自清理，不影响正在运行的演示数据。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AttendanceD3LeaveMaintenanceIT {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var dataSource: DataSource

    private lateinit var world: AttendanceHttpWorld
    private lateinit var days: List<LocalDate>

    @BeforeAll
    fun provisionWorld() {
        world = AttendanceHttpWorld(mockMvc, dataSource)
        world.provision(
            tenantName = "考勤 D3 维护机构", campusName = "维修校区", otherCampusName = "对照校区",
            clazzDisplayName = "维护班", studentNames = listOf("维护甲", "维护乙", "维护丙"),
        )
        // 取未来连续四个工作日作为维护窗口，避免与"今天"的签到规则纠缠。
        days = generateSequence(world.today.plusDays(1)) { it.plusDays(1) }
            .filter { date -> world.roster(date = date).jsonBoolean("$.data.calendarDay.attendanceDay") }
            .take(4).toList()
        assertEquals(4, days.size, "需要至少四个未来应考勤日")
    }

    @AfterAll
    fun cleanWorld() {
        if (::world.isInitialized) world.cleanup()
    }

    @Test
    fun `调整区间只改目标记录并同步日认定`() {
        val student = world.studentIds[0]
        val record = register(student, days[0], days[2])
        val recordId = record.jsonText("$.data.recordId")
        val version = record.jsonText("$.data.version").toLong()
        val adjusted = post("/effective-leaves/$recordId/adjust", mapOf(
            "campusId" to world.campusId, "expectedVersion" to version, "reason" to "家长改为三天",
            "fromDate" to days[0].toString(), "toDate" to days[1].toString(), "commandId" to UUID.randomUUID().toString(),
        )).expectStatus(200)
        assertEquals(listOf(days[0].toString(), days[1].toString()), adjusted.jsonList("$.data.coveredDates").map { it.toString() })
        assertEquals("ON_LEAVE", statusOf(student, days[0]), "保留的覆盖日仍是请假")
        assertEquals("NOT_STARTED", statusOf(student, days[2]), "未来日期被移除覆盖后回到未开始")
        assertEquals(0L, query("t_effective_leave_coverage", "student_id = $student and coverage_date = '${days[2]}'"),
            "移除的覆盖日必须从覆盖表删除")
    }

    @Test
    fun `销假自返校日含当天清除覆盖并保留返校前`() {
        val student = world.studentIds[1]
        val recordId = register(student, days[0], days[3]).jsonText("$.data.recordId")
        val ended = post("/effective-leaves/$recordId/end", mapOf(
            "campusId" to world.campusId, "expectedVersion" to 0, "reason" to "提前复课",
            "returnDate" to days[1].toString(), "commandId" to UUID.randomUUID().toString(),
        )).expectStatus(200)
        assertEquals("ENDED", ended.jsonText("$.data.status"))
        assertEquals(listOf(days[0].toString()), ended.jsonList("$.data.keptDates").map { it.toString() })
        assertEquals(
            listOf(days[1], days[2], days[3]).map { it.toString() }.sorted(),
            ended.jsonList("$.data.clearedDates").map { it.toString() }.sorted(),
        )
        assertEquals("ON_LEAVE", statusOf(student, days[0]))
        assertEquals("NOT_STARTED", statusOf(student, days[1]), "返校日当天的覆盖必须清除")
        val second = post("/effective-leaves/$recordId/end", mapOf(
            "campusId" to world.campusId, "expectedVersion" to 1, "reason" to "重复销假",
            "returnDate" to days[2].toString(), "commandId" to UUID.randomUUID().toString(),
        ))
        assertEquals(400, second.status, "已结束的记录不能再销假")
    }

    @Test
    fun `拆分产出同源子记录且父子覆盖不重叠`() {
        val student = world.studentIds[2]
        val recordId = register(student, days[0], days[3]).jsonText("$.data.recordId")
        val split = post("/effective-leaves/$recordId/split", mapOf(
            "campusId" to world.campusId, "expectedVersion" to 0, "reason" to "跨月拆分",
            "splitDate" to days[2].toString(), "commandId" to UUID.randomUUID().toString(),
        )).expectStatus(200)
        val childId = split.jsonText("$.data.childRecordId")
        assertEquals("SPLIT", split.jsonText("$.data.status"))
        assertEquals(listOf(days[0].toString(), days[1].toString()), split.jsonList("$.data.coveredDates").map { it.toString() })
        val child = getJson("/effective-leaves/$childId", mapOf("campusId" to world.campusId.toString())).expectStatus(200)
        assertEquals("ACTIVE", child.jsonText("$.data.status"))
        assertEquals(recordId, child.jsonText("$.data.parentRecordId"))
        assertEquals(listOf(days[2].toString(), days[3].toString()), child.jsonList("$.data.coveredDates").map { it.toString() })
        assertEquals("ON_LEAVE", statusOf(student, days[1]))
        assertEquals("ON_LEAVE", statusOf(student, days[2]), "拆点当日归子记录，仍是请假")
    }

    @Test
    fun `作废清除整条覆盖并拒绝重复维护`() {
        val student = world.studentIds[0]
        val recordId = register(student, days[3], days[3], type = "PERSONAL_LEAVE").jsonText("$.data.recordId")
        val voided = post("/effective-leaves/$recordId/void", mapOf(
            "campusId" to world.campusId, "expectedVersion" to 0, "reason" to "录错作废",
            "commandId" to UUID.randomUUID().toString(),
        )).expectStatus(200)
        assertEquals("VOIDED", voided.jsonText("$.data.status"))
        assertEquals(listOf(days[3].toString()), voided.jsonList("$.data.clearedDates").map { it.toString() })
        assertEquals("NOT_STARTED", statusOf(student, days[3]))
        val again = post("/effective-leaves/$recordId/adjust", mapOf(
            "campusId" to world.campusId, "expectedVersion" to 1, "reason" to "再改",
            "fromDate" to days[3].toString(), "toDate" to days[3].toString(), "commandId" to UUID.randomUUID().toString(),
        ))
        assertEquals(400, again.status, "已作废记录不可再维护")
    }

    private fun register(student: Long, from: LocalDate, to: LocalDate, type: String = "SICK_LEAVE") =
        post("/effective-leaves/register", mapOf(
            "campusId" to world.campusId, "studentId" to student, "fromDate" to from.toString(), "toDate" to to.toString(),
            "type" to type, "reason" to "家长电话请假", "commandId" to UUID.randomUUID().toString(),
        )).expectStatus(200)

    private fun post(path: String, body: Map<String, Any?>) = world.postJson(
        "/api/attendance$path", json(body), world.campusAdminToken, world.tenantId,
    )

    private fun getJson(path: String, params: Map<String, String>) = world.getJson(
        "/api/attendance$path", world.campusAdminToken, world.tenantId, params = params,
    )

    private fun statusOf(student: Long, date: LocalDate): Any? =
        JsonPath.read<List<Map<String, Any?>>>(world.roster(date = date).expectStatus(200).contentAsString, "$.data.items")
            .single { it["studentId"].toString() == student.toString() }["status"]

    private fun query(table: String, where: String): Long =
        com.kmpc.platform.testing.MySqlTestSupport.count(dataSource, "${table}_${world.tenantId}", where)
}
