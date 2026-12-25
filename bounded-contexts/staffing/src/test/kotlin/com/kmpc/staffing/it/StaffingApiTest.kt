package com.kmpc.staffing.it

import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.port.TenantBrief
import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.contracts.vo.TeachingType
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import com.kmpc.platform.testing.TestTenants
import com.kmpc.staffing.domain.employee.EmployeeNumbering
import com.kmpc.staffing.domain.employee.TestNodeIds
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
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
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
 * api 层端到端测试：HTTP → 命令/查询 → 分表 → 出参装配。
 *
 * 这一层要证明的是**接线**，不是业务规则（后者由聚合单测与集成测试覆盖）：
 * 1. 控制器把请求翻译成正确的命令，并把 `aggregateId` 与事件数回给调用方；
 * 2. 异常处理器把领域异常映射成**正确的状态码与业务码**，而不是 500——
 *    调用方依赖这个区分来决定"重试"还是"改数据"；
 * 3. 出参里的名称是**读侧装配**的（`unitName` 来自组织树，不落库），
 *    敏感字段（手机号/身份证号）已**脱敏**。
 *
 * ## 租户上下文从哪来（本测试的边界，必须说清）
 *
 * 生产里租户上下文由请求链路上的过滤器建立（`X-Tenant-Id` + 有效员工关系校验）。
 * 那个过滤器属于**组合根**（`app/kmp3-app`），不在本模块里，因此本测试在调用 MockMvc
 * 之前**直接建立**租户上下文（MockMvc 与测试同线程，上下文因此对请求处理线程可见）。
 *
 * 这样测的好处是边界清楚：本模块保证"给定租户上下文，控制器行为正确"，
 * 组合根保证"上下文来自已认证的凭据"。反过来说，本测试**不**覆盖鉴权——
 * 控制器上的 `@PreAuthorize` 由组合根的 `@EnableMethodSecurity` 生效，
 * 本模块刻意不引入 security starter（见 `build.gradle.kts` 的说明）。
 */
@SpringBootTest(classes = [StaffingApiTest.TestApplication::class])
@AutoConfigureMockMvc
class StaffingApiTest {

    @SpringBootApplication
    @EntityScan("com.kmpc")
    class TestApplication {

        /** 入驻步骤回报替身（生产里由 platform-tenant 供应；入驻订阅方依赖它）。 */
        @Bean
        fun itOnboardingStepReportingPort(): InMemoryOnboardingStepReportingPort =
            InMemoryOnboardingStepReportingPort()

        /**
         * 固定起始号的雪花 id 替身：让关联 id 可预测。
         *
         * 起始号与 `StaffingIntegrationTest` **刻意错开**（那里 8_000_000_000，
         * 这里 8_500_000_000）：两个测试类写的是同一批测试租户分表，
         * 起始号相同会让"另一个类漏清场的残留行"与本次生成的 id 撞在主键上，
         * 表现为另一种随机红灯。
         */
        @Bean
        fun itIdGenerator(): IdGenerator = object : IdGenerator {
            private val counter = AtomicLong(8_500_000_000L)
            override fun nextId(): Long = counter.getAndIncrement()
        }

        /** 固定时钟：让"入职时间"这类出参可复现。 */
        @Bean
        fun itClock(): Clock = Clock.fixed(Instant.parse("2026-09-01T00:00:00Z"), ZoneOffset.UTC)

        @Bean
        fun itStructureQueryPort(): InMemoryStructureQueryPort = InMemoryStructureQueryPort()

        /** 班级查询替身（生产里由 org-structure 供应；V4 起班级不再由组织树回答）。 */
        @Bean
        fun itClazzQueryPort(): InMemoryClazzQueryPort = InMemoryClazzQueryPort()

        @Bean
        fun itRoleCatalogPort(): InMemoryRoleCatalogPort = InMemoryRoleCatalogPort()

