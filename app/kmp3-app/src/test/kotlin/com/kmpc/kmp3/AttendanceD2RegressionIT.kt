package com.kmpc.kmp3

import com.jayway.jsonpath.JsonPath
import com.kmpc.identityaccess.application.role.DefineRoleHandler
import com.kmpc.kmp3.support.AttendanceRegressionWorld
import com.kmpc.kmp3.support.expectStatus
import com.kmpc.kmp3.support.json
import com.kmpc.kmp3.support.jsonBoolean
import com.kmpc.kmp3.support.jsonInt
import com.kmpc.kmp3.support.jsonList
import com.kmpc.kmp3.support.jsonText
import com.kmpc.platform.testing.MySqlTestSupport
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc

/** D2 回归：教师对象权的空月与越权、跨班审计筛选、调班后成功重放与撤权、单批权限拆分；全部走生产接线。 */
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class AttendanceD2RegressionIT {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var dataSource: DataSource
    @Autowired private lateinit var defineRoles: DefineRoleHandler

    private lateinit var world: AttendanceRegressionWorld
    private var auditStudentId = 0L
    private var replayStudentId = 0L
    private lateinit var auditTransferDate: LocalDate
    private val month get() = YearMonth.from(world.base.today)

    @BeforeAll
    fun provisionWorld() {
        world = AttendanceRegressionWorld(mockMvc, dataSource, defineRoles)
        world.provision()
        val today = world.base.today
        // 跨班审计：原班制造 3 条真实审计（签到 + 连续两次修正），调班后在新班补录。
        auditStudentId = world.createStudent("跨班审计学生", from = today.minusDays(6))
        auditTransferDate = today.minusDays(3)
        val originalDay = ensureAttendanceDay(today.minusDays(5))
        world.base.change(auditStudentId, "SUPPLEMENT", reason = "原班补录", date = originalDay).expectStatus(200)
        repeat(2) { index ->
            world.base.change(auditStudentId, "CORRECT", expectedVersion = index.toLong(),
                remark = "原班修正${index + 1}", reason = "跨班日志", date = originalDay).expectStatus(200)
        }
        // 补齐源班其余应考勤日，保证调班守卫合法；已有 PRESENT 的日期会被跳过，不影响上面的 3 条审计。
        world.completeThrough(auditStudentId, today.minusDays(6), auditTransferDate.minusDays(1))
        world.transfer(auditStudentId, world.otherClazzId, auditTransferDate).expectStatus(200)
        auditTransferDate.datesUntil(today).forEach { day -> supplement(world.otherClazzId, auditStudentId, day) }
        // 重放调班：原班事实齐备后今天调班，先写今天再搬走。
        replayStudentId = world.createStudent("重放调班学生", from = today.minusDays(5))
        world.completeThrough(replayStudentId, today.minusDays(5), today.minusDays(1))
    }

    @AfterAll
    fun cleanWorld() {
        if (::world.isInitialized) world.cleanup()
    }

    @Test
    @Order(1)
    fun `教师入班前空月返回空区间而无关学生与跨校区被拒且不泄漏`() {
        val teacher = world.actors.getValue("restrictedTeacher").token
        val empty = world.base.studentMonth(world.historyStudentId, world.emptyMonth, token = teacher).expectStatus(200)
        assertTrue(world.emptyMonth < YearMonth.from(world.earliestMembershipStart(world.historyStudentId)))
        assertTrue(empty.jsonList("$.data.days").isEmpty())
        assertTrue(empty.jsonList("$.data.authorizedRanges").isEmpty())
        assertEquals(0, empty.jsonInt("$.data.summary.expectedDays"))

        val foreign = world.base.studentMonth(world.foreignStudentId, month, token = teacher)
        assertEquals(403, foreign.status)
        assertEquals(403, foreign.jsonInt("$.code"))
        assertNull(JsonPath.read<Any?>(foreign.contentAsString, "$.data"))
        assertFalse(foreign.contentAsString.contains(world.foreignStudentId.toString()))

        val crossCampus = world.base.studentMonth(world.historyStudentId, month, campus = world.base.otherCampusId, token = teacher)
        assertEquals(403, crossCampus.status)
        assertNull(JsonPath.read<Any?>(crossCampus.contentAsString, "$.data"))
        assertFalse(crossCampus.contentAsString.contains(world.historyStudentId.toString()))
    }

    @Test
    @Order(2)
    fun `跨班学生的两班审计按clazzId筛选同时作用于count与分页`() {
        val from = auditTransferDate.minusDays(4)
        val to = world.base.today
        val all = world.base.history(auditStudentId, from, to, page = 1, size = 20).expectStatus(200)
        val allItems = JsonPath.read<List<Map<String, Any?>>>(all.contentAsString, "$.data.items")
        assertEquals(
            listOf(world.base.clazzId, world.otherClazzId),
            allItems.map { (it["clazzId"] as String).toLong() }.distinct().sorted(),
        )
        val total = all.jsonInt("$.data.total")

        // 逐页翻完筛选结果：count/分页/去重/不混班一起钉住。
        val collected = mutableListOf<Map<String, Any?>>()
        var page = 1
        var filteredTotal = -1
        var firstPageSize = -1
        while (true) {
            val response = world.base.history(auditStudentId, from, to, page = page, size = 2, clazz = world.base.clazzId).expectStatus(200)
            val current = response.jsonInt("$.data.total")
            if (filteredTotal < 0) {
                filteredTotal = current
                assertEquals((filteredTotal + 1) / 2, response.jsonInt("$.data.totalPages"), "totalPages 应按筛选后总量计算")
            } else {
                assertEquals(filteredTotal, current, "每页的 count 必须一致且是筛选后的总量")
            }
            val items = JsonPath.read<List<Map<String, Any?>>>(response.contentAsString, "$.data.items")
            if (page == 1) firstPageSize = items.size
            collected += items
            if (page >= response.jsonInt("$.data.totalPages")) break
            page += 1
        }
        assertTrue(filteredTotal >= 3 && filteredTotal < total, "clazzId 必须同时作用于总量：base=$filteredTotal all=$total")
        assertEquals(filteredTotal, collected.size, "翻完所有页应恰好覆盖筛选后的全部审计")
        assertEquals(2, firstPageSize, "size=2 时首页应满 2 条")
        assertTrue(collected.all { (it["clazzId"] as String).toLong() == world.base.clazzId }, "筛选结果不得混入新班审计")
        val ids = collected.map { it["eventId"] }
        assertEquals(ids.size, ids.distinct().size, "页间不得重复事件")

        val newClazz = world.base.history(auditStudentId, from, to, page = 1, size = 20, clazz = world.otherClazzId).expectStatus(200)
        val newItems = JsonPath.read<List<Map<String, Any?>>>(newClazz.contentAsString, "$.data.items")
        assertTrue(newItems.isNotEmpty())
        assertTrue(newItems.all { (it["clazzId"] as String).toLong() == world.otherClazzId })
        assertEquals(total, filteredTotal + newClazz.jsonInt("$.data.total"))
    }

    @Test
    @Order(3)
    fun `调班后原命令重放返回首次回执且不新增事实随后撤权撤任拒绝`() {
        val teacher = world.actors.getValue("revocationTeaching")
        val commandId = UUID.randomUUID()
        val first = world.base.change(replayStudentId, "SIGN_IN", commandId = commandId, token = teacher.token).expectStatus(200)
        val attendanceId = first.jsonText("$.data.attendanceId")
        val eventId = first.jsonText("$.data.eventId")
        assertEquals("0", first.jsonText("$.data.version"))
        val firstCounts = counts(commandId, attendanceId, eventId)
        assertEquals(Triple(1L, 1L, 1L), firstCounts, "首写应为该日 1 条日事实、1 条审计、1 条命令回执")

        world.transfer(replayStudentId, world.otherClazzId, world.base.today).expectStatus(200)

        val replayed = world.base.change(replayStudentId, "SIGN_IN", commandId = commandId, token = teacher.token).expectStatus(200)
        assertEquals(attendanceId, replayed.jsonText("$.data.attendanceId"))
        assertEquals("0", replayed.jsonText("$.data.version"))
        assertEquals(eventId, replayed.jsonText("$.data.eventId"))
        assertEquals(firstCounts, counts(commandId, attendanceId, eventId), "原报文重放不得新增日事实、审计或回执")

        try {
            world.revoke("revocationTeaching").expectStatus(200)
            assertEquals(403, world.base.change(replayStudentId, "SIGN_IN", commandId = commandId, token = teacher.token).status, "撤任后重放必须被拒")
            assertEquals(firstCounts, counts(commandId, attendanceId, eventId))
        } finally {
            world.restore("revocationTeaching").expectStatus(200)
        }

        // 撤码：解除同一教师的全部角色，令牌不变仍须被拒。
        val role = teacher.roleCode
        try {
            world.base.postJson("/api/staffing/employees/${teacher.employeeId}/roles/revoke",
                json("roleCodes" to listOf(role)), world.base.operatorToken, world.base.tenantId).expectStatus(200)
            assertEquals(403, world.base.change(replayStudentId, "SIGN_IN", commandId = commandId, token = teacher.token).status, "撤码后重放必须被拒")
            assertEquals(firstCounts, counts(commandId, attendanceId, eventId))
        } finally {
            world.base.postJson("/api/staffing/employees/${teacher.employeeId}/roles/grant",
                json("roleCodes" to listOf(role)), world.base.operatorToken, world.base.tenantId).expectStatus(200)
        }
    }

    @Test
    @Order(4)
    fun `单批权限拆分同时体现在行能力与两个写入口`() {
        val success = world.batchStudents.getValue("success")
        val conflict = world.batchStudents.getValue("conflict")
        val retry503 = world.batchStudents.getValue("retry503")
        val retryUnknown = world.batchStudents.getValue("retryUnknown")

        fun actions(token: String, student: Long): List<Map<String, Any?>> {
            val roster = world.base.roster(token = token).expectStatus(200)
            @Suppress("UNCHECKED_CAST")
            val item = (roster.jsonList("$.data.items") as List<Map<String, Any?>>).single { it["studentId"].toString() == student.toString() }
            @Suppress("UNCHECKED_CAST")
            return item["actions"] as List<Map<String, Any?>>
        }
        fun allowed(actions: List<Map<String, Any?>>, action: String) = actions.any { it["action"] == action && it["allowed"] == true }

        val single = world.actors.getValue("singleOnly")
        val batch = world.actors.getValue("batchOnly")
        val singleActions = actions(single.token, success)
        assertTrue(allowed(singleActions, "SIGN_IN") && !allowed(singleActions, "BATCH_SIGN_IN"))
        val batchActions = actions(batch.token, success)
        assertTrue(!allowed(batchActions, "SIGN_IN") && allowed(batchActions, "BATCH_SIGN_IN"))

        // 缺权是正常能力缺失：名册与月视图都必须 200，不得因探测权限把共享读事务打成 500。
        listOf(single, batch).forEach { actor ->
            val month = world.base.studentMonth(success, month, token = actor.token).expectStatus(200)
            assertEquals(world.base.clazzId.toString(), month.jsonText("$.data.authorizedRanges[0].clazzId"))
        }
        val singleMonth = world.base.studentMonth(success, month, token = single.token).expectStatus(200)
        val batchMonth = world.base.studentMonth(success, month, token = batch.token).expectStatus(200)
        assertTrue(singleMonth.jsonText("$.data.mode") == "LIVE" && batchMonth.jsonText("$.data.mode") == "LIVE")

        world.base.change(success, "SIGN_IN", token = single.token).expectStatus(200)
        assertEquals(403, world.base.change(retry503, "SIGN_IN", token = batch.token).status)
        assertEquals(403, world.base.batchChange(listOf(world.base.changeBody(conflict, "SIGN_IN")), token = single.token).status)
        val result = world.base.batchChange(listOf(world.base.changeBody(retryUnknown, "SIGN_IN")), token = batch.token).expectStatus(200)
        assertEquals(1, result.jsonInt("$.data.succeededCount"))
        assertEquals(
            retryUnknown.toString(),
            JsonPath.read<List<Map<String, Any?>>>(result.contentAsString, "$.data.items").single()["studentId"],
        )
    }

    private fun ensureAttendanceDay(date: LocalDate): LocalDate {
        val roster = world.base.roster(date = date).expectStatus(200)
        if (roster.jsonBoolean("$.data.calendarDay.attendanceDay")) return date
        world.base.postJson("/api/org/calendar/campuses/${world.base.campusId}/overrides",
            json("fromDate" to date.toString(), "toDate" to date.toString(), "type" to "CAMPUS_WORKDAY", "remark" to "跨班日志补足"),
            world.base.operatorToken, world.base.tenantId).expectStatus(200)
        return date
    }

    private fun supplement(clazz: Long, student: Long, date: LocalDate) {
        val roster = world.base.roster(date = date, clazz = clazz).expectStatus(200)
        if (!roster.jsonBoolean("$.data.calendarDay.attendanceDay")) return
        val body = linkedMapOf<String, Any?>("campusId" to world.base.campusId)
        body.putAll(world.base.changeBody(student, "SUPPLEMENT", reason = "新班补录"))
        world.base.postJson("/api/attendance/clazzes/$clazz/days/$date/recognitions/change", json(body),
            world.base.campusAdminToken, world.base.tenantId).expectStatus(200)
    }

    /** 按目标日业务键精确计数：该生该日的日事实、审计、命令回执，以及该 eventId 的 Outbox。 */
    private fun counts(commandId: UUID, attendanceId: String, eventId: String): Triple<Long, Long, Long> {
        val tenant = world.base.tenantId
        val date = world.base.today
        val days = MySqlTestSupport.count(dataSource, "t_attendance_day_$tenant", "id = $attendanceId and attendance_date = '$date'")
        val audits = MySqlTestSupport.count(dataSource, "t_attendance_day_audit_$tenant", "attendance_id = $attendanceId and attendance_date = '$date'")
        val commands = MySqlTestSupport.count(dataSource, "t_attendance_command_$tenant", "id = unhex(replace('$commandId', '-', ''))")
        val outbox = MySqlTestSupport.count(dataSource, "t_outbox_event_$tenant", "event_id = '$eventId'")
        assertEquals(commands, outbox, "每条命令回执应恰好对应一条 Outbox")
        return Triple(days, audits, commands)
    }
}
