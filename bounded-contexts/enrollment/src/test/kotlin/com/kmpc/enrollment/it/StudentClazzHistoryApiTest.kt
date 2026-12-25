package com.kmpc.enrollment.it

import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.ClazzTermDerivation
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

/**
 * api 层端到端测试：HTTP → 学生班级历史（端点 54 / RM4）。
 *
 * 这一层证明的是**接线与序列化形状**，不是时间轴语义（后者由
 * [StudentClazzHistoryIntegrationTest] 覆盖）：
 * 1. 查询参数（`from` / `to` / `membershipType` / `termId` / `asOfDate`）真正被翻译到查询服务；
 * 2. 返回体就是 `docs/API.md` §3.10 端点 54 写的那个：外壳 `{code,data,msg}`、
 *    **`Long` 序列化成字符串**、`items` 是**未分页数组**（没有 `total`/`totalPages`）、
 *    `resolvedTermId` 可以是 `null`（无归属时）；
 * 3. 学生不存在 ⇒ `400 + 50001`，班级缺失 ⇒ `400 + 20002`，学期不存在 ⇒ `400 + 20004`。
 *
 * ## 本测试不覆盖鉴权
 *
 * `@PreAuthorize("hasAuthority('enroll:student:read')")` 由组合根的 `@EnableMethodSecurity`
 * 生效，本模块刻意不引 security starter（见 `build.gradle.kts`）。权限码"声明 ↔ 消费"的
 * 一致性由 `platform-architecture-test` 的 `ResourceWiringRulesTest` 钉住——端点 54 刻意
 * **复用**已接线的 `enroll:student:read`（学生档案读权限），不新增权限码。
 *
 * 租户上下文由 `TenantContext.runWith` 直接建立（生产里由组合根过滤器建立）。
 */
@SpringBootTest(classes = [StudentClazzHistoryApiTest.TestApplication::class])
@AutoConfigureMockMvc
class StudentClazzHistoryApiTest {

    @SpringBootApplication
    @EntityScan("com.kmpc")
    @org.springframework.context.annotation.Import(AttendanceTransferTestConfiguration::class)
    class TestApplication {

        /** 固定时钟：业务今天恒为 2026-10-10。 */
        @Bean
        fun itClock(): Clock = Clock.fixed(Instant.parse("2026-10-10T00:00:00Z"), ZoneOffset.UTC)

        /** 班级/学期事实的替身（`ClazzQueryPort` 是必需外部依赖）。 */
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
    fun `历史回执形状 Long 一律字符串 明细是未分页数组`() {
        TenantContext.runWith(tenantA) {
            givenClazz()
            clazzes.putDerivation(
                ClazzTermDerivation(
                    clazzId = clazzA,
                    resolvedTermId = termAutumn,
                    derivedGrade = "中班",
                    derivedDisplayName = "中班·太阳班",
                    graduationWarning = false,
                    graduationWarningText = null,
                ),
            )
            val studentId = registerAndReadId("小明")
            val membershipId = assignAndReadId(studentId, clazzA, "PRIMARY", termAutumnFrom.toString())

            mockMvc.get("/api/enrollment/students/$studentId/clazz-history") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                // Long ⇒ 字符串（契约全局约定）
                jsonPath("$.data.studentId") { value(studentId.toString()) }
                jsonPath("$.data.resolvedTermId") { value(termAutumn.toString()) }
                jsonPath("$.data.items[0].membershipId") { value(membershipId.toString()) }
                jsonPath("$.data.items[0].clazzId") { value(clazzA.toString()) }
                jsonPath("$.data.items[0].campusId") { value(campusId.toString()) }
                jsonPath("$.data.items[0].resolvedTermId") { value(termAutumn.toString()) }
                jsonPath("$.data.asOfDate") { value("2026-10-10") }
                jsonPath("$.data.studentName") { value("小明") }
                jsonPath("$.data.items.length()") { value(1) }
                jsonPath("$.data.items[0].clazzName") { value("太阳班") }
                jsonPath("$.data.items[0].membershipType") { value("PRIMARY") }
                jsonPath("$.data.items[0].derivedGrade") { value("中班") }
                jsonPath("$.data.items[0].derivedDisplayName") { value("中班·太阳班") }
                jsonPath("$.data.items[0].effectiveStatus") { value("ACTIVE") }
                jsonPath("$.data.items[0].graduationWarning") { value(false) }
                jsonPath("$.data.items[0].sourceCommandId") { exists() }
                // 刻意不分页：数组就是数组，不套分页壳
                jsonPath("$.data.total") { doesNotExist() }
                jsonPath("$.data.totalPages") { doesNotExist() }
            }
        }
    }

