package com.kmpc.enrollment.it

import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.ClazzStatus
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import com.kmpc.platform.testing.TestTenants
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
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

/**
 * api 层端到端测试：HTTP → **学生就读轨迹**（端点 62 / RM10）。
 *
 * 这层证明的是**接线与线上形状**，不是展开语义（后者由 [StudentStudyTimelineIntegrationTest] 覆盖）：
 * 1. 五个查询参数（`from` / `to` / `membershipType` / `asOfDate`）真正被翻译到查询服务；
 *    **没有 `termId` 参数**——展开轴就是全部升级型学期，这是 62 与 54 的分界；
 * 2. 返回体就是 `docs/API.md` §3.10 端点 62 写的那个：外壳 `{code,data,msg}`、
 *    **`Long` 序列化成字符串**、`total == items.length()` 而**没有** `page`/`pageSize`/`totalPages`
 *    （刻意不分页）、`asOfDate` 恒回显；
 * 3. **null 原样下发**（与 54 同口径）：无学期覆盖行的 `termId`/`year`/`termFromDate` 等
 *    在线上是显式 `null`，而不是被兜底成 `0` 或哨兵日期；
 *    ⚠️ 下面的断言用 `doesNotExist()`——Spring 的该匹配器对"字段缺席"与"值为 `null`"**同样通过**，
 *    所以它钉住的是**没有哨兵兜底值**，不是字段是否缺席（平台的 Jackson **没有**配 `NON_NULL`，
 *    现网实测 null 是原样下发的，见 `docs/API.md` §3.10 类型与序列化口径）。
 * 4. 参数非法与资源缺失的错误码：非法日期 / 非法 `membershipType` ⇒ 400，学生不存在 ⇒ `400 + 50001`。
 *
 * 鉴权不在此覆盖（本模块不引 security starter）；权限码复用 `enroll:student:read` 的一致性由
 * `platform-architecture-test` 的 `ResourceWiringRulesTest` 钉住。
 */
@SpringBootTest(classes = [StudentStudyTimelineApiTest.TestApplication::class])
@AutoConfigureMockMvc
class StudentStudyTimelineApiTest {

    @SpringBootApplication
    @EntityScan("com.kmpc")
    @org.springframework.context.annotation.Import(AttendanceTransferTestConfiguration::class)
    class TestApplication {

        /** 固定时钟：业务今天恒为 2026-10-10（与 54 的 api 测试同一刻度）。 */
        @Bean
        fun itClock(): Clock = Clock.fixed(Instant.parse("2026-10-10T00:00:00Z"), ZoneOffset.UTC)

        /** 班级/学期/逐学期段的替身。 */
        @Bean
        fun itClazzQueryPort(): InMemoryClazzQueryPort = InMemoryClazzQueryPort()
    }

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var mockMvc: MockMvc

    @Autowired private lateinit var clazzes: InMemoryClazzQueryPort

    private val tenantA: Long = TestTenants.ENROLLMENT_A

    private val campusId: Long = 9_000_501L

    private val clazzId: Long = 9_000_531L

