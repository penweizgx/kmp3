package com.kmpc.staffing.it

import com.kmpc.contracts.port.TenantBrief
import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.contracts.vo.TeachingType
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import com.kmpc.platform.testing.TestTenants
import com.kmpc.staffing.application.command.AssignTeachingCmd
import com.kmpc.staffing.application.command.EmployeeCommandHandler
import com.kmpc.staffing.application.command.OnboardEmployeeCmd
import com.kmpc.staffing.application.command.ReleaseTeachingCmd
import com.kmpc.staffing.domain.employee.EmployeeNumbering
import com.kmpc.staffing.domain.employee.EmployeeProfile
import com.kmpc.staffing.domain.employee.TestNodeIds
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 班级任教名单（`UC-Q5` / F4-A）的 **HTTP 层契约**用例。
 *
 * ## 这个类要证明的四件事（都是"响应形状"，不是业务规则）
 *
 * 1. **`data` 直接是数组**（不是 `{items: […]}` 外壳、更不是 `null`）；
 * 2. **`employeeId` 是字符串**（`Long` 由组合根统一序列化成字符串——前端拿到的就是字符串，
 *    因此"顺序由后端按数值定"这条口径才有意义）；
 * 3. **字段恰好 6 个**：`endDate`/`isOpen`（本读侧恒为"开放"）与 `clazzName`/`campusName`
 *    （属 org 的 T8 详情）**一个都不出现**——多下发就是多一份口径；
 * 4. **两种"没有"必须分得开**：`clazzId` 不存在 ⇒ `400 + 90001`（+ `data.fieldErrors.clazzId`）；
 *    班级存在但没有开放任教段 ⇒ `200 + data: []`。
 *
 * ## 边界（与 `StaffingApiTest` 同一处置）
 *
 * 租户上下文在调用 MockMvc **之前**直接建立（生产里由组合根的过滤器建立）；
 * 本模块刻意不引入 security starter ⇒ **本类不覆盖 `@PreAuthorize` 的拒绝路径**
 * （那条在组合根的 `EndToEndSmokeIT` 里验，`staff:teaching:read` 已接线）。
 */
@SpringBootTest(classes = [ClazzTeachingApiTest.TestApplication::class])
@AutoConfigureMockMvc
class ClazzTeachingApiTest {

    @SpringBootApplication
    @EntityScan("com.kmpc")
    class TestApplication {

        @Bean
        fun itOnboardingStepReportingPort(): InMemoryOnboardingStepReportingPort =
            InMemoryOnboardingStepReportingPort()

        /** 固定起始号（与别的 IT 刻意错开，避免残留行与本次生成的 id 撞主键）。 */
        @Bean
        fun itIdGenerator(): IdGenerator = object : IdGenerator {
            private val counter = AtomicLong(8_990_000_000L)
            override fun nextId(): Long = counter.getAndIncrement()
        }

        @Bean
        fun itClock(): Clock = Clock.fixed(Instant.parse("2026-10-01T00:00:00Z"), ZoneOffset.UTC)

        @Bean
        fun itStructureQueryPort(): InMemoryStructureQueryPort = InMemoryStructureQueryPort()

        @Bean
        fun itClazzQueryPort(): InMemoryClazzQueryPort = InMemoryClazzQueryPort()

        @Bean
        fun itRoleCatalogPort(): InMemoryRoleCatalogPort = InMemoryRoleCatalogPort()

        @Bean
        fun itTenantRoleProvisioningPort(): InMemoryTenantRoleProvisioningPort =
            InMemoryTenantRoleProvisioningPort()

        @Bean
        fun itAccountProvisioningPort(): InMemoryAccountProvisioningPort = InMemoryAccountProvisioningPort()

        @Bean
        fun itNotificationPort(): RecordingNotificationPort = RecordingNotificationPort()

        @Bean
        fun itTenantViewPort(): TenantViewPort = object : TenantViewPort {
            override fun statusOf(tenantId: Long): TenantStatus? =
                if (tenantId == TestTenants.STAFFING_A) TenantStatus.ACTIVE else null

            override fun nameOf(tenantId: Long): String? =
                if (tenantId == TestTenants.STAFFING_A) "接口测试机构" else null

            override fun briefsOf(tenantIds: Collection<Long>): Map<Long, TenantBrief> =
                tenantIds.distinct()
                    .filter { it == TestTenants.STAFFING_A }
                    .associateWith { TenantBrief(tenantId = it, name = "接口测试机构", status = TenantStatus.ACTIVE) }

            override fun allTenants(): List<TenantBrief> = emptyList()
        }
    }

    @Autowired private lateinit var mockMvc: MockMvc

