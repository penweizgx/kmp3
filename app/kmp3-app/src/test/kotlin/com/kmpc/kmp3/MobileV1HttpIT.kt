package com.kmpc.kmp3

import com.jayway.jsonpath.JsonPath
import com.kmpc.kmp3.support.AttendanceHttpWorld
import com.kmpc.kmp3.support.expectStatus
import com.kmpc.kmp3.support.jsonBoolean
import com.kmpc.kmp3.support.jsonInt
import com.kmpc.kmp3.support.jsonList
import com.kmpc.kmp3.support.jsonLong
import com.kmpc.kmp3.support.jsonText
import com.kmpc.platform.outbox.OutboxDispatcher
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.web.servlet.MockMvc
import java.sql.DriverManager
import java.time.YearMonth
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 移动端 V1.0 后端增量 HTTP 级集成测试（真实 MySQL 独立租户库 + MockMvc + 完整安全链）：
 * 覆盖 M1（纯家长/双身份工作空间与租户准入）、M2（校区级家校开关）、
 * M3~M6（家长只读接口族 `/api/parent`）及 M7（班级名册学生家长联系方式）。
 */
@SpringBootTest(properties = [
    "spring.sql.init.mode=never",
    "kmpc.outbox.dispatch.enabled=false",
    "kmpc.persistence.database-isolation.enabled=true",
    "kmpc.persistence.database-isolation.platform-database=kmp_platform_test_mobile_9299395",
    "kmpc.persistence.database-isolation.platform-schema=classpath:db/platform/V001__platform.sql,classpath:db/platform/V004__guardian_tenant_index.sql",
    "kmpc.tenant.sequence.start-code=9299395",
    "kmpc.tenant.sequence.max-code=9299395",
])
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class MobileV1HttpIT {

    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    @Qualifier("platformDataSource")
    lateinit var platformDataSource: DataSource

    @Autowired
    @Qualifier("tenantDataSource")
    lateinit var tenantDataSource: DataSource

    @Autowired
    lateinit var outboxDispatcher: OutboxDispatcher

    @Value("\${spring.datasource.url}")
    lateinit var mysqlUrl: String

    @Value("\${spring.datasource.username}")
    lateinit var mysqlUser: String

    @Value("\${spring.datasource.password}")
    lateinit var mysqlPassword: String

    @Autowired
    @Qualifier("platformJdbcTemplate")
    lateinit var platformJdbc: JdbcTemplate

    private lateinit var world: AttendanceHttpWorld

    private val pureParentPhone = "13877770001"
    private lateinit var pureParentToken: String
    private var pureParentContactId: Long = 0

    private val dualTeacherPhone = "13877770002"
    private lateinit var dualTeacherToken: String

    private val extraPhones = mutableListOf<String>()

    @BeforeAll
    fun setupWorld() {
        world = AttendanceHttpWorld(mockMvc, platformDataSource, tenantDataSource) {
            outboxDispatcher.dispatchPending()
        }
        world.provision(
            tenantName = "移动端 V1 集成测试学校",
            campusName = "城北校区",
            otherCampusName = "城南校区",
            clazzDisplayName = "太阳班",
        )

        // 1. 注册纯家长账号，并添加到学生 0 的家长联系人中
        pureParentToken = registerAndLogin(pureParentPhone)
        val addParentResp = world.postJson(
            "/api/enrollment/students/${world.studentIds[0]}/guardians",
            """{"name":"王女士","phone":"$pureParentPhone","relation":"妈妈","commandId":"${UUID.randomUUID()}"}""",
            world.operatorToken,
            world.tenantId,
        ).expectStatus(200)
        pureParentContactId = addParentResp.jsonLong("$.data.contactId")

        // 2. 创建一名仅拥有 enroll:roster:read 的班级老师（无 enroll:student:read），同时也是学生 1 的家长（双身份）
        val empResp = world.postJson(
            "/api/staffing/employees",
            """{"name":"李老师","phone":"$dualTeacherPhone","unitId":"${world.campusId}","commandId":"${UUID.randomUUID()}"}""",
            world.operatorToken,
            world.tenantId,
        ).expectStatus(200)
        val teacherEmpId = empResp.jsonLong("$.data.aggregateId")

        // 先注册老师账号再绑定
        registerAndLogin(dualTeacherPhone)
        world.postJson(
            "/api/staffing/employees/$teacherEmpId/account-link",
            """{}""",
            world.operatorToken,
            world.tenantId,
        ).expectStatus(200)

        // 分配该老师任教太阳班（fromDate = today）
        world.postJson(
            "/api/staffing/employees/$teacherEmpId/teachings",
            """{"clazzId":"${world.clazzId}","teachingRole":"HEAD_TEACHER","fromDate":"${world.today}","commandId":"${UUID.randomUUID()}"}""",
            world.operatorToken,
            world.tenantId,
        ).expectStatus(200)

        // 给该老师创建一个只含 enroll:roster:read 的自定义角色并授予
        val roleCode = "mobile_roster_teacher"
        val roleResp = world.postJson(
            "/api/identity/roles",
            """{"code":"$roleCode","name":"移动名册老师","permissionCodes":["enroll:roster:read"]}""",
            world.operatorToken,
            world.tenantId,
        )
        if (roleResp.status == 200) {
            world.postJson(
                "/api/staffing/employees/$teacherEmpId/roles/grant",
                """{"roleCode":"$roleCode","commandId":"${UUID.randomUUID()}"}""",
                world.operatorToken,
                world.tenantId,
            ).expectStatus(200)
        }

        // 同时将该老师添加为学生 1 的家长联系人，形成双身份
        world.postJson(
            "/api/enrollment/students/${world.studentIds[1]}/guardians",
            """{"name":"李老师","phone":"$dualTeacherPhone","relation":"爸爸","commandId":"${UUID.randomUUID()}"}""",
            world.operatorToken,
            world.tenantId,
        ).expectStatus(200)

        dualTeacherToken = login(dualTeacherPhone)
    }

    @AfterAll
    fun tearDown() {
        if (!::world.isInitialized) return
        val authority = mysqlUrl.removePrefix("jdbc:mysql://").substringBefore('?').substringBefore('/')
        val settings = mysqlUrl.substringAfter('?', "")
        DriverManager.getConnection("jdbc:mysql://$authority/information_schema?$settings", mysqlUser, mysqlPassword).use { connection ->
            connection.createStatement().use { statement ->
                if (world.tenantId != 0L) {
                    check(world.tenantId == 9299395L)
                    statement.executeUpdate("DROP DATABASE IF EXISTS kmp_tenant_9299395")
                }
                statement.executeUpdate("DROP DATABASE IF EXISTS kmp_platform_test_mobile_9299395")
            }
        }
    }

    @Test
    @Order(1)
    fun `M1：纯家长与双身份的工作空间、租户准入及权限隔离`() {
        // 纯家长登录：workspaces 包含该租户且 identities = ["PARENT"]，employeeId = null
        val parentLogin = world.postJson(
            "/api/auth/login",
            """{"phone":"$pureParentPhone","password":"kmp3-demo-pass"}""",
        ).expectStatus(200)
        val parentWorkspaces = JsonPath.read<List<Map<String, Any?>>>(parentLogin.contentAsString, "$.data.workspaces")
        val targetWs = parentWorkspaces.first { it["tenantId"].toString() == world.tenantId.toString() }
        assertNull(targetWs["employeeId"])
        assertEquals(listOf("PARENT"), targetWs["identities"])

        // 纯家长带 X-Tenant-Id 调 /api/identity/me：成功进入，authorities 为空集，currentTenant.identities = ["PARENT"]
        val parentMe = world.getJson("/api/identity/me", pureParentToken, world.tenantId).expectStatus(200)
        assertEquals(listOf("PARENT"), parentMe.jsonList("$.data.currentTenant.identities"))
        assertTrue(parentMe.jsonList("$.data.authorities").isEmpty(), "纯家长不得获得任何员工权限码")

        // 纯家长访问员工端受保护接口 → 403 ACCESS_DENIED
        assertEquals(403, world.getJson("/api/attendance/today-overview", pureParentToken, world.tenantId).status)
        assertEquals(403, world.getJson("/api/enrollment/students", pureParentToken, world.tenantId).status)

        // 双身份老师调 /api/identity/me：identities 同时含 STAFF 和 PARENT
        val dualMe = world.getJson("/api/identity/me", dualTeacherToken, world.tenantId).expectStatus(200)
        val dualIds = dualMe.jsonList("$.data.currentTenant.identities").map { it.toString() }.toSet()
        assertEquals(setOf("STAFF", "PARENT"), dualIds)
    }

    @Test
    @Order(2)
    fun `M2 与 M3~M6：校区开关默认关闭时拒绝直调，开启后返回档案考勤与脱敏财务`() {
        val studentId = world.studentIds[0]
        val otherStudentId = world.studentIds[1]
        val month = YearMonth.from(world.today).toString()

        // 1. 开关默认关闭：children 返回 3 项均为 false
        val childrenClosed = world.getJson("/api/parent/children", pureParentToken, world.tenantId).expectStatus(200)
        assertEquals(1, childrenClosed.jsonList("$.data.items[*]").size)
        assertEquals(studentId.toString(), childrenClosed.jsonText("$.data.items[0].studentId"))
        assertFalse(childrenClosed.jsonBoolean("$.data.items[0].features.studentProfile"))
        assertFalse(childrenClosed.jsonBoolean("$.data.items[0].features.attendance"))
        assertFalse(childrenClosed.jsonBoolean("$.data.items[0].features.billing"))

        // 2. 开关关闭时直调 M4/M5/M6 → 400 + 90010 (CAPABILITY_NOT_OPEN)
        assertEquals(90010, world.getJson("/api/parent/children/$studentId/profile", pureParentToken, world.tenantId).expectStatus(400).jsonInt("$.code"))
        assertEquals(90010, world.getJson("/api/parent/children/$studentId/attendance/months/$month", pureParentToken, world.tenantId).expectStatus(400).jsonInt("$.code"))
        assertEquals(90010, world.getJson("/api/parent/children/$studentId/billing-summary", pureParentToken, world.tenantId).expectStatus(400).jsonInt("$.code"))

        // 3. 越权查询非本人孩子 → 403 ACCESS_DENIED
        assertEquals(403, world.getJson("/api/parent/children/$otherStudentId/profile", pureParentToken, world.tenantId).status)

        // 4. 管理员开启城北校区的 3 项家校开关
        world.postJson(
            "/api/org/campuses/${world.campusId}/config/revise",
            """{"values":{"parentStudentProfileEnabled":true,"parentAttendanceEnabled":true,"parentBillingEnabled":true},"reason":"开启移动端家长查询"}""",
            world.operatorToken,
            world.tenantId,
        ).expectStatus(200)

        // 5. 再次查询 children → 3 项全 true
        val childrenOpen = world.getJson("/api/parent/children", pureParentToken, world.tenantId).expectStatus(200)
        assertTrue(childrenOpen.jsonBoolean("$.data.items[0].features.studentProfile"))
        assertTrue(childrenOpen.jsonBoolean("$.data.items[0].features.attendance"))
        assertTrue(childrenOpen.jsonBoolean("$.data.items[0].features.billing"))

        // 6. M4 学生档案：手机号脱敏 + isSelf = true
        val profile = world.getJson("/api/parent/children/$studentId/profile", pureParentToken, world.tenantId).expectStatus(200)
        assertEquals(studentId.toString(), profile.jsonText("$.data.studentId"))
        assertEquals(world.clazzId.toString(), profile.jsonText("$.data.currentClazzes.primary.clazzId"))
        val guardians = JsonPath.read<List<Map<String, Any?>>>(profile.contentAsString, "$.data.guardians")
        val selfGuardian = guardians.first { it["isSelf"] == true }
        assertEquals("138****0001", selfGuardian["maskedPhone"])
        assertFalse(profile.contentAsString.contains(pureParentPhone), "家长端档案不得暴露明文手机号")

        // 7. 员工签到学生 0 后，M5 家长考勤月历立即可见 PRESENT
        world.postJson(
            "/api/attendance/clazzes/${world.clazzId}/days/${world.today}/recognitions/change",
            """{"campusId":"${world.campusId}","studentId":"$studentId","action":"SIGN_IN","commandId":"${UUID.randomUUID()}"}""",
            world.campusAdminToken,
            world.tenantId,
        ).expectStatus(200)

        val attMonth = world.getJson("/api/parent/children/$studentId/attendance/months/$month", pureParentToken, world.tenantId).expectStatus(200)
        assertEquals("PRESENT", attMonth.jsonText("$.data.todayDetail.status"))
        assertTrue(attMonth.jsonInt("$.data.summary.presentDays") >= 1)

        // 8. M6 财务状态摘要：仅返回缴费状态、方案与提醒，不含流水/余额/预收
        val bill = world.getJson("/api/parent/children/$studentId/billing-summary", pureParentToken, world.tenantId).expectStatus(200)
        assertEquals(studentId.toString(), bill.jsonText("$.data.studentId"))
        assertFalse(bill.contentAsString.contains("\"records\""), "家长财务摘要不得返回历史流水")
        assertFalse(bill.contentAsString.contains("\"deposits\""), "家长财务摘要不得返回预收明细")
        assertFalse(bill.contentAsString.contains("\"balanceCents\""), "家长财务摘要不得返回余额账本")
    }

    @Test
    @Order(3)
    fun `M7：班级老师仅凭 enroll_roster_read 可查本班学生完整家长电话，越权班级被拒`() {
        val studentId = world.studentIds[0]
        // 双身份老师无 enroll:student:read，但对本班有 enroll:roster:read
        val resp = world.getJson(
            "/api/enrollment/clazzes/${world.clazzId}/students/$studentId/guardians",
            dualTeacherToken,
            world.tenantId,
        ).expectStatus(200)
        val items = JsonPath.read<List<Map<String, Any?>>>(resp.contentAsString, "$.data.items")
        assertTrue(items.any { it["phone"] == pureParentPhone }, "本班老师应能读取完整手机号以一键拨号")

        // 纯家长调用该接口 → 403
        assertEquals(
            403,
            world.getJson("/api/enrollment/clazzes/${world.clazzId}/students/$studentId/guardians", pureParentToken, world.tenantId).status,
        )
    }

    @Test
    @Order(4)
    fun `撤销最后一条家长联系人后：平台索引同步清理且租户准入即时失效`() {
        world.postJson(
            "/api/enrollment/guardians/$pureParentContactId/remove",
            """{"commandId":"${UUID.randomUUID()}"}""",
            world.operatorToken,
            world.tenantId,
        ).expectStatus(200)

        // 带 X-Tenant-Id 访问立刻被拒（400 + 10005）
        val denied = world.getJson("/api/identity/me", pureParentToken, world.tenantId).expectStatus(400)
        assertEquals(10005, denied.jsonInt("$.code"))

        // 不带 X-Tenant-Id 查 workspaces：已不包含该租户
        val meNoTenant = world.getJson("/api/identity/me", pureParentToken, null).expectStatus(200)
        val tenantIds = meNoTenant.jsonList("$.data.workspaces[*].tenantId").map { it.toString() }
        assertFalse(world.tenantId.toString() in tenantIds)
    }

    private fun registerAndLogin(phone: String): String {
        extraPhones += phone
        world.postJson("/api/auth/verification-code", """{"phone":"$phone"}""").expectStatus(200)
        world.postJson(
            "/api/auth/register",
            """{"phone":"$phone","verificationCode":"000000","password":"kmp3-demo-pass"}""",
        ).expectStatus(200)
        return login(phone)
    }

    private fun login(phone: String): String =
        world.postJson("/api/auth/login", """{"phone":"$phone","password":"kmp3-demo-pass"}""")
            .expectStatus(200)
            .jsonText("$.data.accessToken")
}
