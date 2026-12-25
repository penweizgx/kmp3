package com.kmpc.enrollment.it

import com.kmpc.contracts.response.ErrorCode
import com.kmpc.enrollment.infrastructure.outbox.EnrollmentEventTypeRegistrar
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * API 层端到端测试：验证家长联系人（端点 57~61 / RM8 / RM9）HTTP 接线、序列化形状与契约错误码。
 * 不覆盖鉴权（由 `ResourceWiringRulesTest` 守卫）；真库性质见 [GuardianContactIntegrationTest]。
 * 详述见 `docs/backend/design-notes/enrollment.md` §6.1。
 */
@SpringBootTest(classes = [GuardianApiTest.TestApplication::class])
@AutoConfigureMockMvc
class GuardianApiTest {

    @SpringBootApplication
    @EntityScan("com.kmpc")
    @org.springframework.context.annotation.Import(AttendanceTransferTestConfiguration::class)
    class TestApplication {

        /** 固定时钟：业务今天恒为 2026-10-15。 */
        @Bean
        fun itClock(): Clock = Clock.fixed(Instant.parse("2026-10-15T00:00:00Z"), ZoneOffset.UTC)

        /** 班级/学期事实的替身（`ClazzQueryPort` 是必需外部依赖，缺了启动失败）。 */
        @Bean
        fun itClazzQueryPort(): InMemoryClazzQueryPort = InMemoryClazzQueryPort()
    }

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var mockMvc: MockMvc

    @Autowired private lateinit var clazzes: InMemoryClazzQueryPort

    private val tenantA: Long = TestTenants.ENROLLMENT_A

    private val campusId: Long = 9_000_501L

    private val clazzA: Long = 9_000_501L

    private val termAutumn: Long = 9_000_000_100L
    private val termAutumnFrom: LocalDate = LocalDate.of(2026, 9, 1)
    private val termAutumnTo: LocalDate = LocalDate.of(2027, 2, 5)

