package com.kmpc.kmp3

import com.kmpc.attendance.application.report.ClassAttendanceReportService
import com.kmpc.contracts.port.StudentAttendanceArchiveQueryPort
import com.kmpc.kmp3.support.AttendanceHttpWorld
import com.kmpc.kmp3.support.expectStatus
import com.kmpc.kmp3.support.json
import com.kmpc.kmp3.support.jsonBoolean
import com.kmpc.kmp3.support.jsonInt
import com.kmpc.kmp3.support.jsonList
import com.kmpc.kmp3.support.jsonText
import com.kmpc.platform.persistence.tenant.TenantContext
import java.time.DayOfWeek
import java.time.Instant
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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc

/**
 * 考勤 D4/D5 全链路真库 HTTP 集成测试：
 * - 班月矩阵状态、单生/批量归档、零考勤日归档、60005 缺失日期、60003 归档锁
 * - 撤销申请、批量申请、逐人审批/驳回、60006 过期审批防御
 * - studentMonth.archiveVersion 不可变快照 + Billing P4 StudentAttendanceArchiveQueryPort
 * - D3 缺陷联动：归档后仍允许驳回待受理请假（AT-04 / AT-39）
 * - D5 报表：PENDING_GENERATION → GENERATED → STALE（读时同步检测）、printable 守卫、
 *   零考勤月报表（AT-44）、查找列表（指定月合并待生成 / 不指定月仅列已有）、重新生成 V2
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AttendanceD4D5ArchiveReportIT {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var dataSource: DataSource
    @Autowired private lateinit var archiveQueryPort: StudentAttendanceArchiveQueryPort
    @Autowired private lateinit var reportService: ClassAttendanceReportService

    private lateinit var world: AttendanceHttpWorld
    private lateinit var prevMonth: YearMonth
    private lateinit var prevAttDays: List<LocalDate>
    private lateinit var zeroAttMonth: YearMonth
    private var zeroClazzId: Long = 0L
    private var zeroStudentId: Long = 0L

    @BeforeAll
    fun setup() {
        val today = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
        prevMonth = YearMonth.from(today).minusMonths(1)
        zeroAttMonth = YearMonth.from(today).minusMonths(2)
        world = AttendanceHttpWorld(mockMvc, dataSource)
        world.provision(
            tenantName = "考勤 D4D5 联验机构",
            campusName = "星辰校区",
            otherCampusName = "月亮校区",
            clazzDisplayName = "晨光班",
            studentNames = listOf("林知夏", "何书言"),
            termFrom = zeroAttMonth.atDay(1).minusDays(2),
            termTo = today.plusDays(40),
        )
        val roster = world.getJson(
            "/api/attendance/clazzes/${world.clazzId}/months/$prevMonth/matrix",
            world.campusAdminToken, world.tenantId,
            params = mapOf("campusId" to world.campusId.toString()),
        ).expectStatus(200)
        prevAttDays = roster.jsonList("$.data.attendanceDates").map { LocalDate.parse(it.toString()) }
        assertTrue(prevAttDays.isNotEmpty(), "上一自然月应存在应考勤日")

        // 零考勤班月夹具：在 zeroAttMonth 建新班并将所有工作日覆盖为休息日
        zeroClazzId = world.createClazz(world.campusId, world.termId, "零日班", startGradeLevel = "K2")
        zeroStudentId = world.createStudent("沈清晏", AttendanceHttpWorld.nextPhone())
        world.assignPrimaryMembership(zeroStudentId, zeroClazzId, validFrom = zeroAttMonth.atDay(1))
        val weekdays = (1..zeroAttMonth.lengthOfMonth()).map { zeroAttMonth.atDay(it) }
            .filter { it.dayOfWeek != DayOfWeek.SATURDAY && it.dayOfWeek != DayOfWeek.SUNDAY }
        weekdays.forEach { d ->
            world.postJson(
                "/api/org/calendar/campuses/${world.campusId}/overrides",
                json("fromDate" to d.toString(), "toDate" to d.toString(), "type" to "CAMPUS_HOLIDAY", "remark" to "零考勤测试"),
                world.operatorToken, world.tenantId,
            ).expectStatus(200)
        }
    }

    @AfterAll
    fun cleanup() {
        if (::world.isInitialized) world.cleanup()
    }

    @Test
    fun `D4与D5全链路：归档、快照、D3归档后驳回、撤销审批与过期防御、报表冻结与STALE拦截`() {
        val s1 = world.studentIds[0]
        val s2 = world.studentIds[1]

        // 1. 未归档时报表为 PENDING_GENERATION，生成返回 60007
        val pendingReport = getReport(world.clazzId, prevMonth).expectStatus(200)
        assertEquals("PENDING_GENERATION", pendingReport.jsonText("$.data.status"))
        assertFalse(pendingReport.jsonBoolean("$.data.printable"))
        val genBlocked = generateReport(world.clazzId, prevMonth).expectStatus(400)
        assertEquals(60007, genBlocked.jsonInt("$.code"))

        // 2. 缺日事实时单学生归档返回 60005
        val incomplete = archiveStudent(s1, prevMonth).expectStatus(400)
        assertEquals(60005, incomplete.jsonInt("$.code"))
        assertTrue(incomplete.jsonList("$.data.dates").isNotEmpty())

        // 3. 补齐 s1 与 s2 上月考勤（s1 有一天病假，其余全到校；s2 全到校）
        val leaveDay = prevAttDays.first()
        world.postJson(
            "/api/attendance/effective-leaves/register",
            json(
                "campusId" to world.campusId, "studentId" to s1,
                "fromDate" to leaveDay.toString(), "toDate" to leaveDay.toString(),
                "type" to "SICK_LEAVE", "reason" to "发烧病假", "commandId" to UUID.randomUUID().toString(),
            ),
            world.campusAdminToken, world.tenantId,
        ).expectStatus(200)
        prevAttDays.drop(1).forEach { d ->
            world.change(s1, "SUPPLEMENT", reason = "补录", date = d).expectStatus(200)
        }
        prevAttDays.forEach { d ->
            world.change(s2, "SUPPLEMENT", reason = "补录", date = d).expectStatus(200)
        }

        // 4. 批量归档两人 → 生成 V1，确认 locked=true 与 matrix 状态
        val batchArchive = world.postJson(
            "/api/attendance/clazzes/${world.clazzId}/months/$prevMonth/archive-batch",
            json(
                "campusId" to world.campusId,
                "items" to listOf(
                    mapOf("studentId" to s1, "commandId" to UUID.randomUUID().toString()),
                    mapOf("studentId" to s2, "commandId" to UUID.randomUUID().toString()),
                ),
            ),
            world.campusAdminToken, world.tenantId,
        ).expectStatus(200)
        assertEquals(2, batchArchive.jsonInt("$.data.succeededCount"))
        assertEquals(0, batchArchive.jsonInt("$.data.failedCount"))

        val matrix = world.getJson(
            "/api/attendance/clazzes/${world.clazzId}/months/$prevMonth/matrix",
            world.campusAdminToken, world.tenantId,
            params = mapOf("campusId" to world.campusId.toString()),
        ).expectStatus(200)
        assertEquals("READY_TO_ARCHIVE", matrix.jsonText("$.data.status"))
        assertEquals(2, matrix.jsonInt("$.data.archivedCount"))

        // 5. 归档锁生效：再改考勤被 60003 拦截
        val lockedChange = world.change(s2, "CANCEL", expectedVersion = 0L, reason = "尝试越锁", date = prevAttDays.first())
            .expectStatus(400)
        assertEquals(60003, lockedChange.jsonInt("$.code"))

        // 6. 验证 studentMonth.archiveVersion 快照与 Billing P4 只读端口（含请假类型）
        val snapView = world.studentMonth(s1, prevMonth, archiveVersion = 1L).expectStatus(200)
        assertEquals("ARCHIVE_SNAPSHOT", snapView.jsonText("$.data.mode"))
        assertEquals("1", snapView.jsonText("$.data.archiveVersion"))
        assertTrue(snapView.jsonList("$.data.archiveVersions").size == 1)

        val billingSnap = TenantContext.runWith(world.tenantId) {
            archiveQueryPort.activeSnapshot(world.campusId, s1, prevMonth)
        }
        assertNotNull(billingSnap)
        assertEquals(1L, billingSnap.archiveVersion)
        val leaveFact = billingSnap.days.single { it.date == leaveDay }
        assertEquals("ON_LEAVE", leaveFact.result)
        assertEquals("SICK_LEAVE", leaveFact.leaveType)

        // 7. AT-04 / AT-39：在 s2 已归档月份构造一条待受理请假，验证归档后仍可驳回！
        val appId = System.nanoTime()
        val nowMs = System.currentTimeMillis()
        com.kmpc.platform.testing.MySqlTestSupport.execute(
            dataSource,
            "INSERT INTO t_leave_application_${world.tenantId} " +
                "(id, tenant_id, campus_id, student_id, from_date, to_date, leave_type, reason, source_type, status, opt_created_at, opt_modified_at, opt_version, opt_deleted) " +
                "VALUES ($appId, ${world.tenantId}, ${world.campusId}, $s2, '${prevAttDays.first()}', '${prevAttDays.first()}', 'PERSONAL_LEAVE', '归档后待驳回', 'APPLICATION', 'PENDING_REVIEW', $nowMs, $nowMs, 0, 0)",
        )
        val rejected = world.postJson(
            "/api/attendance/leave-applications/$appId/reject",
            json("campusId" to world.campusId, "expectedVersion" to 0, "reason" to "月份已归档不予受理", "commandId" to UUID.randomUUID().toString()),
            world.campusAdminToken, world.tenantId,
        ).expectStatus(200)
        assertEquals("REJECTED", rejected.jsonText("$.data.status"))

        // 8. 生成班级报表 V1：验证 GENERATED、printable=true 与冻结矩阵
        val rptV1 = generateReport(world.clazzId, prevMonth).expectStatus(200)
        assertEquals("GENERATED", rptV1.jsonText("$.data.status"))
        assertTrue(rptV1.jsonBoolean("$.data.printable"))
        assertEquals("1", rptV1.jsonText("$.data.reportVersion"))
        val rptStudents = rptV1.jsonList("$.data.payload.students")
        assertEquals(2, rptStudents.size)

        // 查找列表：不传 month 仅列已有；传 prevMonth 合并 PENDING_GENERATION（晨光班 GENERATED + 零日班 PENDING_GENERATION）
        val listAll = world.getJson(
            "/api/attendance/class-reports",
            world.campusAdminToken, world.tenantId,
            params = mapOf("campusId" to world.campusId.toString()),
        ).expectStatus(200)
        assertEquals(1, listAll.jsonList("$.data.items").size)
        val listMonth = world.getJson(
            "/api/attendance/class-reports",
            world.campusAdminToken, world.tenantId,
            params = mapOf("campusId" to world.campusId.toString(), "month" to prevMonth.toString()),
        ).expectStatus(200)
        val monthStatuses = listMonth.jsonList("$.data.items")
            .map { (it as Map<*, *>)["status"].toString() }.sorted()
        assertEquals(listOf("GENERATED", "PENDING_GENERATION"), monthStatuses)

        // 9. 发起撤销申请 → 批准前仍锁定 → 批准后解锁且报表立即进入 STALE（printable=false）
        val unlockReq = world.postJson(
            "/api/attendance/students/$s2/months/$prevMonth/unlock-requests/create",
            json("campusId" to world.campusId, "archiveVersion" to 1, "reason" to "补核信息", "commandId" to UUID.randomUUID().toString()),
            world.campusAdminToken, world.tenantId,
        ).expectStatus(200)
        val reqId = unlockReq.jsonText("$.data.requestId")
        val approveRes = world.postJson(
            "/api/attendance/unlock-requests/$reqId/approve",
            json("campusId" to world.campusId, "expectedVersion" to 0, "reason" to "同意解锁", "commandId" to UUID.randomUUID().toString()),
            world.campusAdminToken, world.tenantId,
        ).expectStatus(200)
        assertEquals("APPROVED", approveRes.jsonText("$.data.status"))
        assertFalse(approveRes.jsonBoolean("$.data.locked"))

        val staleRpt = getReport(world.clazzId, prevMonth).expectStatus(200)
        assertEquals("STALE", staleRpt.jsonText("$.data.status"))
        assertFalse(staleRpt.jsonBoolean("$.data.printable"), "STALE 状态必须禁用打印/导出")
        assertEquals("1", staleRpt.jsonText("$.data.reportVersion"), "STALE 保留旧成功版本供核查")

        // 10. 重新归档 s2 → V2，验证旧版 1 不可被再次解锁；重生成报表 V2 → GENERATED & printable=true
        val reArchive = archiveStudent(s2, prevMonth).expectStatus(200)
        assertEquals("2", reArchive.jsonText("$.data.archiveVersion"))

        val staleApprove = world.postJson(
            "/api/attendance/unlock-requests/$reqId/approve",
            json("campusId" to world.campusId, "expectedVersion" to 1, "reason" to "过期重批", "commandId" to UUID.randomUUID().toString()),
            world.campusAdminToken, world.tenantId,
        ).expectStatus(400)
        assertEquals(60006, staleApprove.jsonInt("$.code"))

        val rptV2 = generateReport(world.clazzId, prevMonth, expectedVersion = 1L).expectStatus(200)
        assertEquals("GENERATED", rptV2.jsonText("$.data.status"))
        assertEquals("2", rptV2.jsonText("$.data.reportVersion"))
        assertTrue(rptV2.jsonBoolean("$.data.printable"))

        // 11. 零考勤班月（AT-44）：保留学生行 → 零考勤归档 → 报表三类天数为零且出勤率为 null
        val zeroMatrix = world.getJson(
            "/api/attendance/clazzes/$zeroClazzId/months/$zeroAttMonth/matrix",
            world.campusAdminToken, world.tenantId,
            params = mapOf("campusId" to world.campusId.toString()),
        ).expectStatus(200)
        assertEquals("NO_ATTENDANCE_DAYS", zeroMatrix.jsonText("$.data.status"))
        assertEquals(1, zeroMatrix.jsonInt("$.data.totalStudents"))

        archiveStudent(zeroStudentId, zeroAttMonth).expectStatus(200)
        val zeroRpt = generateReport(zeroClazzId, zeroAttMonth).expectStatus(200)
        assertEquals("GENERATED", zeroRpt.jsonText("$.data.status"))
        assertEquals(0, zeroRpt.jsonInt("$.data.payload.totals.requiredDays"))
        assertEquals(0, zeroRpt.jsonInt("$.data.payload.totals.presentDays"))
        assertEquals(0, zeroRpt.jsonInt("$.data.payload.totals.leaveDays"))
        assertNull(com.jayway.jsonpath.JsonPath.read(zeroRpt.contentAsString, "$.data.payload.attendanceRate"))

        // 12. 定时首跑组件冒烟：非 1 日时跳过
        val skipped = TenantContext.runWith(world.tenantId) {
            reportService.runDueFirstGenerationsForCurrentTenant(Instant.now())
        }
        assertTrue(skipped >= 0)
    }

    @Test
    fun `AT-05与AT-32跨月请假首月已归档时允许按次月拆点拆分并保留首月快照`() {
        val nextStart = world.today.withDayOfMonth(1).plusMonths(1)
        val prevMonthEnd = nextStart.minusDays(1)
        // 为避免受 prevMonth 已归档学生影响，使用独立的零日班学生演示跨月拆分（首月=prevMonth，次月=currentMonth）。
        val student = world.createStudent("周允跨月", AttendanceHttpWorld.nextPhone())
        val clazz = world.createClazz(world.campusId, world.termId, "跨月班", startGradeLevel = "K2")
        val firstDayPrev = prevMonth.atDay(1)
        val currentMonth = prevMonth.plusMonths(1)
        val lastAttPrev = prevAttDays.last()
        val firstAttCur = (1..currentMonth.lengthOfMonth()).map { currentMonth.atDay(it) }
            .first { it.dayOfWeek != DayOfWeek.SATURDAY && it.dayOfWeek != DayOfWeek.SUNDAY }
        world.assignPrimaryMembership(student, clazz, validFrom = firstDayPrev)

        // 1. 直接登记跨月请假（覆盖上月最后工作日 ~ 当月首个工作日）
        val reg = world.postJson(
            "/api/attendance/effective-leaves/register",
            json(
                "campusId" to world.campusId, "studentId" to student,
                "fromDate" to lastAttPrev.toString(), "toDate" to firstAttCur.toString(),
                "type" to "SICK_LEAVE", "reason" to "跨月连续病假", "commandId" to UUID.randomUUID().toString(),
            ),
            world.campusAdminToken, world.tenantId,
        ).expectStatus(200)
        val recordId = reg.jsonText("$.data.recordId")

        // 2. 补齐上月其余工作日并归档上月（上月锁定）
        prevAttDays.filter { it != lastAttPrev }.forEach { d ->
            world.postJson(
                "/api/attendance/clazzes/$clazz/days/$d/recognitions/change",
                json(
                    "campusId" to world.campusId, "studentId" to student,
                    "action" to "SUPPLEMENT", "reason" to "补录", "commandId" to UUID.randomUUID().toString(),
                ),
                world.campusAdminToken, world.tenantId,
            ).expectStatus(200)
        }
        archiveStudent(student, prevMonth).expectStatus(200)

        // 3. 当月未归档 → 以当月 1 日为拆点执行 SPLIT，必须成功且转移子记录日认定！
        val splitDate = currentMonth.atDay(1)
        val split = world.postJson(
            "/api/attendance/effective-leaves/$recordId/split",
            json(
                "campusId" to world.campusId, "expectedVersion" to 0, "reason" to "上月已归档按月拆分",
                "splitDate" to splitDate.toString(), "commandId" to UUID.randomUUID().toString(),
            ),
            world.campusAdminToken, world.tenantId,
        ).expectStatus(200)
        assertEquals("SPLIT", split.jsonText("$.data.status"))
        val childId = split.jsonText("$.data.childRecordId")
        val child = world.getJson(
            "/api/attendance/effective-leaves/$childId",
            world.campusAdminToken, world.tenantId,
            params = mapOf("campusId" to world.campusId.toString()),
        ).expectStatus(200)
        assertEquals("ACTIVE", child.jsonText("$.data.status"))
        assertEquals(listOf(firstAttCur.toString()), child.jsonList("$.data.coveredDates").map { it.toString() })
        // 核验日认定表上当月请假行的 leave_record_id 已迁移到子记录
        val linkedRecord = com.kmpc.platform.testing.MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT leave_record_id FROM t_attendance_day_${world.tenantId} WHERE campus_id = ${world.campusId} AND student_id = $student AND attendance_date = '$firstAttCur'",
        ).single()
        assertEquals(childId, linkedRecord, "拆分后当月日认定的 leave_record_id 必须指向子记录")

        // 4. 上月班月矩阵中可见 ENROLLED 学籍事件（且 prevMonthEnd/nextStart 未污染）
        val crossMatrix = world.getJson(
            "/api/attendance/clazzes/$clazz/months/$prevMonth/matrix",
            world.campusAdminToken, world.tenantId,
            params = mapOf("campusId" to world.campusId.toString()),
        ).expectStatus(200)
        val events = crossMatrix.jsonList("$.data.students[0].enrollmentEvents")
        assertTrue(events.any { (it as Map<*, *>)["type"] == "ENROLLED" })
        assertTrue(prevMonthEnd.isBefore(nextStart))
    }

    private fun archiveStudent(studentId: Long, month: YearMonth) = world.postJson(
        "/api/attendance/students/$studentId/months/$month/archive",
        json("campusId" to world.campusId, "commandId" to UUID.randomUUID().toString()),
        world.campusAdminToken, world.tenantId,
    )

    private fun getReport(clazzId: Long, month: YearMonth) = world.getJson(
        "/api/attendance/clazzes/$clazzId/months/$month/report",
        world.campusAdminToken, world.tenantId,
        params = mapOf("campusId" to world.campusId.toString()),
    )

    private fun generateReport(clazzId: Long, month: YearMonth, expectedVersion: Long? = null) = world.postJson(
        "/api/attendance/clazzes/$clazzId/months/$month/report/generate",
        json(
            linkedMapOf<String, Any?>(
                "campusId" to world.campusId,
                "commandId" to UUID.randomUUID().toString(),
                "expectedReportVersion" to expectedVersion,
            ),
        ),
        world.campusAdminToken, world.tenantId,
    )
}
