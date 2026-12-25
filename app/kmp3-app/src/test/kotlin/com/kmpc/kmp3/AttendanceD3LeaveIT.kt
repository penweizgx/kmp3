package com.kmpc.kmp3

import com.jayway.jsonpath.JsonPath
import com.kmpc.identityaccess.application.role.DefineRoleHandler
import com.kmpc.kmp3.support.AttendanceHttpWorld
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
import kotlin.test.assertNotEquals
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
 * D3 首批的 HTTP 级真库验证：请假类型、申请/有效记录查询、批准/驳回/直接登记。
 *
 * 待受理申请由受控测试数据直接落库构造（不新增测试专用端点），与生产读取路径完全一致。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class AttendanceD3LeaveIT {

    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var dataSource: DataSource
    @Autowired private lateinit var defineRoles: DefineRoleHandler

    private lateinit var world: AttendanceHttpWorld
    private var approveStudentId = 0L
    private var rejectStudentId = 0L
    private var registerStudentId = 0L
    private var conflictStudentId = 0L
    private var approveApplicationId = 0L
    private var rejectApplicationId = 0L
    private val today get() = world.today

    @BeforeAll
    fun provisionWorld() {
        world = AttendanceHttpWorld(mockMvc, dataSource)
        world.provision(
            tenantName = "考勤 D3 请假机构", campusName = "本部校区", otherCampusName = "分校区",
            clazzDisplayName = "太阳班", studentNames = listOf("请假甲", "请假乙", "请假丙", "请假丁"),
        )
        approveStudentId = world.studentIds[0]
        rejectStudentId = world.studentIds[1]
        registerStudentId = world.studentIds[2]
        conflictStudentId = world.studentIds[3]
        approveApplicationId = seedApplication(approveStudentId, today, today)
        rejectApplicationId = seedApplication(rejectStudentId, today, today)
    }

    @AfterAll
    fun cleanWorld() {
        if (::world.isInitialized) world.cleanup()
    }

    @Test
    @Order(1)
    fun `请假类型与申请列表按对象授权返回`() {
        val types = world.getJson("/api/attendance/leave-types", world.campusAdminToken, world.tenantId,
            params = mapOf("campusId" to world.campusId.toString())).expectStatus(200)
        val codes = types.jsonList("$.data[*].code").map { it.toString() }
        assertTrue(codes.containsAll(listOf("SICK_LEAVE", "PERSONAL_LEAVE", "SUSPENSION")))
        assertTrue(types.jsonList("$.data[*].isSuspension").any { it == true })

        val page = world.getJson("/api/attendance/leave-applications", world.campusAdminToken, world.tenantId,
            params = mapOf("campusId" to world.campusId.toString(), "status" to "PENDING_REVIEW")).expectStatus(200)
        assertEquals(2, page.jsonInt("$.data.total"))
        val ids = page.jsonList("$.data.items[*].applicationId").map { it.toString() }
        assertTrue(ids.containsAll(listOf(approveApplicationId.toString(), rejectApplicationId.toString())))

        val detail = world.getJson("/api/attendance/leave-applications/$approveApplicationId", world.campusAdminToken, world.tenantId,
            params = mapOf("campusId" to world.campusId.toString())).expectStatus(200)
        assertEquals("PENDING_REVIEW", detail.jsonText("$.data.status"))
        assertEquals("0", detail.jsonText("$.data.version"))

        assertEquals(403, world.getJson("/api/attendance/leave-applications", world.noPermissionToken, world.tenantId,
            params = mapOf("campusId" to world.campusId.toString())).status)
    }

    @Test
    @Order(2)
    fun `驳回只改申请且原因必填`() {
        val detail = world.getJson("/api/attendance/leave-applications/$rejectApplicationId", world.campusAdminToken, world.tenantId,
            params = mapOf("campusId" to world.campusId.toString())).expectStatus(200)
        val version = detail.jsonText("$.data.version").toLong()
        assertEquals(400, decision("reject", rejectApplicationId, version, reason = " ", commandId = UUID.randomUUID()).status)
        val rejected = decision("reject", rejectApplicationId, version, reason = "证明不全", commandId = UUID.randomUUID()).expectStatus(200)
        assertEquals("REJECTED", rejected.jsonText("$.data.status"))
        assertTrue(rejected.jsonList("$.data.coveredDates").isEmpty(), "驳回不得生成任何覆盖日")
        assertEquals(
            0L,
            MySqlTestSupport.count(dataSource, "t_effective_leave_${world.tenantId}", "student_id = $rejectStudentId"),
            "驳回不得写有效记录",
        )
        val after = world.getJson("/api/attendance/leave-applications/$rejectApplicationId", world.campusAdminToken, world.tenantId,
            params = mapOf("campusId" to world.campusId.toString())).expectStatus(200)
        assertEquals("REJECTED", after.jsonText("$.data.status"))
        assertEquals("证明不全", after.jsonText("$.data.decisionReason"))
        assertEquals(90009, decision("reject", rejectApplicationId, version, reason = "再拒绝", commandId = UUID.randomUUID()).jsonInt("$.code"))
    }

    @Test
    @Order(3)
    fun `通过待受理申请整单生成有效记录与日认定`() {
        val response = decision("approve", approveApplicationId, 0, commandId = UUID.randomUUID()).expectStatus(200)
        val recordId = response.jsonText("$.data.recordId")
        val covered = response.jsonList("$.data.coveredDates").map { it.toString() }
        assertEquals(listOf(today.toString()), covered)
        val effective = world.getJson("/api/attendance/effective-leaves/$recordId", world.campusAdminToken, world.tenantId,
            params = mapOf("campusId" to world.campusId.toString())).expectStatus(200)
        assertEquals("ACTIVE", effective.jsonText("$.data.status"))
        assertEquals("APPLICATION", effective.jsonText("$.data.sourceType"))
        assertEquals(approveApplicationId.toString(), effective.jsonText("$.data.sourceApplicationId"))
        val roster = world.roster().expectStatus(200)
        val item = JsonPath.read<List<Map<String, Any?>>>(roster.contentAsString, "$.data.items")
            .single { it["studentId"].toString() == approveStudentId.toString() }
        assertEquals("ON_LEAVE", item["status"])
        val application = world.getJson("/api/attendance/leave-applications/$approveApplicationId", world.campusAdminToken, world.tenantId,
            params = mapOf("campusId" to world.campusId.toString())).expectStatus(200)
        assertEquals("APPROVED", application.jsonText("$.data.status"))
    }

    @Test
    @Order(4)
    fun `已签到与重复覆盖分别为60004且整单不生效`() {
        world.change(conflictStudentId, "SIGN_IN").expectStatus(200)
        val seeded = seedApplication(conflictStudentId, today, today)
        val conflict = decision("approve", seeded, 0, commandId = UUID.randomUUID())
        assertEquals(400, conflict.status)
        assertEquals(60004, conflict.jsonInt("$.code"))
        assertEquals("ALREADY_PRESENT", conflict.jsonText("$.data.reasonCode"))
        assertEquals(0L, MySqlTestSupport.count(dataSource, "t_effective_leave_${world.tenantId}", "student_id = $conflictStudentId"))
        val stillPending = world.getJson("/api/attendance/leave-applications/$seeded", world.campusAdminToken, world.tenantId,
            params = mapOf("campusId" to world.campusId.toString())).expectStatus(200)
        assertEquals("PENDING_REVIEW", stillPending.jsonText("$.data.status"), "冲突时申请保持待受理")

        val repeated = register(registerStudentId, today, UUID.randomUUID()).expectStatus(200)
        assertTrue(repeated.jsonList("$.data.coveredDates").isNotEmpty())
        val duplicate = register(registerStudentId, today, UUID.randomUUID())
        assertEquals(400, duplicate.status)
        assertEquals(60004, duplicate.jsonInt("$.code"))
        assertEquals("ON_LEAVE", duplicate.jsonText("$.data.reasonCode"))
    }

    @Test
    @Order(5)
    fun `直接登记生成有效记录且同命令重放返回首次回执`() {
        val date = today.minusDays(1)
        if (world.roster(date = date).jsonBoolean("$.data.calendarDay.attendanceDay")) {
            val commandId = UUID.randomUUID()
            val first = register(registerStudentId, date, commandId).expectStatus(200)
            val recordId = first.jsonText("$.data.recordId")
            val replay = register(registerStudentId, date, commandId).expectStatus(200)
            assertEquals(recordId, replay.jsonText("$.data.recordId"))
            assertEquals(1L, MySqlTestSupport.count(dataSource, "t_effective_leave_${world.tenantId}",
                "student_id = $registerStudentId and from_date = '$date'"))
        }
        val beforeEnrollment = world.termStart.minusDays(1)
        val outside = register(registerStudentId, beforeEnrollment, UUID.randomUUID())
        assertTrue(outside.status == 400, "班级在读期外或非应考勤日必须拒绝，实际：${outside.contentAsString}")
    }

    private fun decision(action: String, applicationId: Long, version: Long, reason: String? = null, commandId: UUID) =
        world.postJson(
            "/api/attendance/leave-applications/$applicationId/$action",
            json(mapOf("campusId" to world.campusId, "expectedVersion" to version, "reason" to reason, "commandId" to commandId.toString())),
            world.campusAdminToken, world.tenantId,
        )

    private fun register(studentId: Long, date: LocalDate, commandId: UUID) =
        world.postJson(
            "/api/attendance/effective-leaves/register",
            json(mapOf(
                "campusId" to world.campusId, "studentId" to studentId, "fromDate" to date.toString(),
                "toDate" to date.toString(), "type" to "SICK_LEAVE", "reason" to "家长电话请假",
                "commandId" to commandId.toString(),
            )),
            world.campusAdminToken, world.tenantId,
        )

    /** 受控测试数据：直接落一条待受理申请（D3 无提交端点，家长入口属 D6）。 */
    private fun seedApplication(studentId: Long, from: LocalDate, to: LocalDate): Long {
        val id = ((System.nanoTime() % 1_000_000_000L) + 1_900_000_000_000_000_000L)
        val now = System.currentTimeMillis()
        MySqlTestSupport.execute(dataSource,
            "INSERT INTO t_leave_application_${world.tenantId} " +
                "(id, tenant_id, campus_id, student_id, from_date, to_date, leave_type, reason, source_type, status, " +
                " opt_created_at, opt_modified_at, opt_version, opt_deleted) VALUES " +
                "($id, ${world.tenantId}, ${world.campusId}, $studentId, '$from', '$to', 'SICK_LEAVE', '家长提交', " +
                " 'APPLICATION', 'PENDING_REVIEW', $now, $now, 0, 0)",
        )
        return id
    }
}