        /** 租户内置角色开通替身（生产里由 identity-access 供应；入驻订阅方依赖它）。 */
        @Bean
        fun itTenantRoleProvisioningPort(): InMemoryTenantRoleProvisioningPort =
            InMemoryTenantRoleProvisioningPort()

        /** 账号开通替身（生产里由 identity-access 供应）：按手机号查/建账号。 */
        @Bean
        fun itAccountProvisioningPort(): InMemoryAccountProvisioningPort = InMemoryAccountProvisioningPort()

        /** 通知替身（生产里由 identity 供应）：记录初始口令是否下发。 */
        @Bean
        fun itNotificationPort(): RecordingNotificationPort = RecordingNotificationPort()

        @Bean
        fun itTenantViewPort(): TenantViewPort = object : TenantViewPort {
            private val names = mapOf(TestTenants.STAFFING_A to "接口测试机构")

            override fun statusOf(tenantId: Long): TenantStatus? =
                if (tenantId == TestTenants.STAFFING_A) TenantStatus.ACTIVE else null

            override fun nameOf(tenantId: Long): String? =
                if (tenantId == TestTenants.STAFFING_A) "接口测试机构" else null

            /** 批量点：只回确实存在的 id（与逐条 `statusOf` + `nameOf` 逐字等价）。 */
            override fun briefsOf(tenantIds: Collection<Long>): Map<Long, TenantBrief> =
                tenantIds.distinct()
                    .mapNotNull { id -> names[id]?.let { TenantBrief(tenantId = id, name = it, status = TenantStatus.ACTIVE) } }
                    .associateBy { it.tenantId }

            /** 平台管理员路径（本测试不走）；接口的方法必须实现。 */
            override fun allTenants(): List<TenantBrief> =
                names.entries.map { TenantBrief(tenantId = it.key, name = it.value, status = TenantStatus.ACTIVE) }
        }
    }

    @Autowired private lateinit var mockMvc: MockMvc

    @Autowired private lateinit var structure: InMemoryStructureQueryPort

    @Autowired private lateinit var clazzes: InMemoryClazzQueryPort

    @Autowired private lateinit var accountProvisioning: InMemoryAccountProvisioningPort

    @Autowired private lateinit var notifications: RecordingNotificationPort

    @Autowired private lateinit var dataSource: DataSource

    private val tenantA: Long = TestTenants.STAFFING_A

    private val campusA: Long = EmployeeNumbering.employeeId(tenantA, 2)

    /** A 租户校区下的教务部 id（部门/班级 id = 单位 id + 5 位下级序号）。 */
    private val departmentA: Long = TestNodeIds.subNodeId(campusA, 1)

    /** A 租户校区下的班级 id。 */
    private val clazzA: Long = TestNodeIds.subNodeId(campusA, 2)

    /** 显式指定账号的运维路径用的账号 id（先经替身注册，否则会 30008）。 */
    private val accountA: Long = 7_000_000_000_001L

    private var phoneSequence = 200

    private fun nextPhone(): String = "1399999${(phoneSequence++).toString().padStart(4, '0')}"

