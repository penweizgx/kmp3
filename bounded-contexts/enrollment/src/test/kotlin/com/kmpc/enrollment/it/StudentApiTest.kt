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
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test

/**
 * api 层端到端测试：HTTP → 命令/查询 → 分表（端点 47/48）。
 *
 * 这一层证明的是**接线**，不是业务规则（后者由 `StudentTest` 与 `StudentIntegrationTest` 覆盖）：
 * 1. 控制器把请求翻译成正确的命令，`commandId` 从请求体进来、租户从上下文进来；
 * 2. 返回体形状就是 `docs/API.md` §3.10 写的那个：外壳 `{code,data,msg}`、
 *    分页壳 `{items,page,size,total,totalPages,asOfDate}`、**`Long` 序列化成字符串**；
 * 3. 用户能修的错都是 `400 + 90001`（不是 500、也不是 404）。
 *
 * ## 租户上下文从哪来（本测试的边界）
 *
 * 生产里租户上下文由请求链路上的过滤器建立（`X-Tenant-Id` + 有效员工关系校验），
 * 那属于组合根（`app/kmp3-app`），不在本模块里，因此本测试在 MockMvc 调用前直接用
 * `TenantContext.runWith` 建立上下文（MockMvc 与测试同线程 ⇒ 对请求处理线程可见）。
 *
 * 本测试**不覆盖鉴权**：控制器上的 `@PreAuthorize` 由组合根的 `@EnableMethodSecurity` 生效，
 * 本模块刻意不引 security starter（见 `build.gradle.kts`）。权限码"声明 ↔ 消费"的一致性
 * 由 `ResourceWiringRulesTest` 钉住。
 */
@SpringBootTest(classes = [StudentApiTest.TestApplication::class])
@AutoConfigureMockMvc
class StudentApiTest {

    @SpringBootApplication
    @EntityScan("com.kmpc")
    @org.springframework.context.annotation.Import(AttendanceTransferTestConfiguration::class)
    class TestApplication {

        /** 固定时钟：`asOfDate` 与"出生日期晚于今天"的断言都要可复现。 */
        @Bean
        fun itClock(): Clock = Clock.fixed(Instant.parse("2026-10-10T00:00:00Z"), ZoneOffset.UTC)

        /**
         * 班级查询端口替身：S2 起 `EnrollmentAutoConfiguration` 把 `ClazzQueryPort` 声明成
         * **必需外部依赖**（刻意不提供默认放行实现 ⇒ 缺它启动即失败）。本模块的 IT 不引 org
         * （真实组合由组合根 E2E 证明），因此在这里供给替身。本类（端点 47/48）用不到它，
         * 但上下文需要它存在。
         */
        @Bean
        fun itClazzQueryPort(): InMemoryClazzQueryPort = InMemoryClazzQueryPort()
    }

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var mockMvc: MockMvc

    @Autowired private lateinit var clazzes: InMemoryClazzQueryPort

    private val tenantA: Long = TestTenants.ENROLLMENT_A

    private val tenantB: Long = TestTenants.ENROLLMENT_B

    private val campusId: Long = 7401001L

    private val clazzA: Long = 7401002L