    private val summerClazzId: Long = 9_000_532L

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
    fun `轨迹形状 Long 字符串 total 等于数组长度 没有分页壳`() {
        TenantContext.runWith(tenantA) {
            givenClazzAndAxis()
            val studentId = registerAndReadId("林一鸣")
            val membershipId = assignAndReadId(studentId, clazzId, "PRIMARY", "2021-09-01")

            mockMvc.get("/api/enrollment/students/$studentId/study-timeline") {
                param("asOfDate", "2023-01-21")
            }.andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                jsonPath("$.data.studentId") { value(studentId.toString()) }
                jsonPath("$.data.studentName") { value("林一鸣") }
                jsonPath("$.data.studentStatus") { value("ACTIVE") }
                jsonPath("$.data.asOfDate") { value("2023-01-21") }
                jsonPath("$.data.total") { value(3) }
                jsonPath("$.data.items.length()") { value(3) }
                // 不分页：没有分页壳
                jsonPath("$.data.page") { doesNotExist() }
                jsonPath("$.data.pageSize") { doesNotExist() }
                jsonPath("$.data.totalPages") { doesNotExist() }
                // Long ⇒ 字符串（契约全局约定）
                jsonPath("$.data.items[0].termId") { value(termId(2021, 1).toString()) }
                jsonPath("$.data.items[0].membershipId") { value(membershipId.toString()) }
                jsonPath("$.data.items[0].clazzId") { value(clazzId.toString()) }
                jsonPath("$.data.items[0].campusId") { value(campusId.toString()) }
                jsonPath("$.data.items[0].campusName") { value("演示第一小学") }
                // 日期是 ISO 字符串
                jsonPath("$.data.items[0].termFromDate") { value("2021-09-01") }
                jsonPath("$.data.items[0].termToDate") { value("2022-01-21") }
                jsonPath("$.data.items[0].segmentFrom") { value("2021-09-01") }
                jsonPath("$.data.items[0].segmentTo") { value("2022-01-21") }
                jsonPath("$.data.items[0].validFrom") { value("2021-09-01") }
                // 派生值来自供应侧，逐段各一份
                jsonPath("$.data.items[0].derivedGradeLevel") { value("P1") }
                jsonPath("$.data.items[0].derivedGrade") { value("一年级") }
                jsonPath("$.data.items[0].derivedDisplayName") { value("一年级·星光班") }
                jsonPath("$.data.items[0].graduationWarning") { value(false) }
                jsonPath("$.data.items[0].noTermCoverage") { value(false) }
                jsonPath("$.data.items[0].effectiveStatus") { value("ACTIVE") }
                jsonPath("$.data.items[0].membershipType") { value("PRIMARY") }
                jsonPath("$.data.items[0].sourceCommandId") { exists() }
                // 同学年第二学期与第一学期同年级；第三段是 2022 学年第一学期
                jsonPath("$.data.items[1].termId") { value(termId(2021, 2).toString()) }
                jsonPath("$.data.items[1].derivedGrade") { value("一年级") }
                jsonPath("$.data.items[2].termId") { value(termId(2022, 1).toString()) }
                jsonPath("$.data.items[2].derivedGrade") { value("二年级") }
                // validTo / gradeOverride 为 null ⇒ 不得兜底成哨兵（doesNotExist 同时放过缺席与显式 null）
                jsonPath("$.data.items[0].validTo") { doesNotExist() }
                jsonPath("$.data.items[0].gradeOverride") { doesNotExist() }
            }
        }
    }

    @Test
    fun `无学期覆盖行的 null 不被兜底成哨兵值`() {
        TenantContext.runWith(tenantA) {
            givenClazzAndAxis()
            // 另一个班：星光班的在读期里已经有那条主班归属，同一班并行两条会被入班守卫拒绝
            //（与班级/年级无关，见 MembershipIntegrationTest），所以这条暑期归属挂在月亮班。
            clazzes.putClazz(
                clazzId = summerClazzId,
                campusId = campusId,
                name = "月亮班",
                clazzType = ClazzType.PROMOTION,
                status = ClazzStatus.ACTIVE,
                startTermId = termId(2022, 1),
                endTermId = null,
                capacity = 20,
                effectiveFromDate = LocalDate.of(2023, 7, 1),
                effectiveToDate = null,
            )
            // 月亮班**一个学期段都不登记** ⇒ 它的归属只能以"无学期覆盖"的形状出行
            val studentId = registerAndReadId("苏晚晴")
            assignAndReadId(studentId, clazzId, "PRIMARY", "2021-09-01")
            // 2023-07-09 起（暑假，轴上 2023 学年第一学期 09-01 才开）
            assignAndReadId(studentId, summerClazzId, "AUXILIARY", "2023-07-09")

            mockMvc.get("/api/enrollment/students/$studentId/study-timeline") {
                param("asOfDate", "2023-07-20")
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.items.length()") { value(4) }
                jsonPath("$.data.total") { value(4) }
                jsonPath("$.data.items[3].noTermCoverage") { value(true) }
                jsonPath("$.data.items[3].termId") { doesNotExist() }
                jsonPath("$.data.items[3].termName") { doesNotExist() }
                jsonPath("$.data.items[3].year") { doesNotExist() }
                jsonPath("$.data.items[3].ordinalInYear") { doesNotExist() }
                jsonPath("$.data.items[3].termFromDate") { doesNotExist() }
                jsonPath("$.data.items[3].termToDate") { doesNotExist() }
                jsonPath("$.data.items[3].campusName") { doesNotExist() }
                jsonPath("$.data.items[3].graduationWarning") { value(false) }
                // 但班级与段必须齐：这条班级归属不能因为不在学期轴上就从档案里消失
                jsonPath("$.data.items[3].clazzId") { value(summerClazzId.toString()) }
                jsonPath("$.data.items[3].clazzName") { value("月亮班") }
                jsonPath("$.data.items[3].membershipType") { value("AUXILIARY") }
                jsonPath("$.data.items[3].derivedDisplayName") { value("月亮班") }
                jsonPath("$.data.items[3].segmentFrom") { value("2023-07-09") }
                jsonPath("$.data.items[3].segmentTo") { value("2023-07-20") }
                jsonPath("$.data.items[3].validFrom") { value("2023-07-09") }
            }
        }
    }

    @Test
    fun `查询参数真正生效 from 过滤的是归属 asOfDate 决定展开到哪儿`() {
        TenantContext.runWith(tenantA) {
            givenClazzAndAxis()
            val studentId = registerAndReadId("何知遥")
            assignAndReadId(studentId, clazzId, "PRIMARY", "2021-09-01")

            // 缺省 asOfDate = 业务今天 2026-10-10：2026 学年第一学期已开始 ⇒ 4 段（2021 上/下、2022 上/下…
            // 轴只登记到 2022 学年第一学期，故 3 段全部出行 + 今天落在第三段之内）
            mockMvc.get("/api/enrollment/students/$studentId/study-timeline") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.asOfDate") { value("2026-10-10") }
                jsonPath("$.data.total") { value(3) }
                // 三段都早已结束 ⇒ 段就等于学期（2022 学年第一学期止于 2023-01-21）
                jsonPath("$.data.items[2].segmentTo") { value("2023-01-21") }
            }

            // 观察日推回 2021-12-31：开放归属只展开到那天 ⇒ 轴上只有 2021 学年第一学期已开始，
            // 后两段（2022-01-21 之后才开）整段在未来，一行都不出（R4）
            mockMvc.get("/api/enrollment/students/$studentId/study-timeline") {
                param("asOfDate", "2021-12-31")
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value(1) }
                jsonPath("$.data.items[0].termId") { value(termId(2021, 1).toString()) }
                jsonPath("$.data.items[0].segmentTo") { value("2021-12-31") }
                jsonPath("$.data.items[0].termToDate") { value("2022-01-21") }
            }

            // from 过滤 validFrom：主班 2021-09-01 在 from 之后 ⇒ 整条归属不出现
            mockMvc.get("/api/enrollment/students/$studentId/study-timeline") {
                param("from", "2022-01-01")
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value(0) }
                jsonPath("$.data.items.length()") { value(0) }
            }

            // membershipType 过滤：要 AUXILIARY 时主班不出
            mockMvc.get("/api/enrollment/students/$studentId/study-timeline") {
                param("membershipType", "AUXILIARY")
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value(0) }
            }

            // 非法参数：日期格式与枚举值都是 400（不是 500）
            mockMvc.get("/api/enrollment/students/$studentId/study-timeline") {
                param("asOfDate", "2026-13-45")
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            }
            mockMvc.get("/api/enrollment/students/$studentId/study-timeline") {
                param("membershipType", "NOT_A_TYPE")
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            }
        }
    }

    @Test
    fun `学生不存在 50001`() {
        TenantContext.runWith(tenantA) {
            mockMvc.get("/api/enrollment/students/9999999999/study-timeline") {
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.STUDENT_NOT_FOUND.code) }
            }
        }
    }

    // ── 夹具 ───────────────────────────────────────────────────────────────

    /** 星光班（在读期 2021-09-01 起、无上界）+ 三段升级型学期（2021 上/下、2022 上）。 */
    private fun givenClazzAndAxis() {
        clazzes.putClazz(
            clazzId = clazzId,
            campusId = campusId,
            name = "星光班",
            clazzType = ClazzType.PROMOTION,
            status = ClazzStatus.ACTIVE,
            startTermId = termId(2021, 1),
            endTermId = null,
            capacity = 45,
            effectiveFromDate = LocalDate.of(2021, 9, 1),
            effectiveToDate = null,
        )
        putSpan(2021, 1, "P1", "一年级")
        putSpan(2021, 2, "P1", "一年级")
        putSpan(2022, 1, "P2", "二年级")
    }

    private fun putSpan(
        year: Int,
        ordinal: Int,
        level: String,
        grade: String,
    ) {
        val from = if (ordinal == 1) LocalDate.of(year, 9, 1) else LocalDate.of(year + 1, 2, 14)
        val to = if (ordinal == 1) LocalDate.of(year + 1, 1, 21) else LocalDate.of(year + 1, 7, 8)
        clazzes.putTermSpan(
            clazzId = clazzId,
            termId = termId(year, ordinal),
            termName = "${year}学年第${if (ordinal == 1) "一" else "二"}学期",
            year = year,
            ordinalInYear = ordinal,
            termFromDate = from,
            termToDate = to,
            derivedGradeLevel = level,
            derivedGrade = grade,
            derivedDisplayName = "$grade·星光班",
            campusName = "演示第一小学",
        )
    }

    private fun termId(year: Int, ordinal: Int): Long = 9_000_000_500L + (year - 2000) * 10L + ordinal

    private fun registerAndReadId(name: String): Long {
        val body = mockMvc.post("/api/enrollment/students") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"$name","birthDate":"2015-04-12",${guardiansJson()},"commandId":"${UUID.randomUUID()}"}"""
        }.andReturn().response.contentAsString
        return Regex("\"studentId\":\"(\\d+)\"").find(body)!!.groupValues[1].toLong()
    }

    private fun assignAndReadId(
        studentId: Long,
        clazzId: Long,
        type: String,
        validFrom: String,
    ): Long {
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