    @BeforeEach
    fun prepareSchema() {
        MySqlTestSupport.ensureTenantClones(dataSource, TestTables.STAFFING_TEMPLATES, TestTables.staffingTenantIds())
        MySqlTestSupport.ensureTenantClones(
            dataSource,
            TestTables.OUTBOX_TENANT_TEMPLATES,
            TestTables.staffingTenantIds(),
        )
        MySqlTestSupport.deleteAll(dataSource, TestTables.staffingTenantTables())
        // 平台表按**测试租户**收窄（整表 DELETE 会删掉同库其他租户的关联行）
        MySqlTestSupport.deleteStaffingLinks(dataSource, TestTables.staffingTenantIds())
        MySqlTestSupport.deleteAll(dataSource, outboxTables())
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))
        MySqlTestSupport.deleteStaffingSequences(dataSource, TestTables.staffingTenantIds())
        // 替身是单例 Bean，跨用例共享：账号替身记录着"哪个手机号已有账号"，
        // 通知替身记录着"发过哪些短信"，不清会让上一用例的事实泄漏到本用例
        accountProvisioning.reset()
        notifications.sent.clear()
        phoneSequence = 200

        structure.put(EmployeeNumbering.employeeId(tenantA, 1), OrgNodeType.HQ, "接口测试机构")
        structure.put(campusA, OrgNodeType.CAMPUS, "总校", unitId = campusA)
        structure.put(departmentA, OrgNodeType.DEPARTMENT, "教务部", unitId = campusA)
        // 班级走**班级端口**（V4：班级不在组织树里）；刻意让展示名与原始名不同，
        // 这样"出参里的 clazzName 取的是展示名（displayName）"才是一条真的断言
        clazzes.putClazz(
            clazzA,
            campusA,
            name = "一年一班",
            displayName = "一年级·一年一班",
            clazzType = ClazzType.PROMOTION,
        )

        // 运维路径要绑的那个账号先存在（否则走 30008 的路径）
        accountProvisioning.registerAccount(accountA, nextPhone())
    }

    @AfterEach
    fun cleanUp() {
        TenantContext.clear()
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TestTables.STAFFING_TEMPLATES)
        MySqlTestSupport.deleteAll(dataSource, outboxTables())
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))
    }

    @Test
    fun `建档到详情：HTTP 全链路、读侧名称装配与敏感字段脱敏`() {
        val phone = nextPhone()
        TenantContext.runWith(tenantA) {
            val body = mockMvc.post("/api/staffing/employees") {
                contentType = MediaType.APPLICATION_JSON
                // 请求体里的 id 必须是**数字**（id 已是 bigint；带引号的字符串会被 Jackson 拒绝）
                content = """
                    {"name":"张三","phone":"$phone","gender":"MALE",
                     "idCardNo":"110101199001011234","address":"北京市朝阳区",
                     "unitId":$campusA,"departmentIds":[$departmentA],"roleCodes":["coach"]}
                """.trimIndent()
            }.andExpect {
                status { isOk() }
            }.andReturn().response.contentAsString

            val employeeId = body.substringAfter("\"aggregateId\":\"").substringBefore("\"")
            assertEquals(EmployeeNumbering.employeeId(tenantA, 1).toString(), employeeId)
            assertEquals(1, body.substringAfter("\"recordedEvents\":").substringBefore("}").trim().toInt())

            // 详情：名称由读侧装配（`unitName` 来自组织树，不落库），敏感字段脱敏
            mockMvc.get("/api/staffing/employees/$employeeId") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.name") { value("张三") }
                jsonPath("$.data.phone") { value("139****0201") }
                jsonPath("$.data.gender") { value("MALE") }
                jsonPath("$.data.genderName") { value("男") }
                jsonPath("$.data.idCardNo") { value("110***********1234") }
                jsonPath("$.data.unitName") { value("总校") }
                jsonPath("$.data.departments[0].name") { value("教务部") }
                jsonPath("$.data.explicitRoleCodes[0]") { value("coach") }
                jsonPath("$.data.status") { value("ACTIVE") }
                jsonPath("$.data.accountId") { value(null) }
                jsonPath("$.data.resigned") { value(false) }
                jsonPath("$.data.canPurgeDirectly") { value(true) }
            }

            // 列表与按单位/状态过滤（2026-10-05 起是**分页外壳**：`$.data.items`，不是裸数组）
            mockMvc.get("/api/staffing/employees") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.items.length()") { value(1) }
                jsonPath("$.data.page") { value(1) }
                jsonPath("$.data.size") { value(20) }
                // `total` 是 Long ⇒ 平台序列化成**字符串**（前端按字符串读；见 §3.9 的员工列表小节）
                jsonPath("$.data.total") { value("1") }
                jsonPath("$.data.totalPages") { value(1) }
            }
            mockMvc.get("/api/staffing/employees?unitId=$campusA") {
            }.andExpect { status { isOk() } }
            mockMvc.get("/api/staffing/employees?unitId=${EmployeeNumbering.employeeId(tenantA, 1)}") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.items.length()") { value(0) }
            }
            // 注销状态可查询（需求 2）：还没人注销 ⇒ RESIGNED 过滤返回空
            mockMvc.get("/api/staffing/employees?status=RESIGNED") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.items.length()") { value(0) }
            }
        }
    }

    @Test
    fun `异常映射：不存在与冲突都是 400（业务失败一律 400），而不是 500`() {
        TenantContext.runWith(tenantA) {
            // 员工不存在 ⇒ 400 + 30001
            mockMvc.get("/api/staffing/employees/900070100042") {
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.EMPLOYEE_NOT_FOUND.code) }
            }

            // 单位在组织树里不存在 ⇒ 400 + 30005（业务失败一律 400；冲突原因由 code 点名）
            mockMvc.post("/api/staffing/employees") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"name":"张三","phone":"${nextPhone()}","unitId":${EmployeeNumbering.employeeId(tenantA, 9)}}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.EMPLOYEE_UNIT_INVALID.code) }
            }

            // 角色 code 不存在 ⇒ 400 + 30007
            mockMvc.post("/api/staffing/employees") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"name":"张三","phone":"${nextPhone()}","unitId":$campusA,"roleCodes":["no-such-role"]}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.ROLE_CODE_NOT_FOUND.code) }
            }

            // 手机号缺失 ⇒ 400（员工手机号是必填项）
            mockMvc.post("/api/staffing/employees") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"name":"张三","unitId":$campusA}"""
            }.andExpect { status { isBadRequest() } }

            // 手机号重复 ⇒ 400 + 30009
            val taken = nextPhone()
            onboardViaHttp("张三", taken)
            mockMvc.post("/api/staffing/employees") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"name":"李四","phone":"$taken","unitId":$campusA}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.EMPLOYEE_PHONE_TAKEN.code) }
            }

            // 手工授予内置派生角色 ⇒ 400 + 30013（需求 6）
            val employeeId = onboardViaHttp("王五", nextPhone())
            mockMvc.post("/api/staffing/employees/$employeeId/roles/grant") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"roleCodes":["teacher-head"]}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.ROLE_NOT_ASSIGNABLE.code) }
            }
        }
    }

    @Test
    fun `改档 调岗 部门挂载 授撤角色 任教 离职 与 账号关联的端点链路`() {
        TenantContext.runWith(tenantA) {
            val phone = nextPhone()
            val employeeId = onboardViaHttp("张三", phone)

            // 改档（整体替换档案）
            mockMvc.post("/api/staffing/employees/$employeeId/profile") {
                contentType = MediaType.APPLICATION_JSON
                content = """
                    {"name":"张三丰","phone":"$phone","gender":"FEMALE",
                     "onboardedAt":"2026-09-01T00:00:00Z"}
                """.trimIndent()
            }.andExpect { status { isOk() } }
            mockMvc.get("/api/staffing/employees/$employeeId") {
            }.andExpect {
                jsonPath("$.data.name") { value("张三丰") }
                jsonPath("$.data.genderName") { value("女") }
            }

            // 部门挂载（整体替换）
            mockMvc.post("/api/staffing/employees/$employeeId/assign-org") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"departmentIds":[$departmentA]}"""
            }.andExpect { status { isOk() } }
            mockMvc.get("/api/staffing/employees/$employeeId") {
            }.andExpect { jsonPath("$.data.departments.length()") { value(1) } }

            // 调岗到总部：原单位下的部门挂载被清空；**任教段不受影响**（v3）
            mockMvc.post("/api/staffing/employees/$employeeId/transfer") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"unitId":${EmployeeNumbering.employeeId(tenantA, 1)}}"""
            }.andExpect { status { isOk() } }
            mockMvc.get("/api/staffing/employees/$employeeId") {
            }.andExpect {
                jsonPath("$.data.unitName") { value("接口测试机构") }
                jsonPath("$.data.departments.length()") { value(0) }
            }

            // 分配任教（跨校区也合法：这里员工在总部、班级在校区）
            mockMvc.post("/api/staffing/employees/$employeeId/teachings") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"clazzId":$clazzA,"type":"HEAD_TEACHER","fromDate":"${LocalDate.of(2026, 9, 1)}"}"""
            }.andExpect { status { isOk() } }
            mockMvc.get("/api/staffing/employees/$employeeId") {
            }.andExpect {
                jsonPath("$.data.teachings[0].type") { value("HEAD_TEACHER") }
                jsonPath("$.data.teachings[0].typeName") { value("班主任老师") }
                // 班级名是**展示名**（供应方按业务今天解析学期后合成的"年级·班级名"），
                // 不是 `ClazzBrief.name` 那个原始名；校区 id/名来自班级快照，不是组织树
                jsonPath("$.data.teachings[0].clazzName") { value("一年级·一年一班") }
                jsonPath("$.data.teachings[0].campusName") { value("总校") }
                jsonPath("$.data.teachings[0].isOpen") { value(true) }
                // 派生角色在出参里可见，但**不在** explicitRoleCodes 里（任教关系是唯一事实来源）
                jsonPath("$.data.derivedRoleCodes[0]") { value("teacher-head") }
                jsonPath("$.data.explicitRoleCodes.length()") { value(0) }
            }

            // 同班同类型再分配 ⇒ 400 + 30011
            mockMvc.post("/api/staffing/employees/$employeeId/teachings") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"clazzId":$clazzA,"type":"HEAD_TEACHER","fromDate":"${LocalDate.of(2026, 9, 1)}"}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.TEACHING_ASSIGNMENT_CONFLICT.code) }
            }

            // 解除任教：固定时钟是 2026-09-01，默认截止日 = 昨天(2026-08-31) ≤ fromDate(2026-09-01)
            // ⇒ 走"当日建立当日解除"的物理移除路径（留一段 from == end 的记录没有信息量）
            mockMvc.post("/api/staffing/employees/$employeeId/teachings/release") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"clazzId":$clazzA,"type":"HEAD_TEACHER"}"""
            }.andExpect { status { isOk() } }
            mockMvc.get("/api/staffing/employees/$employeeId") {
            }.andExpect {
                jsonPath("$.data.teachings.length()") { value(0) }
                jsonPath("$.data.derivedRoleCodes.length()") { value(0) }
            }

            // 显式传截止日（晚于起始日）⇒ 走截断路径：历史段保留、开放段消失
            mockMvc.post("/api/staffing/employees/$employeeId/teachings") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"clazzId":$clazzA,"type":"TEACHER","fromDate":"${LocalDate.of(2026, 9, 1)}"}"""
            }.andExpect { status { isOk() } }
            mockMvc.post("/api/staffing/employees/$employeeId/teachings/release") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"clazzId":$clazzA,"type":"TEACHER","releasedEndDate":"${LocalDate.of(2026, 9, 10)}"}"""
            }.andExpect { status { isOk() } }
            mockMvc.get("/api/staffing/employees/$employeeId") {
            }.andExpect {
                jsonPath("$.data.teachings[0].isOpen") { value(false) }
                jsonPath("$.data.teachings[0].endDate") { value("2026-09-10") }
            }

            // 授/撤角色（幂等：重复授予返回 0 个事件，而不是报错）。
            // "coach" 是非派生码——"teacher" 是任教派生的 code，授予它会被 30013 拒绝
            mockMvc.post("/api/staffing/employees/$employeeId/roles/grant") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"roleCodes":["coach"]}"""
            }.andExpect { status { isOk() } }
            mockMvc.post("/api/staffing/employees/$employeeId/roles/grant") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"roleCodes":["coach"]}"""
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.recordedEvents") { value(0) }
            }
            mockMvc.post("/api/staffing/employees/$employeeId/roles/revoke") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"roleCodes":["coach"]}"""
            }.andExpect { status { isOk() } }
            mockMvc.get("/api/staffing/employees/$employeeId") {
            }.andExpect { jsonPath("$.data.explicitRoleCodes.length()") { value(0) } }

            // 账号关联（主流程：按员工手机号查/建账号）
            mockMvc.post("/api/staffing/employees/$employeeId/account-link") {
                contentType = MediaType.APPLICATION_JSON
                content = """{}"""
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.accountCreated") { value(true) }
                jsonPath("$.data.notified") { value(true) }
            }
            assertTrue(notifications.sent.isNotEmpty(), "新建账号必须下发初始口令")
            assertEquals(1, notifications.sent.size)

            // 同号再绑另一名员工 ⇒ 400 + 30003（同账号同租户只能有一条有效关联）
            val other = onboardViaHttp("李四", nextPhone())
            mockMvc.post("/api/staffing/employees/$other/account-link") {
                contentType = MediaType.APPLICATION_JSON
                content = """{}"""
            }.andExpect { status { isOk() } } // 李四有自己的手机号 ⇒ 建自己的账号，成功

            mockMvc.post("/api/staffing/employees/$employeeId/account-link/remove") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"reason":"换账号"}"""
            }.andExpect { status { isOk() } }
            mockMvc.post("/api/staffing/employees/$employeeId/account-link/remove") {
            }.andExpect { status { isBadRequest() } }

            // 运维路径：显式指定账号 id（账号不存在 ⇒ 400 + 30008）
            mockMvc.post("/api/staffing/employees/$employeeId/account-link") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"accountId":$accountA}"""
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.accountCreated") { value(false) }
            }
            mockMvc.post("/api/staffing/employees/$employeeId/account-link/remove") {
            }.andExpect { status { isOk() } }
            mockMvc.post("/api/staffing/employees/$employeeId/account-link") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"accountId":777777777777}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.EMPLOYEE_ACCOUNT_NOT_FOUND.code) }
            }

            // 注销：终止态。重复注销走聚合不变量（`requireInvariant`）⇒ **400 + 90008**
            mockMvc.post("/api/staffing/employees/$employeeId/resign") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"reason":"个人原因"}"""
            }.andExpect { status { isOk() } }
            mockMvc.get("/api/staffing/employees/$employeeId") {
            }.andExpect {
                jsonPath("$.data.resigned") { value(true) }
                jsonPath("$.data.status") { value("RESIGNED") }
            }
            mockMvc.post("/api/staffing/employees/$employeeId/resign") {
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.INVARIANT_VIOLATED.code) }
            }
            // 注销状态可查询（需求 2）：分页外壳下 `total` 是**筛选后**条数 ⇒ 这里正好等于 1
            mockMvc.get("/api/staffing/employees?status=RESIGNED") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.items.length()") { value(1) }
                jsonPath("$.data.total") { value("1") }
            }

            // 彻底删除（已注销 ⇒ 允许），删除后查不到
            mockMvc.post("/api/staffing/employees/$employeeId/delete") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"reason":"清理"}"""
            }.andExpect { status { isOk() } }
            mockMvc.get("/api/staffing/employees/$employeeId") {
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.EMPLOYEE_NOT_FOUND.code) }
            }
        }
    }

    /** 经 HTTP 建档并返回员工 id（`aggregateId` 是字符串，这里原样返回给 URL 用）。 */
    private fun onboardViaHttp(name: String, phone: String): String {
        val body = mockMvc.post("/api/staffing/employees") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"$name","phone":"$phone","unitId":$campusA}"""
        }.andExpect { status { isOk() } }.andReturn().response.contentAsString
        return body.substringAfter("\"aggregateId\":\"").substringBefore("\"")
    }

    private fun outboxTables(): List<String> = TestTables.OUTBOX_TENANT_TEMPLATES.flatMap { template ->
        TestTables.staffingTenantIds().map { "${template}_$it" }
    }
}