    @BeforeEach
    fun prepareSchema() {
        MySqlTestSupport.ensureTenantClones(dataSource, TestTables.ENROLLMENT_TEMPLATES, TestTables.enrollmentTenantIds())
        MySqlTestSupport.ensureTenantClones(
            dataSource,
            TestTables.OUTBOX_TENANT_TEMPLATES,
            TestTables.enrollmentTenantIds(),
        )
        MySqlTestSupport.deleteAll(dataSource, TestTables.enrollmentAllTables())
        MySqlTestSupport.deleteAll(dataSource, outboxTables())
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))
        MySqlTestSupport.deleteEnrollmentSequences(dataSource, TestTables.enrollmentTenantIds())
        clazzes.clear()
    }

    @AfterEach
    fun assertTemplatesEmpty() {
        TenantContext.clear()
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TestTables.ENROLLMENT_TEMPLATES)
        MySqlTestSupport.deleteAll(dataSource, outboxTables())
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))
    }

    @Test
    fun `新增家长联系人 回执形状与事件类型 Long 一律字符串`() {
        TenantContext.runWith(tenantA) {
            val studentId = registerAndReadId("小明")

            mockMvc.post("/api/enrollment/students/$studentId/guardians") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"name":"  王女士  ","phone":" 13800000001 ","relation":"妈妈",""" +
                    """"commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                // 租户 id(9000801) × 100000 + 序号(2)：序号 1 已被**建档必带**的那条占掉；Long ⇒ 字符串
                jsonPath("$.data.contactId") { value("900080100002") }
                jsonPath("$.data.studentId") { value("$studentId") }
                // 新建走 INSERT ⇒ 该行 opt_version 仍是 0
                jsonPath("$.data.version") { value("0") }
                jsonPath("$.data.eventTypes.length()") { value(1) }
                jsonPath("$.data.eventTypes[0]") { value(EnrollmentEventTypeRegistrar.NAME_GUARDIAN_CONTACT_ADDED) }
            }
        }
    }

    @Test
    fun `学生清单按创建顺序排列 未填的姓名与关系是 JSON null`() {
        TenantContext.runWith(tenantA) {
            val studentId = registerAndReadId("小明")
            val first = addContact(studentId, name = "王女士", phone = "13800000001", relation = "妈妈")
            val second = addContact(studentId, name = null, phone = "13900000002", relation = null)

            val body = mockMvc.get("/api/enrollment/students/$studentId/guardians") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                jsonPath("$.data.studentId") { value("$studentId") }
                // 建档必带 1 条 + 本用例加的 2 条 = 3 条
                jsonPath("$.data.items.length()") { value(3) }
                // items[0] 就是**建档必带**的那条：号码是测试基座号码，姓名/关系都是 JSON null
                jsonPath("$.data.items[0].phone") { value(TEST_GUARDIAN_PHONE) }
                jsonPath("$.data.items[0].name") { doesNotExist() }
                jsonPath("$.data.items[0].relation") { doesNotExist() }
                jsonPath("$.data.items[1].contactId") { value(first) }
                jsonPath("$.data.items[1].name") { value("王女士") }
                jsonPath("$.data.items[1].phone") { value("13800000001") }
                jsonPath("$.data.items[1].relation") { value("妈妈") }
                jsonPath("$.data.items[2].contactId") { value(second) }
                // 「未填」就是 JSON null：不是 ""、不是 "未填写" 这类哨兵
                jsonPath("$.data.items[2].name") { doesNotExist() }
                jsonPath("$.data.items[2].relation") { doesNotExist() }
                // 刻意不分页：数组就是数组，不套分页壳
                jsonPath("$.data.total") { doesNotExist() }
                jsonPath("$.data.totalPages") { doesNotExist() }
            }.andReturn().response.contentAsString
            // 空值字段确实以 null 出现在报文里（全局 Jackson 口径，前端不必区分"缺字段/为空"）
            assertTrue(body.contains("\"name\":null"), "未填的姓名必须是 JSON null：$body")
        }
    }

    @Test
    fun `电话格式非法 90001 学生不存在 50001`() {
        TenantContext.runWith(tenantA) {
            val studentId = registerAndReadId("小明")

            // 固话（需求 N1 的生产口径是手机号）、位数不足、非 1 开头，三种都拒
            listOf("0512-12345678", "1380000000", "23800000001", "   ").forEach { bad ->
                mockMvc.post("/api/enrollment/students/$studentId/guardians") {
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"phone":"$bad","commandId":"${UUID.randomUUID()}"}"""
                }.andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
                }
            }

            // 学生不存在：联系人挂在学生下，"给不存在的学生加家长"必须先说学生不存在
            mockMvc.post("/api/enrollment/students/9999999999/guardians") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"phone":"13800000001","commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.STUDENT_NOT_FOUND.code) }
            }

            // 不存在的学生就连"看清单"也是 50001，而不是空清单（否则拼错 id 会像"这个孩子没登记家长"）
            mockMvc.get("/api/enrollment/students/9999999999/guardians") {
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.STUDENT_NOT_FOUND.code) }
            }
        }
    }

    @Test
    fun `同学生重复电话 90001 不同学生同电话合法`() {
        TenantContext.runWith(tenantA) {
            val studentId = registerAndReadId("小明")
            addContact(studentId, name = "王女士", phone = "13800000001", relation = "妈妈")

            mockMvc.post("/api/enrollment/students/$studentId/guardians") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"name":"王女士（重复）","phone":"13800000001","commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            }

            // 同一个号码挂到另一个孩子名下**合法**：这正是"1 个家长对多个学生"的落地方式
            val siblingId = registerAndReadId("小华")
            addContact(siblingId, name = "王女士", phone = "13800000001", relation = "妈妈")

            // 每个孩子 2 条：建档必带的那条 + 本用例挂上去的同一个号码
            mockMvc.get("/api/enrollment/students/$studentId/guardians") {
            }.andExpect { jsonPath("$.data.items.length()") { value(2) } }
            mockMvc.get("/api/enrollment/students/$siblingId/guardians") {
            }.andExpect { jsonPath("$.data.items.length()") { value(2) } }
        }
    }

    @Test
    fun `更正联系人 变更字段与清空关系`() {
        TenantContext.runWith(tenantA) {
            val studentId = registerAndReadId("小明")
            val contactId = addContact(studentId, name = "王女士", phone = "13800000001", relation = "妈妈")

            mockMvc.post("/api/enrollment/guardians/$contactId/revise") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"name":"王女士","phone":"13800000009","clearRelation":true,""" +
                    """"commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                jsonPath("$.data.contactId") { value(contactId) }
                jsonPath("$.data.studentId") { value("$studentId") }
                // changedFields 顺序固定：name → phone → relation（本次 name 没变，故不在列）
                jsonPath("$.data.changedFields.length()") { value(2) }
                jsonPath("$.data.changedFields[0]") { value("phone") }
                jsonPath("$.data.changedFields[1]") { value("relation") }
                // 更正走 UPDATE ⇒ opt_version 由 0 变 1
                jsonPath("$.data.version") { value("1") }
                jsonPath("$.data.eventTypes[0]") { value(EnrollmentEventTypeRegistrar.NAME_GUARDIAN_CONTACT_REVISED) }
            }

            mockMvc.get("/api/enrollment/students/$studentId/guardians") {
            }.andExpect {
                // items[0] 是建档必带的那条 ⇒ 更正过的是 items[1]
                jsonPath("$.data.items[1].phone") { value("13800000009") }
                jsonPath("$.data.items[1].relation") { doesNotExist() }
            }
        }
    }

    @Test
    fun `更正请求里出现未声明字段被拒绝 90001`() {
        TenantContext.runWith(tenantA) {
            val studentId = registerAndReadId("小明")
            val contactId = addContact(studentId, name = "王女士", phone = "13800000001", relation = "妈妈")

            // 端点 59 与 58 相反：多带的字段**不能**被静默忽略——"更正"默默吃掉 studentId
            // 会让操作人以为归属也改了
            mockMvc.post("/api/enrollment/guardians/$contactId/revise") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"phone":"13800000009","studentId":"$studentId",""" +
                    """"commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            }

            // 被拒的请求没有落库：电话仍是原值
            mockMvc.get("/api/enrollment/students/$studentId/guardians") {
            }.andExpect { jsonPath("$.data.items[1].phone") { value("13800000001") } }
        }
    }

    @Test
    fun `更正到已存在的电话 90001 无实际变化 90001`() {
        TenantContext.runWith(tenantA) {
            val studentId = registerAndReadId("小明")
            val first = addContact(studentId, name = "王女士", phone = "13800000001", relation = "妈妈")
            addContact(studentId, name = "李先生", phone = "13900000002", relation = "爸爸")

            // 撞到同一学生下另一条联系人的号码
            mockMvc.post("/api/enrollment/guardians/$first/revise") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"phone":"13900000002","commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            }

            // 什么都没改（连 name 都没变）：无内容事件不允许产生
            mockMvc.post("/api/enrollment/guardians/$first/revise") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"name":"王女士","commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            }
        }
    }

    @Test
    fun `删除是终态 重复删除含同 commandId 都是 50005`() {
        TenantContext.runWith(tenantA) {
            val studentId = registerAndReadId("小明")
            val contactId = addContact(studentId, name = "王女士", phone = "13800000001", relation = "妈妈")

            val commandId = UUID.randomUUID()
            mockMvc.post("/api/enrollment/guardians/$contactId/remove") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"commandId":"$commandId"}"""
            }.andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                jsonPath("$.data.contactId") { value(contactId) }
                jsonPath("$.data.studentId") { value("$studentId") }
                jsonPath("$.data.version") { value("1") }
                jsonPath("$.data.eventTypes[0]") { value(EnrollmentEventTypeRegistrar.NAME_GUARDIAN_CONTACT_REMOVED) }
            }

            // 终态写：**同一 commandId 也不是**"返回首次结果"，而是 50005
            mockMvc.post("/api/enrollment/guardians/$contactId/remove") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"commandId":"$commandId"}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.GUARDIAN_CONTACT_NOT_FOUND.code) }
            }

            // 换个 commandId 也是 50005（已删除与从未存在刻意不分开报）
            mockMvc.post("/api/enrollment/guardians/$contactId/remove") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.GUARDIAN_CONTACT_NOT_FOUND.code) }
            }

            // 对已删除的联系人做更正同样是 50005
            mockMvc.post("/api/enrollment/guardians/$contactId/revise") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"phone":"13800000009","commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.GUARDIAN_CONTACT_NOT_FOUND.code) }
            }
        }
    }

    @Test
    fun `删除后清单与反查都查不到 但允许重新录入同一号码`() {
        TenantContext.runWith(tenantA) {
            val studentId = registerAndReadId("小明")
            val contactId = addContact(studentId, name = "王女士", phone = "13800000001", relation = "妈妈")

            mockMvc.post("/api/enrollment/guardians/$contactId/remove") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"commandId":"${UUID.randomUUID()}"}"""
            }.andExpect { status { isOk() } }

            // 删掉本条后，清单只剩**建档必带**的那条（D19：建档后允许删到 0，这里删的不是它）
            mockMvc.get("/api/enrollment/students/$studentId/guardians") {
            }.andExpect { jsonPath("$.data.items.length()") { value(1) } }

            mockMvc.get("/api/enrollment/guardians?phone=13800000001") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value("0") }
                jsonPath("$.data.items.length()") { value(0) }
            }

            // D8：逻辑删除后**允许**重新录入同一号码（号码没有被"占用"，事实也没有消失）
            val again = addContact(studentId, name = "王女士", phone = "13800000001", relation = "妈妈")
            mockMvc.get("/api/enrollment/students/$studentId/guardians") {
            }.andExpect {
                jsonPath("$.data.items.length()") { value(2) }
                jsonPath("$.data.items[1].contactId") { value(again) }
            }
        }
    }

    @Test
    fun `同一 commandId 重放返回首次结果`() {
        TenantContext.runWith(tenantA) {
            val studentId = registerAndReadId("小明")
            val commandId = UUID.randomUUID()
            val body = """{"name":"王女士","phone":"13800000001","relation":"妈妈","commandId":"$commandId"}"""

            mockMvc.post("/api/enrollment/students/$studentId/guardians") {
                contentType = MediaType.APPLICATION_JSON
                content = body
            }.andExpect {
                status { isOk() }
                // 建档必带的那条占了联系人序号 1 ⇒ 本条的号是 2
                jsonPath("$.data.contactId") { value("900080100002") }
            }

            // 重放：返回首次回执，不新建第二行、不报"重复电话"
            mockMvc.post("/api/enrollment/students/$studentId/guardians") {
                contentType = MediaType.APPLICATION_JSON
                content = body
            }.andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                jsonPath("$.data.contactId") { value("900080100002") }
            }

            mockMvc.get("/api/enrollment/students/$studentId/guardians") {
            }.andExpect { jsonPath("$.data.items.length()") { value(2) } }
        }
    }

    @Test
    fun `LEFT 学生仍可维护联系人`() {
        TenantContext.runWith(tenantA) {
            val studentId = registerAndReadId("小明")

            mockMvc.post("/api/enrollment/students/$studentId/leave") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"leftDate":"2026-10-15","reason":"随家迁出","commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.status") { value("LEFT") }
            }

            // D6：联系人记录的是"怎么联系这个家庭"，孩子毕业后这个事实仍然有用
            val contactId = addContact(studentId, name = "王女士", phone = "13800000001", relation = "妈妈")
            mockMvc.post("/api/enrollment/guardians/$contactId/revise") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"relation":"母亲","commandId":"${UUID.randomUUID()}"}"""
            }.andExpect { status { isOk() } }
            mockMvc.get("/api/enrollment/students/$studentId/guardians") {
                // items[0] 是建档必带的那条；被更正的是 items[1]
            }.andExpect { jsonPath("$.data.items[1].relation") { value("母亲") } }
        }
    }

    @Test
    fun `按电话反查 分页形状与主班展示名 phone 缺失 90001`() {
        TenantContext.runWith(tenantA) {
            givenClazz()
            val studentId = registerAndReadId("小明")
            assignAndReadId(studentId, clazzA, "PRIMARY", termAutumnFrom.toString())
            val first = addContact(studentId, name = "王女士", phone = "13800000001", relation = "妈妈")

            // 同一号码挂到第二个孩子名下（多胞胎/兄弟姐妹），反查必须给出两行
            val siblingId = registerAndReadId("小华")
            val second = addContact(siblingId, name = "王女士", phone = "13800000001", relation = "妈妈")

            mockMvc.get("/api/enrollment/guardians?phone=13800000001") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                jsonPath("$.data.items.length()") { value(2) }
                jsonPath("$.data.page") { value(1) }
                jsonPath("$.data.size") { value(20) }
                // Long ⇒ 字符串
                jsonPath("$.data.total") { value("2") }
                jsonPath("$.data.totalPages") { value(1) }
                jsonPath("$.data.asOfDate") { value("2026-10-15") }
                // 排序 studentId 升序：先建档的孩子在前
                jsonPath("$.data.items[0].studentId") { value("$studentId") }
                jsonPath("$.data.items[0].studentName") { value("小明") }
                jsonPath("$.data.items[0].studentStatus") { value("ACTIVE") }
                jsonPath("$.data.items[0].primaryClazzId") { value("$clazzA") }
                jsonPath("$.data.items[0].primaryClazzDisplayName") { value("中班·太阳班") }
                jsonPath("$.data.items[0].contactId") { value(first) }
                jsonPath("$.data.items[0].contactName") { value("王女士") }
                jsonPath("$.data.items[0].phone") { value("13800000001") }
                jsonPath("$.data.items[0].relation") { value("妈妈") }
                // 没分班的孩子：主班字段缺省，而不是编一个空班级
                jsonPath("$.data.items[1].studentId") { value("$siblingId") }
                jsonPath("$.data.items[1].contactId") { value(second) }
                jsonPath("$.data.items[1].primaryClazzId") { doesNotExist() }
                jsonPath("$.data.items[1].primaryClazzDisplayName") { doesNotExist() }
            }

            // 分页：size=1 ⇒ 两页，第一页只有第一行
            mockMvc.get("/api/enrollment/guardians?phone=13800000001&page=1&size=1") {
            }.andExpect {
                jsonPath("$.data.items.length()") { value(1) }
                jsonPath("$.data.total") { value("2") }
                jsonPath("$.data.totalPages") { value(2) }
                jsonPath("$.data.items[0].studentId") { value("$studentId") }
            }
            mockMvc.get("/api/enrollment/guardians?phone=13800000001&page=2&size=1") {
            }.andExpect {
                jsonPath("$.data.items.length()") { value(1) }
                jsonPath("$.data.items[0].studentId") { value("$siblingId") }
            }

            // phone 必填：缺失不是"返回空列表"，而是参数非法（查空号码没有语义）
            mockMvc.get("/api/enrollment/guardians") {
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            }
            mockMvc.get("/api/enrollment/guardians?phone=1380000000") {
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            }
        }
    }

    @Test
    fun `建档必带联系人 缺字段与空数组都是 90001 带了才建档`() {
        TenantContext.runWith(tenantA) {
            // 缺字段 ⇒ Jackson 给 null，与空数组落到**同一条**应用层守卫（都是 90001，
            // 而不是"没带"走 90002 REQUEST_BODY_UNREADABLE、"带了空数组"走 90001）
            mockMvc.post("/api/enrollment/students") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"name":"小明","birthDate":"2020-03-01","commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            }
            mockMvc.post("/api/enrollment/students") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"name":"小明","guardians":[],"commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            }
            // 两次被拒都没有建档（原子性：校验先于任何写入）
            mockMvc.get("/api/enrollment/students") {
            }.andExpect { jsonPath("$.data.total") { value("0") } }

            // 带两位联系人：回执给出摘要（Long ⇒ 字符串），且立刻能从端点 57 查到
            val body = mockMvc.post("/api/enrollment/students") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"name":"小明","birthDate":"2020-03-01","guardians":[""" +
                    """{"name":"王女士","phone":"13800000001","relation":"妈妈"},""" +
                    """{"phone":"13900000002"}],"commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                jsonPath("$.data.guardians.length()") { value(2) }
                jsonPath("$.data.guardians[0].contactId") { value("900080100001") }
                jsonPath("$.data.guardians[0].phone") { value("13800000001") }
                jsonPath("$.data.guardians[1].contactId") { value("900080100002") }
            }.andReturn().response.contentAsString
            val studentId = Regex("\"studentId\":\"(\\d+)\"").find(body)!!.groupValues[1]

            mockMvc.get("/api/enrollment/students/$studentId/guardians") {
            }.andExpect { jsonPath("$.data.items.length()") { value(2) } }
        }
    }

    // ── 夹具 ───────────────────────────────────────────────────────────────

    private fun givenClazz() {
        clazzes.putTerm(termAutumn, termAutumnFrom, termAutumnTo)
        clazzes.putClazz(
            clazzId = clazzA,
            campusId = campusId,
            name = "太阳班",
            displayName = "中班·太阳班",
            startTermId = termAutumn,
            endTermId = 9_000_000_200L,
            effectiveFromDate = termAutumnFrom,
            effectiveToDate = termAutumnTo,
        )
    }

    private fun registerAndReadId(name: String): Long {
        val body = mockMvc.post("/api/enrollment/students") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"$name","birthDate":"2020-03-01",${guardiansJson()},"commandId":"${UUID.randomUUID()}"}"""
        }.andReturn().response.contentAsString
        return Regex("\"studentId\":\"(\\d+)\"").find(body)!!.groupValues[1].toLong()
    }

    private fun addContact(studentId: Long, name: String?, phone: String, relation: String?): String {
        val nameJson = name?.let { "\"name\":\"$it\"," } ?: ""
        val relationJson = relation?.let { "\"relation\":\"$it\"," } ?: ""
        val body = mockMvc.post("/api/enrollment/students/$studentId/guardians") {
            contentType = MediaType.APPLICATION_JSON
            content = "{$nameJson$relationJson\"phone\":\"$phone\",\"commandId\":\"${UUID.randomUUID()}\"}"
        }.andReturn().response.contentAsString
        return Regex("\"contactId\":\"(\\d+)\"").find(body)!!.groupValues[1]
    }

    private fun assignAndReadId(studentId: Long, clazzId: Long, type: String, validFrom: String): Long {
        val body = mockMvc.post("/api/enrollment/clazz-memberships") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"studentId":"$studentId","clazzId":"$clazzId","membershipType":"$type",""" +
                """"validFrom":"$validFrom","commandId":"${UUID.randomUUID()}"}"""
        }.andReturn().response.contentAsString
        return Regex("\"membershipId\":\"(\\d+)\"").find(body)!!.groupValues[1].toLong()
    }

    private fun outboxTables(): List<String> =
        TestTables.templatesWithClones(TestTables.OUTBOX_TENANT_TEMPLATES, TestTables.enrollmentTenantIds())
}