    @Autowired private lateinit var commands: EmployeeCommandHandler

    @Autowired private lateinit var structure: InMemoryStructureQueryPort

    @Autowired private lateinit var clazzes: InMemoryClazzQueryPort

    @Autowired private lateinit var dataSource: DataSource

    private val tenantA: Long = TestTenants.STAFFING_A

    private val campusA: Long = EmployeeNumbering.employeeId(tenantA, 2)

    private val clazzA: Long = TestNodeIds.subNodeId(campusA, 2)

    private val clazzEmpty: Long = TestNodeIds.subNodeId(campusA, 3)

    private val september1: LocalDate = LocalDate.of(2026, 9, 1)

    private var phoneSequence = 700

    @BeforeEach
    fun prepareSchema() {
        MySqlTestSupport.ensureTenantClones(dataSource, TestTables.STAFFING_TEMPLATES, TestTables.staffingTenantIds())
        MySqlTestSupport.ensureTenantClones(
            dataSource,
            TestTables.OUTBOX_TENANT_TEMPLATES,
            TestTables.staffingTenantIds(),
        )
        MySqlTestSupport.deleteAll(dataSource, TestTables.staffingTenantTables())
        MySqlTestSupport.deleteStaffingLinks(dataSource, TestTables.staffingTenantIds())
        MySqlTestSupport.deleteAll(
            dataSource,
            TestTables.OUTBOX_TENANT_TEMPLATES.flatMap { t -> TestTables.staffingTenantIds().map { "${t}_$it" } },
        )
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))
        MySqlTestSupport.deleteStaffingSequences(dataSource, TestTables.staffingTenantIds())

        phoneSequence = 700

        structure.put(EmployeeNumbering.employeeId(tenantA, 1), OrgNodeType.HQ, "接口测试机构")
        structure.put(campusA, OrgNodeType.CAMPUS, "总校", unitId = campusA)
        clazzes.putClazz(clazzA, campusA, name = "一年一班", displayName = "一年级·一年一班", clazzType = ClazzType.PROMOTION)
        clazzes.putClazz(clazzEmpty, campusA, name = "一年三班", displayName = "一年级·一年三班")
    }

    @AfterEach
    fun cleanUp() {
        TenantContext.clear()
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TestTables.STAFFING_TEMPLATES)
        MySqlTestSupport.deleteAll(
            dataSource,
            TestTables.OUTBOX_TENANT_TEMPLATES.flatMap { t -> TestTables.staffingTenantIds().map { "${t}_$it" } },
        )
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))
    }

    /**
     * 正常态：`data` 是**数组**、`employeeId` 是**字符串**、字段恰好 6 个、顺序固定。
     *
     * 字段级断言用 `doesNotExist()` 而不是"数一下键的个数"：漏下发与多下发都要能被指出来，
     * 而 `§4.6` 的每一项（`endDate`/`isOpen`/`clazzName`/`campusName`/`phone`/`explicitRoleCodes`）
     * 都有自己的理由，逐条钉住才看得出是哪一条被破坏了。
     */
    @Test
    fun `GET 班级任教名单：data 是数组、employeeId 是字符串、字段恰好 6 个`() {
        val headTeacher = onboard("张三")
        val teacher = onboard("王五")
        val lifeTeacher = onboard("赵六")
        val released = onboard("李四")

        TenantContext.runWith(tenantA) {
            commands.handle(AssignTeachingCmd(headTeacher, clazzA, TeachingType.HEAD_TEACHER, september1))
            commands.handle(AssignTeachingCmd(lifeTeacher, clazzA, TeachingType.LIFE_TEACHER, september1))
            commands.handle(AssignTeachingCmd(teacher, clazzA, TeachingType.TEACHER, september1))
            commands.handle(AssignTeachingCmd(released, clazzA, TeachingType.TEACHER, LocalDate.of(2026, 8, 1)))
            commands.handle(
                ReleaseTeachingCmd(released, clazzA, TeachingType.TEACHER, releasedEndDate = LocalDate.of(2026, 8, 31)),
            )
        }

        TenantContext.runWith(tenantA) {
            mockMvc.get("/api/staffing/clazzes/$clazzA/teachings") {}
                .andExpect {
                    status { isOk() }
                    jsonPath("$.code") { value(0) }
                    jsonPath("$.data") { isArray() }
                    jsonPath("$.data.length()") { value(3) }

                    // 顺序：班主任 → 普通老师 → 生活老师
                    jsonPath("$.data[0].employeeId") { value(headTeacher.toString()) }
                    jsonPath("$.data[0].type") { value("HEAD_TEACHER") }
                    jsonPath("$.data[0].typeName") { value("班主任老师") }
                    jsonPath("$.data[0].employeeName") { value("张三") }
                    jsonPath("$.data[0].fromDate") { value("2026-09-01") }
                    jsonPath("$.data[0].derivedRoleCode") { value("teacher-head") }
                    jsonPath("$.data[1].employeeId") { value(teacher.toString()) }
                    jsonPath("$.data[1].derivedRoleCode") { value("teacher") }
                    jsonPath("$.data[2].employeeId") { value(lifeTeacher.toString()) }
                    jsonPath("$.data[2].derivedRoleCode") { value("teacher-life") }

                    // §4.6：这些字段**一个都不许出现**
                    jsonPath("$.data[0].endDate") { doesNotExist() }
                    jsonPath("$.data[0].isOpen") { doesNotExist() }
                    jsonPath("$.data[0].clazzId") { doesNotExist() }
                    jsonPath("$.data[0].clazzName") { doesNotExist() }
                    jsonPath("$.data[0].campusId") { doesNotExist() }
                    jsonPath("$.data[0].campusName") { doesNotExist() }
                    jsonPath("$.data[0].phone") { doesNotExist() }
                    jsonPath("$.data[0].explicitRoleCodes") { doesNotExist() }
                }
        }
    }

    /** 班级存在但没有开放任教段 ⇒ `200` + `data: []`（**不是** `null`、也不是 404/400）。 */
    @Test
    fun `GET 班级任教名单：没有开放段时 data 是空数组`() {
        onboard("张三")

        TenantContext.runWith(tenantA) {
            mockMvc.get("/api/staffing/clazzes/$clazzEmpty/teachings") {}
                .andExpect {
                    status { isOk() }
                    jsonPath("$.code") { value(0) }
                    jsonPath("$.data") { isArray() }
                    jsonPath("$.data.length()") { value(0) }
                }
        }
    }

    /**
     * `clazzId` 不存在 ⇒ `400 + 90001` + `data.fieldErrors.clazzId`。
     *
     * 这条与上一条是**一对**：两者都"没有数据"，但一个 200、一个 400——
     * 差别就是"班级不存在"这个事实必须被区分出来（否则拼错的 id 会显示成"暂无任课教师"）。
     */
    @Test
    fun `GET 班级任教名单：clazzId 不存在时 400 加 90001 与字段级明细`() {
        val missing = clazzA + 999L

        TenantContext.runWith(tenantA) {
            mockMvc.get("/api/staffing/clazzes/$missing/teachings") {}
                .andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
                    jsonPath("$.code") { value(90001) }
                    jsonPath("$.data.fieldErrors.clazzId") { exists() }
                }
        }
    }

    /**
     * `clazzId` **不是数字** ⇒ 也是 `400 + 90001`（参数绑定失败那条分支，没有 `fieldErrors`）。
     *
     * 记下来是为了免歧义：两种输入错误**同码不同文案**，前端处理动作一致（把班级项标红），
     * 但排障时要知道后者来自 Spring 的类型转换，不是我们的业务分支。
     */
    @Test
    fun `GET 班级任教名单：clazzId 非数字时 400 加 90001`() {
        TenantContext.runWith(tenantA) {
            mockMvc.get("/api/staffing/clazzes/not-a-number/teachings") {}
                .andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
                }
        }
    }

    /** 出参的 `fromDate` 是 `yyyy-MM-dd` 字符串（不是时间戳、也不带时区）。 */
    @Test
    fun `GET 班级任教名单：fromDate 是 yyyy-MM-dd 字符串`() {
        val teacher = onboard("张三")
        TenantContext.runWith(tenantA) {
            commands.handle(
                AssignTeachingCmd(teacher, clazzA, TeachingType.HEAD_TEACHER, LocalDate.of(2026, 12, 25)),
            )
        }

        TenantContext.runWith(tenantA) {
            val body = mockMvc.get("/api/staffing/clazzes/$clazzA/teachings") {}
                .andExpect { status { isOk() } }
                .andReturn().response.contentAsString
            assertTrue(
                body.contains("\"fromDate\":\"2026-12-25\""),
                "fromDate 必须是 yyyy-MM-dd 字符串（日期口径不带时区，避免前端按本地时区偏移一天）：$body",
            )
        }
    }

    private fun onboard(name: String): Long = TenantContext.runWith(tenantA) {
        commands.handle(
            OnboardEmployeeCmd(
                profile = EmployeeProfile(
                    name = name,
                    phone = "1399999${(phoneSequence++).toString().padStart(4, '0')}",
                    onboardedAt = Instant.parse("2026-09-01T00:00:00Z"),
                ),
                unitId = campusA,
            ),
        ).aggregateId.toLong()
    }
}
