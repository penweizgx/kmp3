package com.kmpc.kmp3

import com.jayway.jsonpath.JsonPath
import com.kmpc.kmp3.support.AttendanceHttpWorld
import com.kmpc.kmp3.support.expectStatus
import com.kmpc.kmp3.support.jsonBoolean
import com.kmpc.kmp3.support.jsonInt
import com.kmpc.kmp3.support.jsonList
import com.kmpc.kmp3.support.jsonLong
import com.kmpc.kmp3.support.jsonText
import com.kmpc.platform.testing.MySqlTestSupport
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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

/**
 * 考勤 D2 HTTP 级集成测试：基于真实 MySQL、令牌与入驻流程验证 MockMvc 全链路
 * （安全链、`@PreAuthorize`、`AttendanceAccessGuard` 校区对象授权及响应/错误码契约）。
 * 按 `@Order` 累积事实并在 `@AfterAll` 清理；详情见 `docs/backend/design-notes/platform-and-app.md` §4.1。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class AttendanceD2HttpIT {

    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var dataSource: DataSource

    private lateinit var world: AttendanceHttpWorld

    @BeforeAll
    fun provisionWorld() {
        world = AttendanceHttpWorld(mockMvc, dataSource)
        world.provision(
            tenantName = "考勤 D2 HTTP 集成测试机构",
            campusName = "本部校区",
            otherCampusName = "分校区",
            clazzDisplayName = "太阳班",
        )
        assertEquals(4, world.studentIds.size, "夹具必须建出 4 名学生")
        assertEquals(4, world.roster().expectStatus(200).jsonList("$.data.items[*].studentId").size)
    }

    @AfterAll
    fun cleanWorld() {
        if (::world.isInitialized) world.cleanup()
    }

    // ── ① daily-roster ─────────────────────────────────────────────────────

    @Test
    @Order(1)
    fun `每日名册：学生、状态、版本与权限门禁`() {
        val response = world.roster().expectStatus(200)
        assertEquals(world.campusId.toString(), response.jsonText("$.data.campusId"))
        assertEquals(world.clazzId.toString(), response.jsonText("$.data.clazzId"))
        assertEquals(world.today.toString(), response.jsonText("$.data.date"))
        assertEquals(world.today.toString(), response.jsonText("$.data.today"))
        // 校历：夹具保证"今天"是应考勤日（周末会被覆盖成 CAMPUS_WORKDAY）
        assertTrue(response.jsonBoolean("$.data.calendarDay.attendanceDay"), "今天必须是应考勤日")
        assertEquals(4, response.jsonInt("$.data.summary.expectedCount"))
        assertEquals(4, response.jsonInt("$.data.summary.pendingCount"), "还没写任何事实 ⇒ 全部待签到")

        val overviewPath = "/api/attendance/today-overview"
        val overview = world.getJson(overviewPath, world.campusAdminToken, world.tenantId).expectStatus(200)
        assertEquals(world.campusId.toString(), overview.jsonText("$.data.campusId"))
        assertEquals(world.today.toString(), overview.jsonText("$.data.today"))
        assertEquals("CAMPUS", overview.jsonText("$.data.scope"))
        assertEquals(world.clazzId.toString(), overview.jsonText("$.data.clazzes[0].clazzId"))
        assertEquals(4, overview.jsonInt("$.data.clazzes[0].studentCount"))
        assertEquals(4, overview.jsonInt("$.data.clazzes[0].summary.expectedCount"))
        assertEquals(4, overview.jsonInt("$.data.clazzes[0].summary.pendingCount"))
        assertEquals(403, world.getJson(overviewPath, world.noPermissionToken, world.tenantId).status)
        assertEquals(403, world.getJson(overviewPath, world.campusAdminToken, world.tenantId,
            mapOf("campusId" to world.otherCampusId.toString())).status)
        assertEquals(403, world.getJson("/api/enrollment/students/unassigned", world.noPermissionToken, world.tenantId).status)

        val item = rosterItem(response, world.studentIds[0])
        assertEquals("PENDING_SIGN_IN", item["status"])
        assertNull(item["recognition"], "还没有事实时 recognition 必须是 null")
        val signIn = actions(item).single { it["action"] == "SIGN_IN" }
        assertEquals(true, signIn["allowed"], "tenant-admin 含 attendance:day:manage，签到应放行")
        // Long 与版本在 JSON 里是字符串（平台统一口径），这里顺带钉住序列化形状
        assertTrue(item["studentId"] is String, "studentId 在 JSON 里应是字符串，实际：${item["studentId"]}")

        // 未认证：安全过滤器链在 DispatcherServlet 之前就返回 401（统一 {code,data,msg} 体）
        val anonymous = world.roster(token = "not-a-real-token")
        assertEquals(401, anonymous.status, "伪造令牌必须 401，实际：${anonymous.contentAsString}")

        // 有员工关系但没有角色 ⇒ 进得来租户、没有权限码 ⇒ 403
        val noPermission = world.roster(token = world.noPermissionToken)
        assertEquals(403, noPermission.status, "无权限码必须 403，实际：${noPermission.contentAsString}")

        // 跨校区：对象授权要求「员工所属单位 = 请求 campusId」，换校区必须被拒
        val crossCampus = world.roster(campus = world.otherCampusId)
        assertEquals(403, crossCampus.status, "跨校区必须 403，实际：${crossCampus.contentAsString}")
        // 同校区但不存在的班级：requireClass 的 scope 校验同样 403
        assertEquals(403, world.roster(clazz = world.clazzId + 999).status)
    }

    // ── ② 单写：签到 / 幂等 / 版本冲突 / 规则拒绝 ─────────────────────────────

    @Test
    @Order(2)
    fun `单写签到：首次版本为 0、命令重放幂等、版本冲突 90009`() {
        val studentId = world.studentIds[0]
        val commandId = UUID.randomUUID()
        val first = world.change(studentId, "SIGN_IN", commandId = commandId).expectStatus(200)
        assertEquals("0", first.jsonText("$.data.version"), "首次写入的版本号是 0（不是 1）")
        assertEquals(studentId.toString(), first.jsonText("$.data.studentId"))
        assertEquals(world.clazzId.toString(), first.jsonText("$.data.clazzId"))
        assertEquals(world.today.toString(), first.jsonText("$.data.date"))
        val attendanceId = first.jsonText("$.data.attendanceId")
        val eventId = first.jsonText("$.data.eventId")

        // 同一 commandId + 同一输入：重放返回**首次回执**，不新增事实（幂等）
        val replay = world.change(studentId, "SIGN_IN", commandId = commandId).expectStatus(200)
        assertEquals(attendanceId, replay.jsonText("$.data.attendanceId"))
        assertEquals("0", replay.jsonText("$.data.version"))
        assertEquals(eventId, replay.jsonText("$.data.eventId"))
        assertEquals(
            1L,
            countAudit(studentId),
            "重放不得新增审计行（一次业务变更 = 一条审计）",
        )

        // 同一 commandId + 不同输入：60010（不能把另一笔变更冒充成重放）
        val conflicted = world.change(studentId, "SIGN_IN", remark = "换了输入", commandId = commandId)
        assertEquals(400, conflicted.status)
        assertEquals(60010, conflicted.jsonInt("$.code"))

        // 版本冲突：期望版本与当前事实不一致 ⇒ 90009，且 data 里带出当前版本
        val versionConflict = world.change(studentId, "CORRECT", expectedVersion = 5, remark = "改", reason = "改")
        assertEquals(400, versionConflict.status)
        assertEquals(90009, versionConflict.jsonInt("$.code"))
        assertEquals("0", versionConflict.jsonText("$.data.currentVersion"))

        // SUPPLYMENT 只能补**过去**的应考勤日：今天不是过去 ⇒ 60002 + ACTION_DATE_MISMATCH
        val supplementToday = world.change(world.studentIds[1], "SUPPLEMENT", reason = "补录今天")
        assertEquals(400, supplementToday.status)
        assertEquals(60002, supplementToday.jsonInt("$.code"))
        assertEquals("ACTION_DATE_MISMATCH", supplementToday.jsonText("$.data.dates[0].reasonCode"))

        // 参数校验（90001）：CANCEL 缺 reason / CORRECT 缺 expectedVersion / SIGN_IN 带 reason /
        // CANCEL 带 remark / remark 超长
        assertEquals(90001, world.change(studentId, "CANCEL").jsonInt("$.code"))
        assertEquals(90001, world.change(studentId, "CORRECT", reason = "缺版本").jsonInt("$.code"))
        assertEquals(90001, world.change(studentId, "SIGN_IN", reason = "签到不该有理由").jsonInt("$.code"))
        assertEquals(90001, world.change(studentId, "CANCEL", expectedVersion = 0, reason = "理由", remark = "取消不该收备注").jsonInt("$.code"))
        assertEquals(90001, world.change(studentId, "SIGN_IN", remark = "长".repeat(1001)).jsonInt("$.code"))
    }

    // ── ③ 单写：修正 / 撤销 / 补录 ──────────────────────────────────────────

    @Test
    @Order(3)
    fun `单写修正与撤销：版本递增、状态回退与过去日补录`() {
        val studentId = world.studentIds[0]
        val corrected = world.change(
            studentId,
            "CORRECT",
            expectedVersion = 0,
            remark = "修正为已到校",
            reason = "家长补报",
        ).expectStatus(200)
        assertEquals("1", corrected.jsonText("$.data.version"))

        val afterCorrect = rosterItem(world.roster().expectStatus(200), studentId)
        assertEquals("PRESENT", afterCorrect["status"])
        val correctedRecognition = recognition(afterCorrect)
        assertNotNull(correctedRecognition, "有事实后 recognition 不得为 null")
        assertEquals("1", correctedRecognition["version"].toString(), "修正后版本递增到 1")
        assertEquals("PRESENT", correctedRecognition["result"])

        // 撤销：结果回到"无事实"，但版本继续递增（事实链可追溯）
        val cancelled = world.change(
            studentId,
            "CANCEL",
            expectedVersion = 1,
            reason = "误签，撤销",
        ).expectStatus(200)
        assertEquals("2", cancelled.jsonText("$.data.version"))
        val afterCancel = rosterItem(world.roster().expectStatus(200), studentId)
        assertEquals("PENDING_SIGN_IN", afterCancel["status"], "撤销后今天回到待签到")
        assertNull(recognition(afterCancel)?.get("result"))

        // 补录：过去应考勤日 + reason ⇒ 成功，且是新的一天、版本从 0 起
        val past = world.pastAttendanceDay
        val supplement = world.change(
            world.studentIds[1],
            "SUPPLEMENT",
            reason = "家长补录",
            date = past,
        ).expectStatus(200)
        assertEquals("0", supplement.jsonText("$.data.version"))
        assertEquals(past.toString(), supplement.jsonText("$.data.date"))
        val pastRoster = world.roster(date = past).expectStatus(200)
        assertEquals(4, pastRoster.jsonInt("$.data.summary.expectedCount"))
        assertEquals("PRESENT", rosterItem(pastRoster, world.studentIds[1])["status"])

        // 未来日期一律 60002（动作日期不符）
        val future = world.change(world.studentIds[1], "SUPPLEMENT", reason = "未来", date = world.today.plusDays(1))
        assertEquals(60002, future.jsonInt("$.code"))
    }

    // ── ④ 事实冲突：请假日不可签到（60004 ON_LEAVE） ─────────────────────────

    @Test
    @Order(4)
    fun `请假日写签到：60004 且 reasonCode 为 ON_LEAVE`() {
        val studentId = world.studentIds[2]
        // 请假链路（leave 上下文）不在本轮 D2 范围内，因此直接落一条 ON_LEAVE 日事实：
        // 这是"上游依据已存在"的最短构造方式，被测的仍是考勤侧对 ON_LEAVE 的守卫。
        seedOnLeaveFact(studentId)

        val conflict = world.change(studentId, "SIGN_IN", expectedVersion = 0)
        assertEquals(400, conflict.status)
        assertEquals(60004, conflict.jsonInt("$.code"))
        assertEquals("ON_LEAVE", conflict.jsonText("$.data.reasonCode"))
        assertEquals("0", conflict.jsonText("$.data.currentVersion"))

        // 名册的日事实来自 t_attendance_day ⨝ t_attendance_day_audit（读模型只承认有审计的事件），
        // 而本处 SQL 直插的是"上游请假事实"，没有审计行；因此名册侧不作 ON_LEAVE 断言，
        // 本轮 D2 只验证写侧对 ON_LEAVE 的守卫（60004 + reasonCode/currentVersion）。
        val roster = world.roster().expectStatus(200)
        assertEquals(4, roster.jsonList("$.data.items").size)
    }

    // ── ⑤ batch-change ─────────────────────────────────────────────────────

    @Test
    @Order(5)
    fun `批量写：逐人结果、重复与上限拒绝、无批量权限码 403`() {
        val successA = world.studentIds[1] // 今天还没有事实
        val leave = world.studentIds[2]    // ON_LEAVE（④ 落的）
        val successB = world.studentIds[3] // 今天还没有事实
        val batch = world.batchChange(
            listOf(
                world.changeBody(successA, "SIGN_IN"),
                world.changeBody(leave, "SIGN_IN", expectedVersion = 0),
                world.changeBody(successB, "SIGN_IN"),
            ),
        ).expectStatus(200)
        assertEquals(2, batch.jsonInt("$.data.succeededCount"))
        assertEquals(1, batch.jsonInt("$.data.failedCount"))
        val items = JsonPath.read<List<Map<String, Any>>>(batch.contentAsString, "$.data.items")
        assertEquals(3, items.size)
        assertEquals(0, items[0]["code"], "逐人结果里成功项的 code 是 0")
        assertEquals(60004, (items[1]["code"] as Number).toInt())
        assertEquals(false, items[1]["retryable"], "事实冲突不可重试")
        val detail = items[1]["data"] as Map<*, *>
        assertEquals("ON_LEAVE", detail["reasonCode"])
        assertEquals(0, items[2]["code"])

        // 超过 100 人：整请求 90001（不是逐人失败）
        val tooMany = world.batchChange(
            (1..101).map { index -> world.changeBody(900_000_000L + index, "SIGN_IN") },
        )
        assertEquals(400, tooMany.status)
        assertEquals(90001, tooMany.jsonInt("$.code"))

        // 同一学生出现两次 / 同一 commandId 出现两次：整请求 90001
        val duplicatedStudent = world.batchChange(
            listOf(world.changeBody(world.studentIds[0], "SIGN_IN"), world.changeBody(world.studentIds[0], "SIGN_IN")),
        )
        assertEquals(90001, duplicatedStudent.jsonInt("$.code"))
        val sharedCommand = UUID.randomUUID()
        val duplicatedCommand = world.batchChange(
            listOf(
                world.changeBody(world.studentIds[0], "SIGN_IN", commandId = sharedCommand),
                world.changeBody(world.studentIds[1], "SIGN_IN", commandId = sharedCommand),
            ),
        )
        assertEquals(90001, duplicatedCommand.jsonInt("$.code"))

        // 只有 campusId 而没有批量权限码：403（批量端点要求 attendance:day:batch-manage）
        assertEquals(
            403,
            world.batchChange(listOf(world.changeBody(world.studentIds[0], "SIGN_IN")), token = world.noPermissionToken).status,
        )
    }

    // ── ⑥ 学生月视图 ───────────────────────────────────────────────────────

    @Test
    @Order(6)
    fun `学生月：月份范围、汇总一致性与归档未开放`() {
        val studentId = world.studentIds[1]
        val month = YearMonth.from(world.today)
        val response = world.studentMonth(studentId, month).expectStatus(200)
        assertEquals("LIVE", response.jsonText("$.data.mode"))
        assertEquals(month.toString(), response.jsonText("$.data.month"))
        assertEquals(world.today.toString(), response.jsonText("$.data.today"))
        assertEquals(1, JsonPath.read<List<Any>>(response.contentAsString, "$.data.authorizedRanges").size)
        assertEquals(world.clazzId.toString(), response.jsonText("$.data.authorizedRanges[0].clazzId"))

        val days = JsonPath.read<List<Map<String, Any>>>(response.contentAsString, "$.data.days")
        assertEquals(
            world.today.lengthOfMonth(),
            days.size,
            "主班归属覆盖整月时，days 应逐日返回（夹具学期 ±70 天覆盖当前月）",
        )
        val summary = JsonPath.read<Map<String, Any>>(response.contentAsString, "$.data.summary")
        assertEquals(
            days.count { (it["calendarDay"] as Map<*, *>)["attendanceDay"] == true },
            (summary["expectedDays"] as Number).toInt(),
            "expectedDays 必须等于应考勤日数（汇总口径与逐日口径一致）",
        )
        assertEquals(
            days.count { it["status"] == "PRESENT" },
            (summary["presentDays"] as Number).toInt(),
        )
        assertTrue((summary["expectedDays"] as Number).toInt() > 0)
        assertTrue((summary["presentDays"] as Number).toInt() >= 1, "②/⑤ 已在今天签到")

        val todayView = days.single { it["date"] == world.today.toString() }
        assertEquals("PRESENT", todayView["status"])

        // 归档视图本轮未开放：显式 archiveVersion ⇒ 90010
        val archived = world.studentMonth(studentId, month, archiveVersion = 1)
        assertEquals(400, archived.status)
        assertEquals(90010, archived.jsonInt("$.code"))

        // 月份格式非法（YearMonth.parse 失败）⇒ 90001
        val badMonth = world.getJson(
            "/api/attendance/students/$studentId/months/2026-13",
            world.campusAdminToken,
            asTenant = world.tenantId,
            params = mapOf("campusId" to world.campusId.toString()),
        )
        assertEquals(400, badMonth.status)
        assertEquals(90001, badMonth.jsonInt("$.code"))

        // 对象不存在（授权成立后对象不存在）⇒ 60009
        assertEquals(60009, world.studentMonth(999_999_999L, month).jsonInt("$.code"))

        // clazzId 只是可选来源提示：传入无关值仍 200，且授权范围与日期逐项不扩张
        val bare = world.studentMonth(studentId, month).expectStatus(200)
        val sourced = world.studentMonth(studentId, month, clazz = world.otherCampusId).expectStatus(200)
        assertEquals(bare.jsonText("$.data.studentId"), sourced.jsonText("$.data.studentId"))
        assertEquals(bare.jsonList("$.data.authorizedRanges"), sourced.jsonList("$.data.authorizedRanges"))
        assertEquals(bare.jsonList("$.data.days"), sourced.jsonList("$.data.days"))
        listOf("expectedDays", "presentDays", "leaveDays", "pendingDays", "unprocessedAbsenceDays")
            .forEach { assertEquals(bare.jsonInt("$.data.summary.$it"), sourced.jsonInt("$.data.summary.$it"), "summary.$it") }

        // 真实无授权校区 ⇒ 403，且响应体不携带任何该生数据
        val crossCampus = world.studentMonth(studentId, month, campus = world.otherCampusId)
        assertEquals(403, crossCampus.status)
        assertEquals(403, crossCampus.jsonInt("$.code"))
        val body = JsonPath.read<Map<String, Any?>>(crossCampus.contentAsString, "$")
        assertNull(body["data"], "越权响应不得泄漏学生或月份数据，实际：${crossCampus.contentAsString}")
        assertFalse(crossCampus.contentAsString.contains(studentId.toString()), "越权响应不得回显学生 id")
    }

    // ── ⑦ 审计历史 ─────────────────────────────────────────────────────────

    @Test
    @Order(7)
    fun `审计历史：分页、区间校验与权限门禁`() {
        val studentId = world.studentIds[1] // 今天签到 1 次 + 过去日补录 1 次
        val from = world.today.minusDays(10)
        val firstPage = world.history(studentId, from, world.today, page = 1, size = 1).expectStatus(200)
        assertEquals(1, firstPage.jsonInt("$.data.page"))
        assertEquals(1, firstPage.jsonInt("$.data.size"))
        val page1Items = JsonPath.read<List<Map<String, Any>>>(firstPage.contentAsString, "$.data.items")
        assertEquals(1, page1Items.size)
        val total = firstPage.jsonLong("$.data.total")
        assertTrue(total >= 2, "②/③/⑤ 至少产生 2 条审计，实际 total=$total")
        assertEquals(total, firstPage.jsonLong("$.data.totalPages"), "size=1 时 totalPages = ceil(total/1) = total")

        val secondPage = world.history(studentId, from, world.today, page = 2, size = 1).expectStatus(200)
        val page2Items = JsonPath.read<List<Map<String, Any>>>(secondPage.contentAsString, "$.data.items")
        assertEquals(1, page2Items.size)
        assertEquals("PRESENT", (page2Items[0]["after"] as Map<*, *>)["result"])

        val twoItems = world.history(studentId, from, world.today, page = 1, size = 20).expectStatus(200)
        val items = JsonPath.read<List<Map<String, Any>>>(twoItems.contentAsString, "$.data.items")
        assertEquals(total, items.size.toLong())
        assertEquals("SUPPLEMENT", items.last()["action"], "按 occurredAt 倒序：较早的补录在最后")
        assertEquals(studentId.toString(), items[0]["studentId"])
        assertNotNull(items[0]["attendanceId"])
        assertTrue(items.all { it["campusId"].toString() == world.campusId.toString() })

        // 区间与分页参数校验（90001）
        assertEquals(90001, world.history(studentId, world.today, world.today.minusDays(1)).jsonInt("$.code"))
        assertEquals(90001, world.history(studentId, world.today.minusDays(366), world.today).jsonInt("$.code"))
        assertEquals(90001, world.history(studentId, from, world.today, size = 0).jsonInt("$.code"))
        assertEquals(90001, world.history(studentId, from, world.today, page = 0).jsonInt("$.code"))
        assertEquals(90001, world.history(studentId, from, world.today, size = 201).jsonInt("$.code"))

        // 权限门禁：无角色 403；班级不在授权范围 403
        assertEquals(403, world.history(studentId, from, world.today, token = world.noPermissionToken).status)
        assertEquals(403, world.history(studentId, from, world.today, clazz = world.otherCampusId).status)
    }

    // ── 夹具小工具 ─────────────────────────────────────────────────────────

    private fun rosterItem(response: org.springframework.mock.web.MockHttpServletResponse, studentId: Long): Map<String, Any> =
        JsonPath.read<List<Map<String, Any>>>(response.contentAsString, "$.data.items")
            .first { it["studentId"].toString() == studentId.toString() }

    private fun actions(item: Map<String, Any>): List<Map<String, Any>> =
        JsonPath.parse(item).read("$.actions")

    @Suppress("UNCHECKED_CAST")
    private fun recognition(item: Map<String, Any>): Map<String, Any>? =
        item["recognition"] as Map<String, Any>?

    private fun countAudit(studentId: Long): Long = MySqlTestSupport.count(
        dataSource,
        "t_attendance_day_audit_${world.tenantId}",
        "student_id = $studentId",
    )

    /**
     * 给"今天"落一条 ON_LEAVE 日事实。
     *
     * 请假上下文不在 D2 范围内，而 `t_attendance_day.result` 的 `ON_LEAVE` 是**上游写入的事实**
     * （见 `DayAttendance.applyLeave`）。这里直接写库是为了构造"上游依据已存在"的状态；
     * 断言仍然只针对考勤侧 HTTP 行为（60004 守卫），不把被测实现换成 SQL。
     */
    private fun seedOnLeaveFact(studentId: Long) {
        val membershipId = MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT id FROM t_clazz_membership_${world.tenantId} " +
                "WHERE student_id = $studentId AND clazz_id = ${world.clazzId} ORDER BY valid_from DESC LIMIT 1",
        ).first().toLong()
        val now = System.currentTimeMillis()
        MySqlTestSupport.execute(
            dataSource,
            "INSERT INTO t_attendance_day_${world.tenantId} " +
                "(id, tenant_id, campus_id, student_id, attendance_date, clazz_id, membership_id, result, remark, " +
                " leave_record_id, leave_application_id, event_id, opt_created_at, opt_modified_at, opt_version, opt_deleted) " +
                "VALUES (1900000000000000001, ${world.tenantId}, ${world.campusId}, $studentId, " +
                " '${world.today}', ${world.clazzId}, $membershipId, 'ON_LEAVE', NULL, 1900000000000000002, NULL, " +
                " UNHEX(REPLACE(UUID(), '-', '')), $now, $now, 0, 0)",
        )
    }
}
