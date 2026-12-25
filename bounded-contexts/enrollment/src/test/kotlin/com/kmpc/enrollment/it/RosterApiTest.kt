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

/**
 * api 层端到端测试：HTTP → 名册查询 → 分表（端点 53）。
 *
 * 这一层证明的是**接线与序列化形状**，不是时间口径（后者由
 * [RosterIntegrationTest] 与 `MembershipEffectivenessTest` 覆盖）：
 * 1. 查询参数（`termId` / `asOfDate`）真正被翻译到查询服务；
 * 2. 返回体就是 `docs/API.md` §3.10 端点 53 写的那个：外壳 `{code,data,msg}`、
 *    **`Long` 序列化成字符串**、明细是**未分页数组**（没有 `total`/`totalPages`）；
 * 3. 班级不存在 ⇒ `400 + 20002`，学期不存在 ⇒ `400 + 20004`。
 *
 * ## 本测试不覆盖鉴权
 *
 * `@PreAuthorize("hasAuthority('enroll:roster:read')")` 由组合根的 `@EnableMethodSecurity`
 * 生效，本模块刻意不引 security starter（见 `build.gradle.kts`）。权限码"声明 ↔ 消费"的
 * 一致性由 `platform-architecture-test` 的 `ResourceWiringRulesTest` 钉住
 * （S5b 收尾后 `EnrollmentResourceCatalog.PENDING_WIRING` 是空集）。
 *
 * 租户上下文由 `TenantContext.runWith` 直接建立（生产里由组合根过滤器建立）。
 */
@SpringBootTest(classes = [RosterApiTest.TestApplication::class])
@AutoConfigureMockMvc
class RosterApiTest {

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
    fun `名册回执形状 Long 一律字符串 明细是未分页数组`() {
        TenantContext.runWith(tenantA) {
            givenClazz()
            val studentId = registerAndReadId("小明")
            val membershipId = assignAndReadId(studentId, clazzA, "PRIMARY", termAutumnFrom.toString())

            mockMvc.get("/api/enrollment/clazzes/$clazzA/roster") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                // Long ⇒ 字符串（契约全局约定）
                jsonPath("$.data.clazzId") { value(clazzA.toString()) }
                jsonPath("$.data.resolvedTermId") { value(termAutumn.toString()) }
                jsonPath("$.data.items[0].membershipId") { value(membershipId.toString()) }
                jsonPath("$.data.items[0].studentId") { value(studentId.toString()) }
                // Int 保持数字
                jsonPath("$.data.primaryCount") { value(1) }
                jsonPath("$.data.auxiliaryCount") { value(0) }
                jsonPath("$.data.asOfDate") { value("2026-10-10") }
                jsonPath("$.data.clazzName") { value("太阳班") }
                jsonPath("$.data.items.length()") { value(1) }
                jsonPath("$.data.items[0].studentName") { value("小明") }
                jsonPath("$.data.items[0].membershipType") { value("PRIMARY") }
                jsonPath("$.data.items[0].effectiveEndDate") { value(termAutumnTo.toString()) }
                jsonPath("$.data.items[0].effectiveStatus") { value("ACTIVE") }
                // 刻意不分页：数组就是数组，不套分页壳
                jsonPath("$.data.total") { doesNotExist() }
                jsonPath("$.data.totalPages") { doesNotExist() }
            }
        }
    }

    @Test
    fun `termId 查询把横截面定在学期最后一天 并回显该日期`() {
        TenantContext.runWith(tenantA) {
            givenClazz()
            val studentId = registerAndReadId("小红")
            // 学期末才入班：今天查不到，按学期查必须在
            assignAndReadId(studentId, clazzA, "AUXILIARY", LocalDate.of(2026, 12, 1).toString())

            mockMvc.get("/api/enrollment/clazzes/$clazzA/roster") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.asOfDate") { value("2026-10-10") }
                jsonPath("$.data.items.length()") { value(0) }
            }

            mockMvc.get("/api/enrollment/clazzes/$clazzA/roster?termId=$termAutumn") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.asOfDate") { value(termAutumnTo.toString()) }
                jsonPath("$.data.resolvedTermId") { value(termAutumn.toString()) }
                jsonPath("$.data.auxiliaryCount") { value(1) }
                jsonPath("$.data.items.length()") { value(1) }
            }
        }
    }

    @Test
    fun `显式 asOfDate 生效 早于生效日的归属不出现在名册里`() {
        TenantContext.runWith(tenantA) {
            givenClazz()
            val studentId = registerAndReadId("小刚")
            assignAndReadId(studentId, clazzA, "PRIMARY", LocalDate.of(2026, 10, 1).toString())

            mockMvc.get("/api/enrollment/clazzes/$clazzA/roster?asOfDate=2026-09-05") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.asOfDate") { value("2026-09-05") }
                jsonPath("$.data.items.length()") { value(0) }
                jsonPath("$.data.primaryCount") { value(0) }
            }
        }
    }

    @Test
    fun `班级不存在 20002 学期不存在 20004`() {
        TenantContext.runWith(tenantA) {
            givenClazz()

            mockMvc.get("/api/enrollment/clazzes/9999999/roster") {
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.CLAZZ_NOT_FOUND.code) }
            }

            mockMvc.get("/api/enrollment/clazzes/$clazzA/roster?termId=9999999") {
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