    @Test
    fun `查询参数真正生效 过滤与显式 asOfDate 都被回显`() {
        TenantContext.runWith(tenantA) {
            givenClazz()
            val studentId = registerAndReadId("小红")
            // 学期末才生效：业务今天查不到（历史仍返回吗？——历史不过滤时间，只有 from/to 过滤 validFrom）
            assignAndReadId(studentId, clazzA, "AUXILIARY", LocalDate.of(2026, 12, 1).toString())

            // 未传 from/to：这一行是"未来才生效"，历史**照样返回**（单一有效时间轴不改事实），
            // 只是站在业务今天看它是 ENDED。
            mockMvc.get("/api/enrollment/students/$studentId/clazz-history") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.asOfDate") { value("2026-10-10") }
                jsonPath("$.data.items.length()") { value(1) }
                jsonPath("$.data.items[0].effectiveStatus") { value("ENDED") }
            }

            // from 过滤 validFrom 闭区间：下界设在 12-01 之后 ⇒ 这一行消失。
            mockMvc.get("/api/enrollment/students/$studentId/clazz-history?from=2026-12-02") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.items.length()") { value(0) }
            }

            // 类型过滤：要 AUXILIARY 时才出现，要 PRIMARY 时为空。
            mockMvc.get("/api/enrollment/students/$studentId/clazz-history?membershipType=AUXILIARY") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.items.length()") { value(1) }
            }
            mockMvc.get("/api/enrollment/students/$studentId/clazz-history?membershipType=PRIMARY") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.items.length()") { value(0) }
            }

            // 显式 asOfDate 回显。
            mockMvc.get("/api/enrollment/students/$studentId/clazz-history?asOfDate=2026-12-01") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.asOfDate") { value("2026-12-01") }
                jsonPath("$.data.items[0].effectiveStatus") { value("ACTIVE") }
            }
        }
    }

    @Test
    fun `没有归属时 items 为空数组 根级学期为 null`() {
        TenantContext.runWith(tenantA) {
            val studentId = registerAndReadId("小空")

            mockMvc.get("/api/enrollment/students/$studentId/clazz-history") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.studentId") { value(studentId.toString()) }
                jsonPath("$.data.items.length()") { value(0) }
                // 「没有班级上下文就不编学期」——这条口径必须体现在线上形状里
                jsonPath("$.data.resolvedTermId") { doesNotExist() }
            }
        }
    }

    @Test
    fun `学生不存在 50001 班级缺失 20002 学期不存在 20004`() {
        TenantContext.runWith(tenantA) {
            givenClazz()

            mockMvc.get("/api/enrollment/students/9999999999/clazz-history") {
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.STUDENT_NOT_FOUND.code) }
            }

            val studentId = registerAndReadId("小破")
            assignAndReadId(studentId, clazzA, "PRIMARY", termAutumnFrom.toString())
            clazzes.removeClazz(clazzA)

            mockMvc.get("/api/enrollment/students/$studentId/clazz-history") {
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.CLAZZ_NOT_FOUND.code) }
            }

            givenClazz()
            mockMvc.get("/api/enrollment/students/$studentId/clazz-history?termId=9999999") {
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.ACADEMIC_TERM_NOT_FOUND.code) }
            }
        }
    }

    // ── 夹具 ───────────────────────────────────────────────────────────────

    private fun givenClazz() {
        clazzes.putTerm(termAutumn, termAutumnFrom, termAutumnTo)
        clazzes.putClazz(
            clazzId = clazzA,
            campusId = campusId,
            name = "太阳班",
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