    private val sessionFrom: LocalDate = LocalDate.of(2026, 9, 1)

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
    fun `建档返回学籍号与事件类型 Long 一律是字符串`() {
        TenantContext.runWith(tenantA) {
            mockMvc.post("/api/enrollment/students") {
                contentType = MediaType.APPLICATION_JSON
                content =
                    """{"name":"  小明  ","gender":"男","birthDate":"2020-03-01",""" +
                        """${guardiansJson()},"commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                // Long ⇒ 字符串（契约全局约定），Int 保持数字
                jsonPath("$.data.studentId") { value("900080100001") }
                jsonPath("$.data.status") { value("ACTIVE") }
                jsonPath("$.data.eventTypes[0]") { value("StudentRegisteredEvt") }
            }
        }
    }

    @Test
    fun `列表缺省只在读 回显 asOfDate 与分页壳 未知查询参数被忽略`() {
        TenantContext.runWith(tenantA) {
            register("小明", birthDate = "2020-03-01")
            register("小红", birthDate = "2021-05-02")

            mockMvc.get("/api/enrollment/students") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                jsonPath("$.data.total") { value("2") }
                jsonPath("$.data.page") { value(1) }
                jsonPath("$.data.size") { value(20) }
                jsonPath("$.data.totalPages") { value(1) }
                jsonPath("$.data.asOfDate") { value("2026-10-10") }
                jsonPath("$.data.items[0].studentId") { value("900080100001") }
                jsonPath("$.data.items[0].name") { value("小明") }
                jsonPath("$.data.items[0].birthDate") { value("2020-03-01") }
                jsonPath("$.data.items[0].status") { value("ACTIVE") }
            }

            // 关键字按姓名模糊；未命中的关键字给空页而不是 404
            mockMvc.get("/api/enrollment/students?keyword=小红") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value("1") }
                jsonPath("$.data.items[0].name") { value("小红") }
            }

            // 缺省是 ACTIVE ⇒ 显式查 LEFT 才是"离校生列表"
            mockMvc.get("/api/enrollment/students?status=LEFT") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value("0") }
            }

            // 分页：第二页只剩一条
            mockMvc.get("/api/enrollment/students?page=2&size=1") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value("2") }
                jsonPath("$.data.items[0].name") { value("小红") }
            }

            // 未声明的查询参数被静默忽略（平台通用行为，2026-10-05 实测口径）
            mockMvc.get("/api/enrollment/students?foo=bar") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value("2") }
            }
        }
    }

    @Test
    fun `未分班独立路由回显业务日期并校验分页`() {
        TenantContext.runWith(tenantA) {
            register("小明", birthDate = "2020-03-01")
            mockMvc.get("/api/enrollment/students/unassigned?keyword=小&size=1") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value("1") }
                jsonPath("$.data.asOfDate") { value("2026-10-10") }
                jsonPath("$.data.items[0].name") { value("小明") }
            }
            mockMvc.get("/api/enrollment/students/unassigned?size=201") {
            }.andExpect { status { isBadRequest() } }
        }
        TenantContext.runWith(tenantB) {
            mockMvc.get("/api/enrollment/students/unassigned") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value("0") }
            }
        }
    }

    @Test
    fun `列表按学籍号精确查询回显单个学生 缺省状态不限 已离校学生也拿得到`() {
        TenantContext.runWith(tenantA) {
            val target = registerAndReadId("小明")
            register("小红", birthDate = "2021-05-02")

            // Long 以字符串提交；返回仍是分页壳，studentId 输出是字符串
            mockMvc.get("/api/enrollment/students?studentId=$target") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                jsonPath("$.data.total") { value("1") }
                jsonPath("$.data.totalPages") { value(1) }
                jsonPath("$.data.items.length()") { value(1) }
                jsonPath("$.data.items[0].studentId") { value("$target") }
                jsonPath("$.data.items[0].name") { value("小明") }
                jsonPath("$.data.items[0].status") { value("ACTIVE") }
            }

            // 详情页/深链能拿到的只有一个学籍号：缺省必须不限，LEFT 学生也得看得到
            MySqlTestSupport.execute(dataSource, "UPDATE t_student_$tenantA SET status = 'LEFT' WHERE id = $target")
            mockMvc.get("/api/enrollment/students?studentId=$target") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value("1") }
                jsonPath("$.data.items[0].status") { value("LEFT") }
            }

            // 显式 status 仍正交生效：查 ACTIVE 看不到这个已离校学生
            mockMvc.get("/api/enrollment/students?studentId=$target&status=ACTIVE") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value("0") }
                jsonPath("$.data.items.length()") { value(0) }
            }
        }
    }

    // ── 端点 47 的主班投影（读侧派生）

    @Test
    fun `列表带出当前主班 未分班与班级到期都是不出现而不是空串`() {
        TenantContext.runWith(tenantA) {
            clazzes.putClazz(
                clazzId = clazzA,
                campusId = campusId,
                name = "太阳班",
                displayName = "中班·太阳班",
                effectiveFromDate = sessionFrom,
                effectiveToDate = LocalDate.of(2027, 2, 5),
            )
            val studentId = registerAndReadId("小明")
            register("小红", birthDate = "2021-05-02")

            // 未分班：两个字段都不出现（与 49 的 validTo 同一序列化口径，不是空串）
            mockMvc.get("/api/enrollment/students?studentId=$studentId") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.items[0].primaryClazzId") { doesNotExist() }
                jsonPath("$.data.items[0].primaryClazzDisplayName") { doesNotExist() }
            }

            // 入班（端点 49）之后同一个查询就能拿到主班：Long 是字符串，展示名是服务端派生的全班名
            mockMvc.post("/api/enrollment/clazz-memberships") {
                contentType = MediaType.APPLICATION_JSON
                content =
                    """{"studentId":"$studentId","clazzId":"$clazzA","membershipType":"PRIMARY",""" +
                        """"validFrom":"$sessionFrom","commandId":"${UUID.randomUUID()}"}"""
            }.andExpect { status { isOk() } }

            mockMvc.get("/api/enrollment/students?studentId=$studentId") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.items[0].primaryClazzId") { value("$clazzA") }
                jsonPath("$.data.items[0].primaryClazzDisplayName") { value("中班·太阳班") }
            }
        }
    }

    @Test
    fun `同一 commandId 重复提交返回同一条学籍 不重复建号`() {
        val commandId = UUID.randomUUID()

        TenantContext.runWith(tenantA) {
            val body = """{"name":"小明","birthDate":"2020-03-01",${guardiansJson()},"commandId":"$commandId"}"""
            repeat(2) {
                mockMvc.post("/api/enrollment/students") {
                    contentType = MediaType.APPLICATION_JSON
                    content = body
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.data.studentId") { value("900080100001") }
                }
            }

            mockMvc.get("/api/enrollment/students") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value("1") }
            }
        }
    }

    @Test
    fun `守卫与非法参数都是 400 加 90001`() {
        TenantContext.runWith(tenantA) {
            // 姓名空白
            mockMvc.post("/api/enrollment/students") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"name":"   ",${guardiansJson()},"commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            }

            // 出生日期在业务今天之后（固定时钟 2026-10-10）
            mockMvc.post("/api/enrollment/students") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"name":"小明","birthDate":"2026-10-11",${guardiansJson()},"commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            }

            // 排序字段不在白名单（不能静默忽略，否则用户以为排序生效了）
            mockMvc.get("/api/enrollment/students?sort=phone") {
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            }

            // status 取值非法
            mockMvc.get("/api/enrollment/students?status=GRADUATED") {
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            }

            // 守卫失败之后不能留下任何学籍（请求体错误不该建出半个学生）
            mockMvc.get("/api/enrollment/students") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value("0") }
            }
        }
    }

    @Test
    fun `租户上下文决定分表 一个租户看不到另一个租户的学生`() {
        TenantContext.runWith(tenantB) {
            register("别家孩子", birthDate = null)
            mockMvc.get("/api/enrollment/students") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value("1") }
                jsonPath("$.data.items[0].name") { value("别家孩子") }
            }
        }

        TenantContext.runWith(tenantA) {
            mockMvc.get("/api/enrollment/students") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value("0") }
            }
        }
    }

    // ── 端点 52

    @Test
    fun `离校回执列出被关闭的归属 终态重复提交一律 400 加 50004`() {
        TenantContext.runWith(tenantA) {
            clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班", effectiveFromDate = sessionFrom)
            val studentId = registerAndReadId("离校生")
            // 先有一条开放归属，离校才有东西可关
            mockMvc.post("/api/enrollment/clazz-memberships") {
                contentType = MediaType.APPLICATION_JSON
                content =
                    """{"studentId":"$studentId","clazzId":"$clazzA","membershipType":"PRIMARY",""" +
                        """"validFrom":"$sessionFrom","commandId":"${UUID.randomUUID()}"}"""
            }.andExpect { status { isOk() } }

            val commandId = UUID.randomUUID()
            mockMvc.post("/api/enrollment/students/$studentId/leave") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"leftDate":"2026-10-15","reason":"随家迁出","commandId":"$commandId"}"""
            }.andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                jsonPath("$.data.studentId") { value("$studentId") }
                jsonPath("$.data.status") { value("LEFT") }
                jsonPath("$.data.leftDate") { value("2026-10-15") }
                // 班级没设结束学期 ⇒ 结束日就是离校日本身
                jsonPath("$.data.closedMemberships.length()") { value(1) }
                jsonPath("$.data.closedMemberships[0].clazzId") { value("$clazzA") }
                jsonPath("$.data.closedMemberships[0].validTo") { value("2026-10-15") }
                // 1 条 EE2 + N 条 EE5，EE2 在前
                jsonPath("$.data.eventTypes.length()") { value(2) }
                jsonPath("$.data.eventTypes[0]") { value(EnrollmentEventTypeRegistrar.NAME_STUDENT_LEFT) }
            }

            // LEFT 是终态：同一 commandId 重放**不是**"返回首次结果"，而是 400 + 50004
            mockMvc.post("/api/enrollment/students/$studentId/leave") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"leftDate":"2026-10-20","reason":"再来一次","commandId":"$commandId"}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.MEMBERSHIP_ALREADY_CLOSED.code) }
            }

            // 第二次请求没有改写学籍：仍是 LEFT，离校日仍是第一次那个
            mockMvc.get("/api/enrollment/students?status=LEFT") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value("1") }
            }
        }
    }

    // ── 端点 56

    @Test
    fun `更正回执给出改动清单与版本 未声明字段一律 400 加 90001`() {
        TenantContext.runWith(tenantA) {
            val studentId = registerAndReadId("小明")

            mockMvc.post("/api/enrollment/students/$studentId/revise") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"name":"小红","gender":"女","reason":"登记错误","commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                jsonPath("$.data.studentId") { value("$studentId") }
                jsonPath("$.data.changedFields.length()") { value(2) }
                jsonPath("$.data.changedFields[0]") { value("name") }
                jsonPath("$.data.changedFields[1]") { value("gender") }
                // 更正走 UPDATE ⇒ 该行 opt_version 由 0 变 1（`Long` 一律字符串化）
                jsonPath("$.data.version") { value("1") }
                jsonPath("$.data.eventTypes.length()") { value(1) }
                jsonPath("$.data.eventTypes[0]") { value(EnrollmentEventTypeRegistrar.NAME_STUDENT_REVISED) }
            }

            // 列表立刻显示新名：更正是"立即纠正"，不是"删除重建"
            mockMvc.get("/api/enrollment/students?keyword=小红") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value("1") }
                jsonPath("$.data.items[0].name") { value("小红") }
            }

            // 未声明字段：状态迁移的唯一入口是端点 52 离校，学籍号一经建档不可改 ⇒ 显式拒绝，
            // 不能像未知查询参数那样静默忽略（用户会以为改成功了）
            listOf(
                """{"status":"LEFT","reason":"想改状态","commandId":"${UUID.randomUUID()}"}""",
                """{"studentNo":"X-2020-001","reason":"想改学籍号","commandId":"${UUID.randomUUID()}"}""",
            ).forEach { body ->
                mockMvc.post("/api/enrollment/students/$studentId/revise") {
                    contentType = MediaType.APPLICATION_JSON
                    content = body
                }.andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
                }
            }

            // 被拒绝的请求什么都没改
            mockMvc.get("/api/enrollment/students?keyword=小红") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.items[0].name") { value("小红") }
                jsonPath("$.data.items[0].status") { value("ACTIVE") }
            }
        }
    }

    @Test
    fun `更正同一 commandId 重复提交返回首次结果 含首次改动清单`() {
        TenantContext.runWith(tenantA) {
            val studentId = registerAndReadId("小明")
            val commandId = UUID.randomUUID()
            val body = """{"name":"小红","reason":"登记错误","commandId":"$commandId"}"""

            repeat(2) {
                mockMvc.post("/api/enrollment/students/$studentId/revise") {
                    contentType = MediaType.APPLICATION_JSON
                    content = body
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.data.changedFields.length()") { value(1) }
                    jsonPath("$.data.changedFields[0]") { value("name") }
                    // 第二次没有真的再改一次：版本仍是首次那次的 1
                    jsonPath("$.data.version") { value("1") }
                }
            }

            mockMvc.get("/api/enrollment/students?keyword=小红") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value("1") }
            }
        }
    }

    @Test
    fun `更正清空与未提供是两回事 clearGender 与 gender 同给 90001`() {
        TenantContext.runWith(tenantA) {
            val studentId = registerAndReadId("小明")

            mockMvc.post("/api/enrollment/students/$studentId/revise") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"gender":"男","reason":"补填性别","commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.changedFields[0]") { value("gender") }
            }

            // 只传与当前值相同的姓名 ⇒ 没有实际变化 ⇒ 90001（"至少改一项"）
            mockMvc.post("/api/enrollment/students/$studentId/revise") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"name":"小明","reason":"重复提交","commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            }

            // 清空标记与对应取值同给 ⇒ 90001（要清空就别传 gender）
            mockMvc.post("/api/enrollment/students/$studentId/revise") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"gender":"女","clearGender":true,"reason":"矛盾入参","commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            }

            // 只给 clearGender ⇒ 清空，未提供的姓名保持原值
            mockMvc.post("/api/enrollment/students/$studentId/revise") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"clearGender":true,"reason":"家长要求不填","commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.changedFields.length()") { value(1) }
                jsonPath("$.data.changedFields[0]") { value("gender") }
            }

            mockMvc.get("/api/enrollment/students?keyword=小明") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value("1") }
                jsonPath("$.data.items[0].name") { value("小明") }
            }
        }
    }

    private fun registerAndReadId(name: String): Long {
        val body = mockMvc.post("/api/enrollment/students") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"$name","birthDate":"2020-03-01",${guardiansJson()},"commandId":"${UUID.randomUUID()}"}"""
        }.andReturn().response.contentAsString
        return Regex("\"studentId\":\"(\\d+)\"").find(body)!!.groupValues[1].toLong()
    }

    private fun register(name: String, birthDate: String?) {
        val birth = birthDate?.let { """"birthDate":"$it",""" } ?: ""
        mockMvc.post("/api/enrollment/students") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"$name",$birth${guardiansJson()},"commandId":"${UUID.randomUUID()}"}"""
        }.andExpect { status { isOk() } }
    }

    private fun outboxTables(): List<String> =
        TestTables.templatesWithClones(TestTables.OUTBOX_TENANT_TEMPLATES, TestTables.enrollmentTenantIds())
}
