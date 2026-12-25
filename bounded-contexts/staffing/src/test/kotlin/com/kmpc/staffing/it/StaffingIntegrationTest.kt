package com.kmpc.staffing.it

import com.kmpc.contracts.event.ClazzClosedEvt
import com.kmpc.contracts.event.OnboardingStep
import com.kmpc.contracts.event.TenantRegisteredEvt
import com.kmpc.contracts.port.AccountProvisioningPort
import com.kmpc.contracts.port.ClazzTeachingSpec
import com.kmpc.contracts.port.NotificationPort
import com.kmpc.contracts.port.RoleCatalogPort
import com.kmpc.contracts.port.StaffDirectoryPort
import com.kmpc.contracts.port.StaffingValidationPort
import com.kmpc.contracts.port.StructureQueryPort
import com.kmpc.contracts.port.TeachingAssignmentRef
import com.kmpc.contracts.port.TenantBrief
import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.contracts.vo.TeachingType
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.platform.domain.InvariantViolationException
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.outbox.codec.JacksonOutboxEventCodec
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import com.kmpc.platform.testing.TestTenants
import com.kmpc.staffing.application.AccountAlreadyLinkedException
import com.kmpc.staffing.application.EmployeeDeleteWindowExpiredException
import com.kmpc.staffing.application.EmployeeNotFoundException
import com.kmpc.staffing.application.EmployeePhoneTakenException
import com.kmpc.staffing.application.EmployeeSubNodeInvalidException
import com.kmpc.staffing.application.EmployeeUnitInvalidException
import com.kmpc.staffing.application.LinkNotFoundException
import com.kmpc.staffing.application.RoleCodeNotFoundException
import com.kmpc.staffing.application.RoleNotAssignableException
import com.kmpc.staffing.application.TeachingAssignmentConflictException
import com.kmpc.staffing.application.command.AssignEmployeeOrgCmd
import com.kmpc.staffing.application.command.AssignTeachingCmd
import com.kmpc.staffing.application.command.DeleteEmployeeCmd
import com.kmpc.staffing.application.command.EmployeeAccountLinkHandler
import com.kmpc.staffing.application.command.EmployeeCommandHandler
import com.kmpc.staffing.application.command.LinkEmployeeAccountCmd
import com.kmpc.staffing.application.command.OnboardEmployeeCmd
import com.kmpc.staffing.application.command.ReleaseTeachingCmd
import com.kmpc.staffing.application.command.ResignEmployeeCmd
import com.kmpc.staffing.application.command.RevokeEmployeeAccountLinkCmd
import com.kmpc.staffing.application.command.RevokeEmployeeRolesCmd
import com.kmpc.staffing.application.query.EmployeeQueryService
import com.kmpc.staffing.domain.employee.EmployeeListFilter
import com.kmpc.staffing.domain.employee.EmployeeNumbering
import com.kmpc.staffing.domain.employee.EmployeeProfile
import com.kmpc.staffing.domain.employee.EmployeeStatus
import com.kmpc.staffing.domain.employee.TeachingReleasedEvt
import com.kmpc.staffing.domain.employee.TestNodeIds
import com.kmpc.staffing.domain.port.EmployeeAccountLinkRepository
import com.kmpc.staffing.domain.port.EmployeeRepository
import com.kmpc.staffing.infrastructure.autoconfigure.StaffingAutoConfiguration
import com.kmpc.staffing.infrastructure.event.StaffingClazzClosedListener
import com.kmpc.staffing.infrastructure.event.StaffingTenantEventListener
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * staffing 的真实 MySQL 集成测试（本批次的验收证据）。
 *
 * 覆盖"只有真库 + 真接线才能证伪"的性质：
 *
 * 1. **租户分表路由**：同一个逻辑表 `t_employee` 在不同租户上下文落到不同物理表，A 读不到 B；
 * 2. **发件箱落库**：E1~E7 真的进 `t_outbox_event_<tenantId>`（类型已登记、与聚合状态同事务）；
 * 3. **唯一有效关联**：同账号同租户重复关联被拒；**数据库唯一索引**也真的存在
 *    （直接插两行有效关联必须被索引拦住——应用层预检查在并发下靠不住）；
 * 4. **入驻订阅**：`TenantRegisteredEvt` → 总部下的 `admin` 员工 + 与创建者账号的关联，
 *    且重复投递幂等；总部不存在时**响亮失败**（不能把员工挂在不存在的单位上）；
 * 5. **两个对外端口**返回真库数据：`StaffDirectoryPort`（工作空间清单）与
 *    `StaffingValidationPort`（教师在职校验 / 任教分配）。
 *
 * 测试类放在 `com.kmpc.staffing.it`（**不是**四层包内）是刻意的：组合根的包决定 Spring 的
 * 默认扫描范围，放在四层包之下会让"测试自己扫到了什么"掩盖"AutoConfiguration 是否真的接上了"。
 */
@SpringBootTest(classes = [StaffingIntegrationTest.TestApplication::class])
class StaffingIntegrationTest {

    /**
     * 测试用组合根。
     *
     * `@EntityScan("com.kmpc")`：本模块的实体 + `platform-outbox` 的实体
     * （后者证明发件箱表也在租户表清单里，会被一起克隆）。
     */
    @SpringBootApplication
    @EntityScan("com.kmpc")
    class TestApplication {

        /**
         * 固定起始号的雪花 id 替身：让测试数据的 id 可预测、可断言。
         *
         * 刻意不用真的 `SnowflakeIdGenerator`（依赖系统时钟，断言里出现时间相关的 id
         * 会让用例不可复现）。`@ConditionalOnMissingBean` 让这个 Bean 覆盖自动装配的默认实现。
         */
        /** 入驻步骤回报替身（生产里由 platform-tenant 供应；入驻订阅方依赖它）。 */
        @Bean
        fun itOnboardingStepReportingPort(): InMemoryOnboardingStepReportingPort =
            InMemoryOnboardingStepReportingPort()

        @Bean
        fun itIdGenerator(): IdGenerator = object : IdGenerator {
            private val counter = AtomicLong(8_000_000_000L)
            override fun nextId(): Long = counter.getAndIncrement()
        }

        /** 固定时钟：让"入职时间/离职时间"这类断言可复现。 */
        @Bean
        fun itClock(): Clock = Clock.fixed(Instant.parse("2026-09-01T00:00:00Z"), ZoneOffset.UTC)

        /**
         * 组织结构替身（生产里由 org-structure 供应）。
         *
         * 用内存替身而不是引入 org-structure 模块：本模块要证明的是自己的接线，
         * 引入另一个上下文会连带它的实体扫描、DDL 与事件装配（理由见 `TestSuppliers.kt`）。
         * 跨上下文的真实组合由组合根 E2E 证明。
         */
        @Bean
        fun itStructureQueryPort(): InMemoryStructureQueryPort = InMemoryStructureQueryPort()

        /**
         * 班级查询替身（生产里由 org-structure 供应）。
         *
         * V4 起班级**不**由组织树回答（不进 `t_org_node`），因此它是**另一个**替身：
         * 两者合并会让"staffing 把班级当组织节点用"这类回归在测试里静默通过（C21 的缺陷正是这个）。
         */
        @Bean
        fun itClazzQueryPort(): InMemoryClazzQueryPort = InMemoryClazzQueryPort()

        /** 角色目录替身（生产里由 identity-access 供应）。 */
        @Bean
        fun itRoleCatalogPort(): InMemoryRoleCatalogPort = InMemoryRoleCatalogPort()

        /**
         * 租户内置角色开通替身（生产里由 identity-access 的 `TenantAdminRoleProvisioner` 供应）。
         *
         * 它是"新租户自举"的关键一环：入驻订阅方先开通内置管理员角色，再把它授予管理员员工。
         */
        @Bean
        fun itTenantRoleProvisioningPort(): InMemoryTenantRoleProvisioningPort =
            InMemoryTenantRoleProvisioningPort()

        /**
         * 账号开通替身（生产里由 identity-access 的 `AccountProvisioningAdapter` 供应）。
         *
         * 它回答"按这个手机号有没有账号"：staffing 的关联命令据此决定"新建还是复用"，
         * 而账号本身（`p_account`）由 identity 维护，本模块的测试不需要它真的存在。
         */
        @Bean
        fun itAccountProvisioningPort(): InMemoryAccountProvisioningPort = InMemoryAccountProvisioningPort()

        /**
         * 通知替身（生产里由 identity 的 `MockNotificationPort` / `UnavailableNotificationPort` 供应）。
         *
         * 记录"发过哪些短信"，供断言"初始口令确实下发了"。
         */
        @Bean
        fun itNotificationPort(): RecordingNotificationPort = RecordingNotificationPort()

        /** 租户视图替身（生产里由 platform-tenant 供应）：本测试只关心名称与状态。 */
        @Bean
        fun itTenantViewPort(): TenantViewPort = object : TenantViewPort {
            private val names = mapOf(
                TestTenants.STAFFING_A to "集成测试机构 A",
                TestTenants.STAFFING_B to "集成测试机构 B",
            )

            override fun statusOf(tenantId: Long): TenantStatus? =
                if (names.containsKey(tenantId)) TenantStatus.ACTIVE else null

            override fun nameOf(tenantId: Long): String? = names[tenantId]

            /**
             * 批量点（工作空间清单装配用）：只回确实存在的 id，
             * 与逐条 `statusOf` + `nameOf` 逐字等价（都是"没登记 ⇒ 查不到"）。
             */
            override fun briefsOf(tenantIds: Collection<Long>): Map<Long, TenantBrief> =
                tenantIds.distinct()
                    .mapNotNull { id -> names[id]?.let { TenantBrief(tenantId = id, name = it, status = TenantStatus.ACTIVE) } }
                    .associateBy { it.tenantId }

            /**
             * 全部租户 = 上面登记的这两个（按 id 升序，与真实实现同口径）。
             *
             * 本上下文的测试里没有平台管理员，因此这条路径不会被走到；
             * 但**接口新增了方法就必须实现**——这也正是它该有的作用：
             * 契约变了，所有供应方都会被编译器点名。
             */
            override fun allTenants(): List<TenantBrief> =
                names.entries
                    .sortedBy { it.key }
                    .map { TenantBrief(tenantId = it.key, name = it.value, status = TenantStatus.ACTIVE) }
        }
    }

    @Autowired private lateinit var stepReporting: InMemoryOnboardingStepReportingPort

    @Autowired private lateinit var tenantEventListener: StaffingTenantEventListener

    /** 结班事件订阅方（org 发布的 `ClazzClosedEvt` 的消费方；装配缺失时这条注入会直接失败）。 */
    @Autowired private lateinit var clazzClosedListener: StaffingClazzClosedListener

    /**
     * 真实的事件编解码器（装配时已把各上下文注册的事件类型收齐）。
     *
     * 用它解码发件箱里的负载而不是去 `contains("…")` 拼字符串：断言因此落在**事件的语义**上
     * （`releasedEndDate` 的值、`clazzId`），而不是 JSON 的书写形式——日期是 ISO 串还是数组
     * 属于编解码细节，不该被业务断言钉住。
     */
    @Autowired private lateinit var outboxCodec: JacksonOutboxEventCodec

    @Autowired private lateinit var employeeCommands: EmployeeCommandHandler

    @Autowired private lateinit var linkCommands: EmployeeAccountLinkHandler

    @Autowired private lateinit var employees: EmployeeRepository

    @Autowired private lateinit var links: EmployeeAccountLinkRepository

    @Autowired private lateinit var employeeQueries: EmployeeQueryService

    @Autowired private lateinit var staffDirectory: StaffDirectoryPort

    @Autowired private lateinit var staffingValidation: StaffingValidationPort

    @Autowired private lateinit var structure: InMemoryStructureQueryPort

    /** 班级查询替身：登记班级（[InMemoryClazzQueryPort.putClazz]）、结班（[InMemoryClazzQueryPort.closeClazz]）。 */
    @Autowired private lateinit var clazzes: InMemoryClazzQueryPort

    @Autowired private lateinit var roleCatalog: InMemoryRoleCatalogPort

    @Autowired private lateinit var roleProvisioning: InMemoryTenantRoleProvisioningPort

    @Autowired private lateinit var accountProvisioning: InMemoryAccountProvisioningPort

    @Autowired private lateinit var notifications: RecordingNotificationPort

    @Autowired private lateinit var dataSource: DataSource

    private val tenantA: Long = TestTenants.STAFFING_A

    private val tenantB: Long = TestTenants.STAFFING_B

    /** 任教起始日（三个用例共用：固定时钟是 2026-09-01，任教从当天起）。 */
    private val SEPTEMBER_1: LocalDate = LocalDate.of(2026, 9, 1)

    /** 结班业务日（只进 `ClazzClosedEvt`，不写班级字段）：截断日 = 它 − 1 天 = 2026-09-30。 */
    private val OCTOBER_1: LocalDate = LocalDate.of(2026, 10, 1)

    /** A 租户的总部 id（= 租户 id + 00001）。 */
    private val headquartersA: Long = EmployeeNumbering.employeeId(tenantA, 1)

    /** A 租户的校区 id（= 租户 id + 00002）。 */
    private val campusA: Long = EmployeeNumbering.employeeId(tenantA, 2)

    /**
     * 关联里的账号 id（`p_account` 主键，平台级）。
     *
     * 本测试只把它当关联的一端：账号行由 identity 维护，这里**不需要**真的存在账号
     * （关联表按 id 引用，不建外键）。取一个不与雪花测试号段（8_000_000_000 起）重叠的固定值。
     */
    private val accountA: Long = 7_000_000_000_001L

    /** 入驻事件里的创建者账号 id（A 租户）。 */
    private val creatorAccountA: Long = 7_000_000_000_002L

    /** 入驻事件里的创建者账号 id（B 租户）。 */
    private val creatorAccountB: Long = 7_000_000_000_003L

    /** 一个从未关联过任何员工的账号 id（"账号能看到所有租户"必须被避免）。 */
    private val unknownAccount: Long = 7_000_000_000_004L

    /** 员工手机号的序号（保留号段 `1399999xxxx`，见 AGENTS.md 的测试数据纪律）。 */
    private var phoneSequence = 100

    /**
     * 一个**形状合法但库里不存在**的员工 id（租户 A 的第 42 号员工）。
     *
     * 用于"员工不存在 ⇒ 404"的路径：旧口径下这里写的是 `"no-such-employee"` 这种非数字字符串，
     * 那种形状现在由类型系统排除，因此改用"编号合法、库里没有"的值——语义相同（都是"查不到这名员工"）。
     */
    private val noSuchEmployee: Long = EmployeeNumbering.employeeId(tenantA, 42)

    /**
     * 一个**形状合法但班级端口里查不到**的班级 id（A 校区下的第 42 个下级节点）。
     *
     * 任教守卫的"班级不存在"路径用它：形状合法（不是 `"no-such-clazz"` 这种字符串，
     * 那在 `Long` 类型上根本无法表达），但班级端口不会返回它——语义就是"查不到这个班"。
     */
    private val noSuchClazz: Long = TestNodeIds.subNodeId(campusA, 42)

    @BeforeEach
    fun prepareSchema() {
        // 与生产"租户开通时按模版建分表"是同一条路径（ADR-0001）
        MySqlTestSupport.ensureTenantClones(dataSource, TestTables.STAFFING_TEMPLATES, TestTables.staffingTenantIds())
        MySqlTestSupport.ensureTenantClones(
            dataSource,
            TestTables.OUTBOX_TENANT_TEMPLATES,
            TestTables.staffingTenantIds(),
        )
        // 清场用 DELETE（TRUNCATE 是 DDL，会隐式提交并破坏测试的事务语义）
        MySqlTestSupport.deleteAll(dataSource, TestTables.staffingTenantTables())
        // 平台表按**测试租户**收窄（整表 DELETE 会删掉同库其他租户的关联行）
        MySqlTestSupport.deleteStaffingLinks(dataSource, TestTables.staffingTenantIds())
        MySqlTestSupport.deleteAll(dataSource, outboxTables())
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))

        // 员工序号计数器也要清：否则下一次运行的员工 id 从上次的号继续涨，
        // 而"管理员是 1 号员工"正是本测试要断言的事实
        MySqlTestSupport.deleteStaffingSequences(dataSource, TestTables.staffingTenantIds())

        // 步骤回报替身是进程内可变状态，用例之间必须清空
        stepReporting.reset()
        // 账号开通替身同理：它记录着"哪个手机号已有账号"，不清会让"必须代建"跨用例泄漏
        accountProvisioning.reset()
        notifications.sent.clear()
        phoneSequence = 100

        // 组织树：A 租户的总部 + 一个校区；B 租户只有总部（用于跨租户断言）
        structure.put(headquartersA, OrgNodeType.HQ, "集成测试机构 A")
        structure.put(campusA, OrgNodeType.CAMPUS, "总校", unitId = campusA)
        structure.put(EmployeeNumbering.employeeId(tenantB, 1), OrgNodeType.HQ, "集成测试机构 B")
    }

    @AfterEach
    fun assertTemplatesEmpty() {
        TenantContext.clear()
        // 漏过租户改写的写入会落进模版表，被这条断言显式抓住（ADR-0004）
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TestTables.STAFFING_TEMPLATES)
        MySqlTestSupport.deleteAll(dataSource, outboxTables())
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))
    }

    // ── 主链路：命令 → 分表 → 发件箱 ─────────────────────────────────────────

    @Test
    fun `员工建档写租户分表、事件进租户发件箱、读侧装配名称`() {
        val departmentId = TestNodeIds.subNodeId(campusA, 1)
        structure.put(departmentId, OrgNodeType.DEPARTMENT, "教务部", unitId = campusA)

        val phone = nextEmployeePhone()
        val employeeId = TenantContext.runWith(tenantA) {
            employeeCommands.handle(
                OnboardEmployeeCmd(
                    profile = profileOf("张三", phone, idCardNo = "110101199001011234"),
                    unitId = campusA,
                    departmentIds = setOf(departmentId),
                    // 刻意用非派生码：`teacher` 是任教派生的角色 code（TeachingType.TEACHER），
                    // 显式授予它会被"内置角色不可手工授予"的守卫拒绝（30013）
                    roleCodes = setOf("coach"),
                ),
            ).aggregateId.toLong()
        }

        // ① 编号：租户 id + 员工序号（第 1 名员工 ⇒ 00001）
        assertEquals(EmployeeNumbering.employeeId(tenantA, 1), employeeId)
        assertEquals(12, employeeId.toString().length)

        // ② 数据确实落在**本租户**的分表里（不是模版表、也不是别的租户）
        assertEquals(1L, MySqlTestSupport.count(dataSource, "t_employee_$tenantA"))
        assertEquals(1L, MySqlTestSupport.count(dataSource, "t_employee_department_$tenantA"))
        assertEquals(1L, MySqlTestSupport.count(dataSource, "t_employee_role_$tenantA"))
        assertEquals(0L, MySqlTestSupport.count(dataSource, "t_employee_$tenantB"), "B 租户不该有任何数据")

        // ③ 事件真的进了本租户的发件箱，且类型已登记
        val eventTypes = outboxEventTypes(tenantA)
        assertEquals(
            listOf(StaffingAutoConfiguration.EMPLOYEE_ONBOARDED_TYPE),
            eventTypes,
            "建档必须落 E1，且只落 E1：$eventTypes",
        )
        val payload = MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT payload FROM t_outbox_event_$tenantA",
        ).single()
        assertTrue(payload.contains("张三"), "负载必须是可读的 JSON：$payload")
        assertTrue(payload.contains(tenantA.toString()), "负载必须带 tenantId")

        // ④ 读侧：名称在查询时装配（不落库，随组织改名而变）
        TenantContext.runWith(tenantA) {
            val view = employeeQueries.get(employeeId)
            assertEquals("总校", view.unitName)
            assertEquals(listOf("教务部"), view.departments.map { it.name })
            assertEquals(listOf("coach"), view.explicitRoleCodes)
            assertTrue(view.derivedRoleCodes.isEmpty(), "没有任教段就没有派生角色")
            assertEquals("139****0100", view.phone, "手机号脱敏（139****0100 形状）")
            assertEquals("110***********1234", view.idCardNo, "身份证号脱敏只保留前 3 后 4")
            assertNull(view.accountId, "尚未关联账号")
            // 读侧列表：分页外壳（2026-10-05）——`items` 是这一页的行，`total` 是**筛选后**条数
            assertEquals(1, employeeQueries.page().items.size)
            assertEquals(1L, employeeQueries.page().total)
            assertEquals(1, employeeQueries.page(EmployeeListFilter(unitId = campusA)).items.size)
            assertTrue(employeeQueries.page(EmployeeListFilter(unitId = headquartersA)).items.isEmpty())
            assertEquals(
                0L,
                employeeQueries.page(EmployeeListFilter(unitId = headquartersA)).total,
                "单位过滤下推 SQL 之后，`total` 也必须跟着是 0（不能是全租户人数）",
            )
        }
    }

    @Test
    fun `单位与下属节点不合法时拒绝建档（不把非法挂载写进库）`() {
        val foreignDepartment = TestNodeIds.subNodeId(EmployeeNumbering.employeeId(tenantB, 2), 1)
        val phone = nextEmployeePhone()

        TenantContext.runWith(tenantA) {
            // 单位在组织树里不存在（形状合法：租户 id + 单位序号 00009）
            assertFailsWith<EmployeeUnitInvalidException> {
                employeeCommands.handle(
                    OnboardEmployeeCmd(profile = profileOf("张三", phone), unitId = EmployeeNumbering.employeeId(tenantA, 9)),
                )
            }
            // 单位存在但类型不是 HQ/CAMPUS（部门不能当单位）
            val departmentId = TestNodeIds.subNodeId(campusA, 1)
            structure.put(departmentId, OrgNodeType.DEPARTMENT, "教务部", unitId = campusA)
            assertFailsWith<EmployeeUnitInvalidException> {
                employeeCommands.handle(OnboardEmployeeCmd(profile = profileOf("张三", phone), unitId = departmentId))
            }
            // 班级不能当部门挂：V4 起班级不在组织树里 ⇒ `nodeType(clazzId)` 返回 null，
            // 拒绝的理由必须仍然**说得清**（靠班级端口把"它其实是班级"与"这个 id 不存在"分开），
            // 而不是笼统一句"组织树里不存在该节点"
            val clazzId = TestNodeIds.subNodeId(campusA, 2)
            clazzes.putClazz(clazzId, campusA, "一年一班")
            val clazzAsDepartment = assertFailsWith<EmployeeSubNodeInvalidException> {
                employeeCommands.handle(
                    OnboardEmployeeCmd(
                        profile = profileOf("张三", phone),
                        unitId = campusA,
                        departmentIds = setOf(clazzId),
                    ),
                )
            }
            assertTrue(
                clazzAsDepartment.message.contains("班级"),
                "传班级 id 当部门时，提示必须点明它是班级：${clazzAsDepartment.message}",
            )
            // 跨单位的挂载：别的租户的部门 id 形状完全合法，但组织树里查不到
            val missingNode = assertFailsWith<EmployeeSubNodeInvalidException> {
                employeeCommands.handle(
                    OnboardEmployeeCmd(
                        profile = profileOf("张三", phone),
                        unitId = campusA,
                        departmentIds = setOf(foreignDepartment),
                    ),
                )
            }
            assertTrue(
                missingNode.message.contains("不存在"),
                "查不到的 id 与'它其实是班级'必须是两条不同的提示：${missingNode.message}",
            )
            // 角色 code 不存在
            assertFailsWith<RoleCodeNotFoundException> {
                employeeCommands.handle(
                    OnboardEmployeeCmd(
                        profile = profileOf("张三", phone),
                        unitId = campusA,
                        roleCodes = setOf("no-such-role"),
                    ),
                )
            }
        }

        assertEquals(0L, MySqlTestSupport.count(dataSource, "t_employee_$tenantA"), "非法命令不得留下任何行")
    }

    @Test
    fun `部门挂载必须在员工所属单位下：跨校区部门被拒`() {
        val campusB = EmployeeNumbering.employeeId(tenantA, 3)
        structure.put(campusB, OrgNodeType.CAMPUS, "分校", unitId = campusB)
        val departmentOfCampusB = TestNodeIds.subNodeId(campusB, 1)
        structure.put(departmentOfCampusB, OrgNodeType.DEPARTMENT, "分校教务部", unitId = campusB)

        TenantContext.runWith(tenantA) {
            val employeeId = employeeCommands.handle(
                OnboardEmployeeCmd(profile = profileOf("张三", nextEmployeePhone()), unitId = campusA),
            ).aggregateId.toLong()

            // 组织侧校验（应用层）与聚合不变量（领域）都要挡住跨单位**部门**挂载。
            // 注意：这只约束部门——任教段可以跨校区（v3 放开，见任教相关用例）。
            assertFailsWith<EmployeeSubNodeInvalidException> {
                employeeCommands.handle(AssignEmployeeOrgCmd(employeeId, setOf(departmentOfCampusB)))
            }
        }
        assertEquals(0L, MySqlTestSupport.count(dataSource, "t_employee_department_$tenantA"))
    }

    // ── 员工序号发放：计数器缺失 / 落后 / 墓碑（2026-10-04 修缺陷的回归证据）─────────
    //
    // 三例都围绕同一个真实缺陷：计数器行 `staffing:employee:<tenantId>` 与"库里发到几号了"
    // 是两件可以脱节的事（备份恢复漏了平台表、手工造数、清理脚本删过计数器行）。
    // 脱节时旧实现从 1 重发号 ⇒ 新员工的 id 撞上既有员工 ⇒ `repository.save` 走 JPA **merge**
    // ⇒ 静默 UPDATE 覆盖那一行，并因 `orphanRemoval` **级联删掉他的子行**。
    // 真实演示租户里实测到：管理员 `admin` 行被改写、`t_employee_role` 的 `tenant-admin` 行被删除
    // ⇒ `/api/identity/me` 权限码归零、员工列表 403。
    //
    // 因此这里的断言重点不是"号是多少"，而是**既有行一个字段都没变、子行一行都没少**。

    @Test
    fun `计数器行缺失时不得从 1 重发号，既有员工行与其子行完全不受影响`() {
        val departmentId = TestNodeIds.subNodeId(campusA, 1)
        structure.put(departmentId, OrgNodeType.DEPARTMENT, "教务部", unitId = campusA)
        val firstPhone = nextEmployeePhone()

        // ① 先正常建出一名员工（第 1 号），带上子行：部门挂载 + 显式角色
        val firstId = TenantContext.runWith(tenantA) {
            employeeCommands.handle(
                OnboardEmployeeCmd(
                    profile = profileOf("张三", firstPhone, idCardNo = "110101199001011234"),
                    unitId = campusA,
                    departmentIds = setOf(departmentId),
                    roleCodes = setOf("coach"),
                ),
            ).aggregateId.toLong()
        }
        assertEquals(EmployeeNumbering.employeeId(tenantA, 1), firstId)

        // ② 制造缺陷前提：计数器行不存在（备份恢复漏了平台表、手工造数、清理脚本删过它）
        MySqlTestSupport.deleteStaffingSequences(dataSource, listOf(tenantA))
        assertEquals(0L, countEmployeeCounters(tenantA), "前置自检：计数器行必须真的没了")

        // ③ 再建一名员工：必须拿到 2 号（旧实现会再发 1 号 ⇒ 覆盖上面那名员工）
        val secondId = onboard(tenantA, campusA, "李四")
        assertEquals(
            EmployeeNumbering.employeeId(tenantA, 2),
            secondId,
            "计数器缺失时必须从「已发放过的最大序号 + 1」续发，而不是从 1 重发",
        )
        assertTrue(secondId != firstId, "新员工绝不能复用既有员工的 id")

        // ④ 既有员工行**完全未被改动**（这是本用例的核心：断言字段、而不只是行数）
        TenantContext.runWith(tenantA) {
            val first = assertNotNull(employees.findById(firstId), "既有员工必须还在（不得被覆盖）")
            assertEquals("张三", first.name, "既有员工的姓名不得被新版档的档案覆盖")
            assertEquals(firstPhone, first.phone, "既有员工的手机号不得被覆盖")
            assertEquals(campusA, first.unitId)
            assertEquals(setOf(departmentId), first.departmentIds)
            assertEquals(setOf("coach"), first.roleCodes)
            assertEquals(EmployeeStatus.ACTIVE, first.status)
        }
        // 子行也没被级联删除（旧缺陷正是 merge + orphanRemoval 把角色行删掉 ⇒ 权限码归零）
        assertEquals(
            1L,
            MySqlTestSupport.count(dataSource, "t_employee_role_$tenantA", "employee_id = $firstId"),
            "既有员工的角色行不得被级联删除（删了就是「权限码归零」那个现象）",
        )
        assertEquals(
            1L,
            MySqlTestSupport.count(dataSource, "t_employee_department_$tenantA", "employee_id = $firstId"),
            "既有员工的部门挂载不得被级联删除",
        )
        assertEquals(2L, MySqlTestSupport.count(dataSource, "t_employee_$tenantA"), "两条有效员工行")
    }

    @Test
    fun `计数器落后于实际数据时自愈抬升，不发重复号`() {
        // 建两名员工 ⇒ 计数器停在 3，库里的最大序号是 2
        val firstId = onboard(tenantA, campusA, "张三")
        val secondId = onboard(tenantA, campusA, "李四")
        assertEquals(EmployeeNumbering.employeeId(tenantA, 1), firstId)
        assertEquals(EmployeeNumbering.employeeId(tenantA, 2), secondId)
        assertEquals(listOf("3"), counterValues(tenantA), "前置自检：计数器推进到 3")

        // 制造"行在但落后"的前提（比缺失更隐蔽：计数器行看起来一切正常）
        MySqlTestSupport.execute(
            dataSource,
            "UPDATE p_seq_counter SET next_val = 1 WHERE name = 'staffing:employee:$tenantA'",
        )

        val thirdId = onboard(tenantA, campusA, "王五")
        assertEquals(
            EmployeeNumbering.employeeId(tenantA, 3),
            thirdId,
            "计数器落后时必须抬升到「已发放过的最大序号 + 1」，而不是发出已被占用的 1",
        )
        assertEquals(listOf("4"), counterValues(tenantA), "自愈后计数器必须继续推进（不是停在原地）")
        assertEquals(3L, MySqlTestSupport.count(dataSource, "t_employee_$tenantA"))
        TenantContext.runWith(tenantA) {
            // 三名员工都还在、且各自是自己那一行（没有谁被谁覆盖）
            assertEquals("张三", employees.findById(firstId)?.name)
            assertEquals("李四", employees.findById(secondId)?.name)
            assertEquals("王五", employees.findById(thirdId)?.name)
        }
    }

    @Test
    fun `墓碑（软删行）参与最大序号计算，其 id 不得被新版档复用`() {
        val tombstoneId = onboard(tenantA, campusA, "张三")

        // 1 小时内可直接彻底删除（固定时钟在建档之前，落在窗口内）
        TenantContext.runWith(tenantA) {
            employeeCommands.handle(DeleteEmployeeCmd(tombstoneId, "录错了"))
        }
        // 墓碑：JPA 读不到（@SQLRestriction），但物理主键行还在
        assertNull(
            TenantContext.runWith(tenantA) { employees.findById(tombstoneId) },
            "软删行对 JPA 不可见",
        )
        assertEquals(
            1L,
            MySqlTestSupport.count(
                dataSource,
                "t_employee_$tenantA",
                "id = $tombstoneId AND opt_deleted = $tombstoneId",
            ),
            "前置自检：墓碑行必须真的在库里",
        )

        // **最恶劣的组合**：墓碑在、计数器不在。
        // 若"最大序号"只数 JPA 可见行（或干脆从 1 起），新版档就会发出被墓碑占用的 1 号
        // ⇒ INSERT 撞主键（`t_employee` 的主键就是 id）。
        MySqlTestSupport.deleteStaffingSequences(dataSource, listOf(tenantA))

        val newId = onboard(tenantA, campusA, "李四")
        assertEquals(
            EmployeeNumbering.employeeId(tenantA, 2),
            newId,
            "墓碑必须参与「已发放过的最大序号」（它占着物理主键，复用即撞主键）",
        )
        assertTrue(newId != tombstoneId)
        // INSERT 真的成功了：一条有效行 + 一条墓碑行
        assertEquals(2L, MySqlTestSupport.count(dataSource, "t_employee_$tenantA"))
        assertEquals(
            1L,
            MySqlTestSupport.count(
                dataSource,
                "t_employee_$tenantA",
                "id = $tombstoneId AND opt_deleted = $tombstoneId",
            ),
            "墓碑不能被新版档覆盖成有效行（那等于把删除过的员工复活）",
        )
    }

    // ── 清场范围（平台表是共享的，只能按测试租户收窄）─────────────────────────

    /**
     * 清场只删**测试租户**的关联行，不动同库其他租户的关联。
     *
     * `p_employee_account_link` 是**平台表**，与手工演示/开发数据同表。曾经两个用例直接
     * `DELETE FROM p_employee_account_link`（整表），跑一轮 staffing 测试就把开发库里另一个
     * 租户的关联行删光了——现象是"演示账号能登录、却进不了任何租户"，而且**不可恢复**
     * （关联是业务行，不像发件箱那样能重放）。这条用例把清场范围钉死：
     * 造一条"别人的租户"的行 → 跑清场 → 断言它还在。把清场改回整表 DELETE 即确定性报红。
     */
    @Test
    fun `清场只删测试租户的关联行，不动同库其他租户的关联`() {
        val foreignTenant = 8888888L
        // id 现在是 bigint：旧口径的 'foreign-link-guard' 这类字符串 id 在严格模式下会被 MySQL 拒绝，
        // 因此用固定的数值 id（断言逻辑与取值无关：它只关心"这行属于哪个租户、清场后还在不在"）
        val foreignLinkId = 8_888_888_000_001L
        fun insertLink(id: Long, tenantId: Long, accountId: Long) = MySqlTestSupport.execute(
            dataSource,
            "INSERT INTO p_employee_account_link " +
                "(id, tenant_id, account_id, employee_id, status, active_flag, linked_at, " +
                "opt_created_at, opt_modified_at, opt_version) " +
                "VALUES ('$id', '$tenantId', '$accountId', '$tenantId', 'ACTIVE', 1, NOW(6), " +
                "UNIX_TIMESTAMP(NOW(6)) * 1000, UNIX_TIMESTAMP(NOW(6)) * 1000, 0)",
        )

        try {
            // 别人的行（另一个租户）+ 本模块的行（测试租户），两类都真的造出来，
            // 否则"别人的行还在"这条断言就是空转
            insertLink(foreignLinkId, foreignTenant, 8_888_888_000_002L)
            insertLink(8_888_888_000_003L, tenantA, 8_888_888_000_004L)
            assertEquals(1L, countLinks(foreignTenant), "前置自检：别人的行没造出来")
            assertEquals(1L, countLinks(tenantA), "前置自检：本模块的行没造出来")

            MySqlTestSupport.deleteStaffingLinks(dataSource, TestTables.staffingTenantIds())

            assertEquals(0L, countLinks(tenantA), "本模块测试租户的行必须被清掉")
            assertEquals(
                1L,
                countLinks(foreignTenant),
                "清场删掉了同库其他租户的关联行：$foreignTenant 的行必须活着（平台表只能按测试租户收窄）",
            )
        } finally {
            // 清掉这条扮演"别人"的行：库是共享的，用例不得留下自己的残留
            MySqlTestSupport.execute(dataSource, "DELETE FROM p_employee_account_link WHERE id = '$foreignLinkId'")
        }
    }

    // ── 唯一有效关联 ─────────────────────────────────────────────────────────

    @Test
    fun `绑定账号：按员工手机号代建账号并下发初始口令，同号重复绑定被拒`() {
        val phone = nextEmployeePhone()
        val employeeA1 = onboard(tenantA, campusA, "张三", phone = phone)
        val employeeA2 = onboard(tenantA, campusA, "李四", phone = nextEmployeePhone())

        TenantContext.runWith(tenantA) {
            val first = linkCommands.handle(LinkEmployeeAccountCmd(employeeA1))

            // ① 无账号则代建：返回新账号 id 与"已创建"标记，并把初始口令经通知通道下发
            assertTrue(first.accountCreated, "该手机号还没有账号，必须代建")
            assertEquals(phone, accountProvisioning.provisionCalls.last(), "代建用的手机号取自员工档案")
            assertEquals(1, notifications.sent.size, "新建账号必须下发初始口令")
            assertEquals(phone, notifications.sent.single().phone)
            assertTrue(first.notified, "调试通道可用时必须报告已下发")
            assertTrue(
                notifications.sent.single().params.containsKey("password"),
                "初始口令必须出现在通知参数里（否则员工拿不到密码）",
            )

            // ② 同账号（= 同手机号）在本租户已有有效关联 ⇒ 拒绝（应用层预检查给出可读原因）
            val conflict = assertFailsWith<AccountAlreadyLinkedException> {
                linkCommands.handle(LinkEmployeeAccountCmd(employeeA1))
            }
            assertTrue(conflict.message!!.contains(employeeA1.toString()), conflict.message!!)

            // ③ 注销之后可以重新关联：历史行保留成已注销
            linkCommands.handle(RevokeEmployeeAccountLinkCmd(employeeA1, "换人"))
            linkCommands.handle(LinkEmployeeAccountCmd(employeeA1))

            val all = links.findAllByAccountAndTenant(first.accountId, tenantA)
            assertEquals(2, all.size, "历史（已注销）关联必须保留成行")
            assertEquals(1, all.count { it.isActive })
            assertEquals(employeeA1, all.single { it.isActive }.employeeId)

            // 没有有效关联时解除关联是 400（不是静默成功）
            assertFailsWith<LinkNotFoundException> {
                linkCommands.handle(RevokeEmployeeAccountLinkCmd(employeeA2, null))
            }
        }
    }

    @Test
    fun `数据库唯一索引真的存在：绕过应用层直插两条有效关联会被拦住`() {
        val employeeA1 = onboard(tenantA, campusA, "张三")
        val employeeA2 = onboard(tenantA, campusA, "李四")

        val accountA = TenantContext.runWith(tenantA) {
            linkCommands.handle(LinkEmployeeAccountCmd(employeeA1)).accountId
        }

        // 直插用的关联 id：id 是 bigint，旧口径的 'dup-link' / 'history-1' 这类字符串 id 已不可用
        val duplicateLinkId = 8_100_000_000_001L
        val historyLinkId1 = 8_100_000_000_002L
        val historyLinkId2 = 8_100_000_000_003L

        // 应用层预检查在并发下靠不住（两个请求可能同时通过），唯一索引是最后的兜底。
        // 这里直接插一条"同租户同账号的有效关联"，必须被 uk_p_employee_account_link_account 拦住。
        val failure = assertFailsWith<Exception> {
            MySqlTestSupport.execute(
                dataSource,
                "INSERT INTO p_employee_account_link " +
                    "(id, tenant_id, account_id, employee_id, status, active_flag, linked_at, " +
                    "opt_created_at, opt_modified_at, opt_version) " +
                    "VALUES ('$duplicateLinkId', '$tenantA', '$accountA', '$employeeA2', 'ACTIVE', 1, NOW(6), " +
                    "UNIX_TIMESTAMP(NOW(6)) * 1000, UNIX_TIMESTAMP(NOW(6)) * 1000, 0)",
            )
        }
        assertTrue(
            failure.message!!.contains("uk_p_employee_account_link_account"),
            "必须是唯一索引报错，而不是别的约束：${failure.message}",
        )

        // 已注销行（active_flag = NULL）可以有很多条：MySQL 的唯一索引不认为两个 NULL 相等，
        // 这正是"当前唯一、历史保留"这条产品口径得以成立的原因
        MySqlTestSupport.execute(
            dataSource,
            "INSERT INTO p_employee_account_link " +
                "(id, tenant_id, account_id, employee_id, status, active_flag, linked_at, " +
                "opt_created_at, opt_modified_at, opt_version) " +
                "VALUES ('$historyLinkId1', '$tenantA', '$accountA', '$employeeA1', 'REVOKED', NULL, NOW(6), " +
                "UNIX_TIMESTAMP(NOW(6)) * 1000, UNIX_TIMESTAMP(NOW(6)) * 1000, 0)",
        )
        MySqlTestSupport.execute(
            dataSource,
            "INSERT INTO p_employee_account_link " +
                "(id, tenant_id, account_id, employee_id, status, active_flag, linked_at, " +
                "opt_created_at, opt_modified_at, opt_version) " +
                "VALUES ('$historyLinkId2', '$tenantA', '$accountA', '$employeeA1', 'REVOKED', NULL, NOW(6), " +
                "UNIX_TIMESTAMP(NOW(6)) * 1000, UNIX_TIMESTAMP(NOW(6)) * 1000, 0)",
        )
        assertEquals(
            3L,
            MySqlTestSupport.countStaffingLinks(dataSource, TestTables.staffingTenantIds()),
            "本测试租户的关联行数（整表计数会被同库其他租户的行污染）",
        )
    }

    @Test
    fun `离职会同时注销有效关联（否则离职的人还能登录）`() {
        val employeeId = onboard(tenantA, campusA, "张三")

        TenantContext.runWith(tenantA) {
            val accountId = linkCommands.handle(LinkEmployeeAccountCmd(employeeId)).accountId
            employeeCommands.handle(ResignEmployeeCmd(employeeId, "个人原因"))

            assertNull(
                links.findActiveByEmployee(tenantA, employeeId),
                "注销后不得再留下有效关联——认证链只看关联是否有效",
            )
            val revoked = links.findAllByAccountAndTenant(accountId, tenantA).single()
            assertEquals("员工注销，关联自动作废", revoked.revokedReason)
            assertFalse(revoked.isActive)
        }
    }

    @Test
    fun `注销员工不能再建立关联、也不能再授角色`() {
        val employeeId = onboard(tenantA, campusA, "张三")

        TenantContext.runWith(tenantA) {
            employeeCommands.handle(ResignEmployeeCmd(employeeId, null))
            assertFailsWith<InvariantViolationException> {
                linkCommands.handle(LinkEmployeeAccountCmd(employeeId))
            }
            // 撤的是**显式**角色（"coach"）：注销后的员工连"撤销角色"都不允许（90008），
            // 这正是本用例要测的终止态拦截。
            // 若改成撤派生码 "teacher"，这里**不会**报错——原先这句写的是"会先撞角色不可授予
            // 守卫（30013）"，2026-10-05 按实现订正：撤销侧**没有**授权侧那套
            // `validateRoleCodes`（它只在建档与 `handle(GrantEmployeeRolesCmd)` 里被调用），
            // 而派生码本就不在 `roleCodes` 里 ⇒ `Employee.revokeRoles` 走
            // "未持有的 code 直接忽略"的提前返回 ⇒ 结果是 **200 + recordedEvents: 0 的静默
            // no-op**，下面的 `assertFailsWith` 会直接失败。要撤教师角色得解除任教段。
            // 撤销侧不加校验是**刻意**的（2026-10-04 裁定：幂等 no-op 保持现状；补校验还会让
            // "只统计 ACTIVE 的 existingRoleCodes"产出撤不掉的漂移数据），
            // 口径与待办见 `docs/API.md` §六的 revoke 那一行。
            assertFailsWith<InvariantViolationException> {
                employeeCommands.handle(RevokeEmployeeRolesCmd(employeeId, setOf("coach")))
            }
            assertFailsWith<EmployeeNotFoundException> {
                employeeCommands.handle(ResignEmployeeCmd(noSuchEmployee, null))
            }
        }
    }

    // ── 入驻订阅：管理员员工 + 关联创建者账号 ────────────────────────────────

    @Test
    fun `入驻事件预置总部下的 admin 员工并关联创建者账号，重复投递幂等`() {
        // 创建者账号必须先存在：管理员员工的**手机号取自它**（v3 起员工手机号是必填项）
        val creatorPhone = nextEmployeePhone()
        accountProvisioning.registerAccount(creatorAccountA, creatorPhone)

        val event = TenantRegisteredEvt(
            tenantId = tenantA,
            name = "集成测试机构 A",
            creatorAccountId = creatorAccountA,
            registeredAt = Instant.parse("2026-09-01T00:00:00Z"),
        )

        tenantEventListener.on(event)
        tenantEventListener.on(event) // 发件箱是 at-least-once，重复投递是正常现象

        val adminId = EmployeeNumbering.employeeId(tenantA, 1)
        assertEquals(1L, MySqlTestSupport.count(dataSource, "t_employee_$tenantA"), "重复投递不得建出第二个管理员")

        TenantContext.runWith(tenantA) {
            val admin = employees.findById(adminId)
            assertNotNull(admin)
            assertEquals("admin", admin.name, "管理员默认姓名是 admin（产品口径，后续可改）")
            assertEquals(headquartersA, admin.unitId, "管理员必须挂在总部下")
            assertEquals(creatorPhone, admin.phone, "管理员手机号取自创建者账号（员工手机号是必填项）")

            val link = links.findActiveByAccountAndTenant(creatorAccountA, tenantA)
            assertNotNull(link, "管理员必须与创建者账号建立关联（手机用户与当前用户一致）")
            assertEquals(adminId, link.employeeId)
        }

        // 管理员员工的建档与关联也要进发件箱（入驻订阅与命令走同一条发件箱通道）：
        // 若不发 E1，"按 E1 重建员工清单"的投影会静默漏掉每个租户的第一名员工
        val eventTypes = outboxEventTypes(tenantA)
        assertTrue(StaffingAutoConfiguration.EMPLOYEE_ONBOARDED_TYPE in eventTypes, "必须落 E1：$eventTypes")
        assertTrue(StaffingAutoConfiguration.EMPLOYEE_ACCOUNT_LINKED_TYPE in eventTypes, "必须落 E6：$eventTypes")

        // 两个步骤都要回报（缺回报 ⇒ 租户永远卡在 ONBOARDING，而本模块的测试会全绿）
        assertEquals(
            listOf(
                tenantA to OnboardingStep.ADMIN_STAFF,
                tenantA to OnboardingStep.IDENTITY_LINK,
            ),
            stepReporting.successes.toList(),
            "入驻订阅必须回报 ADMIN_STAFF 与 IDENTITY_LINK（重复投递只回报一次：去重命中即不执行委托）",
        )
        assertTrue(stepReporting.failures.isEmpty(), "成功路径不得产生失败回报：${stepReporting.failures}")
    }

    @Test
    fun `总部尚未建立时入驻订阅响亮失败（不得把员工挂在不存在的单位上）`() {
        val tenantWithoutHeadquarters = TestTenants.STAFFING_B
        structure.put(EmployeeNumbering.employeeId(tenantWithoutHeadquarters, 1), OrgNodeType.CAMPUS, "误建的校区")
        accountProvisioning.registerAccount(creatorAccountB, nextEmployeePhone())

        assertFailsWith<InvariantViolationException> {
            tenantEventListener.on(
                TenantRegisteredEvt(
                    tenantId = tenantWithoutHeadquarters,
                    name = "B",
                    creatorAccountId = creatorAccountB,
                    registeredAt = Instant.parse("2026-09-01T00:00:00Z"),
                ),
            )
        }

        // 失败必须**回报**（且独立事务，见 OnboardingStepReportingPort 的 KDoc）：
        // 否则订阅方的事务回滚会把失败痕迹一起带走，运维只看到"某步骤一直没回报"
        assertEquals(
            listOf(
                Triple(tenantWithoutHeadquarters, OnboardingStep.ADMIN_STAFF, stepReporting.failures[0].third),
                Triple(tenantWithoutHeadquarters, OnboardingStep.IDENTITY_LINK, stepReporting.failures[0].third),
            ),
            stepReporting.failures.toList(),
            "缺总部时必须把两个步骤都回报为失败，并带上原因",
        )
        assertTrue(
            stepReporting.failures.first().third!!.contains("总部"),
            "失败原因必须可读（运维靠它定位），实际：${stepReporting.failures.first().third}",
        )
    }

    // ── 两个对外端口 ─────────────────────────────────────────────────────────

    @Test
    fun `StaffDirectoryPort：工作空间与员工身份来自有效关联，派生角色进权限链路，注销立刻失效`() {
        val phone = nextEmployeePhone()
        val employeeId = onboard(tenantA, campusA, "张三", phone = phone)
        val clazzId = TestNodeIds.subNodeId(campusA, 1)
        clazzes.putClazz(clazzId, campusA, "一年一班")

        // 尚无关联 ⇒ 没有任何可进入的工作空间（"账号能看到所有租户"是必须避免的错误）
        assertTrue(staffDirectory.findWorkspaces(unknownAccount).isEmpty())

        val accountId = TenantContext.runWith(tenantA) {
            val linked = linkCommands.handle(LinkEmployeeAccountCmd(employeeId))
            // 任教关系在关联之后建：这样能验证"派生角色进入权限链路"
            employeeCommands.handle(
                AssignTeachingCmd(employeeId, clazzId, TeachingType.HEAD_TEACHER, LocalDate.of(2026, 9, 1)),
            )
            linked.accountId
        }

        val workspaces = staffDirectory.findWorkspaces(accountId)
        assertEquals(1, workspaces.size)
        assertEquals(tenantA, workspaces.single().tenantId)
        assertEquals("集成测试机构 A", workspaces.single().tenantName)
        assertEquals(employeeId, workspaces.single().employeeId)
        assertEquals("张三", workspaces.single().employeeName)
        assertEquals("总校", workspaces.single().unitName)

        // 每请求鉴权用的员工关系：**含派生角色**（identity 据此展开权限码）
        val employee = staffDirectory.employeeOf(accountId, tenantA)
        assertEquals(employeeId, employee?.employeeId)
        assertEquals("张三", employee?.displayName)
        assertEquals(campusA, employee?.unitId)
        assertEquals(
            setOf("teacher-head"),
            employee?.roleCodes,
            "任教派生的角色必须进 roleCodes——否则班主任登录后零权限（需求 6 落空）",
        )

        // 别的租户下没有员工关系 ⇒ null（调用方据此拒绝进入）
        assertNull(staffDirectory.employeeOf(accountId, tenantB))

        // 注销后**立刻**失效：关联被作废、员工也转为注销态，两道判定都拦住
        TenantContext.runWith(tenantA) {
            employeeCommands.handle(ResignEmployeeCmd(employeeId, null))
        }
        assertNull(
            staffDirectory.employeeOf(accountId, tenantA),
            "注销员工必须立刻进不了租户——这是认证模型切换的核心诉求（旧模型要等令牌过期）",
        )
        assertTrue(staffDirectory.findWorkspaces(accountId).isEmpty())
    }

    @Test
    fun `StaffDirectoryPort：角色授予计数只算显式授予（派生角色不阻塞角色退役判定）`() {
        // "coach" 是**显式授予**的角色（非派生码）：派生码 `teacher` 会被可授予性守卫拒绝，
        // 而本用例要测的正是"显式授予的计数"
        val employeeId = onboard(tenantA, campusA, "张三", roles = setOf("coach"))
        val clazzId = TestNodeIds.subNodeId(campusA, 1)
        clazzes.putClazz(clazzId, campusA, "一年一班")

        TenantContext.runWith(tenantA) {
            assertEquals(1L, staffDirectory.countActiveGrants("coach"))
            assertTrue(staffDirectory.hasActiveGrants(setOf("coach")))
            assertFalse(staffDirectory.hasActiveGrants(setOf("no-such-role")))
            assertFalse(staffDirectory.hasActiveGrants(emptySet()), "空入参不该被当成'有授予'")

            // 任教派生的角色**不**计入（这是与 employeeOf 的刻意不对称）：
            // 三类教师角色是 builtin，本来就不可退役，算进来只会无谓地阻塞别的角色判定
            employeeCommands.handle(
                AssignTeachingCmd(employeeId, clazzId, TeachingType.HEAD_TEACHER, LocalDate.of(2026, 9, 1)),
            )
            assertEquals(0L, staffDirectory.countActiveGrants("teacher-head"))

            // 注销员工的角色是历史事实，不该继续让角色退役被挡住
            employeeCommands.handle(ResignEmployeeCmd(employeeId, null))
            assertEquals(0L, staffDirectory.countActiveGrants("coach"))
            assertFalse(staffDirectory.hasActiveGrants(setOf("coach")))
        }
    }

    @Test
    fun `StaffingValidationPort：教师在职校验与任教差量（含懒开通教师角色）`() {
        val teacher = onboard(tenantA, campusA, "张三")
        val resigned = onboard(tenantA, campusA, "李四")
        val clazzId = TestNodeIds.subNodeId(campusA, 1)
        clazzes.putClazz(clazzId, campusA, "一年一班")

        TenantContext.runWith(tenantA) {
            employeeCommands.handle(ResignEmployeeCmd(resigned, null))

            // 不合法清单：不存在的 id + 已注销的 id（一次性回报，而不是逐个抛异常）
            assertEquals(
                listOf(noSuchEmployee, resigned).sorted(),
                staffingValidation.validateTeachers(listOf(noSuchEmployee, resigned, teacher)).sorted(),
            )
            assertTrue(staffingValidation.validateTeachers(listOf(teacher)).isEmpty())

            // 开班：班主任 + 任课教师（同一事务内）
            staffingValidation.assignTeaching(
                clazzId = clazzId,
                campusId = campusA,
                spec = ClazzTeachingSpec(headTeacherId = teacher, teacherIds = listOf(teacher)),
                fromDate = LocalDate.of(2026, 9, 1),
            )
            // 懒开通：三类教师角色必须在**首次分配任教**时建出来（存量租户不会重新入驻），
            // 否则派生的 roleCode 在目录里查不到 ⇒ 教师静默零权限
            assertTrue(tenantA in roleProvisioning.teacherRoleCalls, "首次分配任教必须懒开通教师角色")

            assertEquals(
                setOf(TeachingType.HEAD_TEACHER, TeachingType.TEACHER),
                employees.findById(teacher)!!.teachings.filter { it.isOpen }.map { it.type }.toSet(),
            )
            assertEquals(2L, MySqlTestSupport.count(dataSource, "t_employee_teaching_$tenantA"))

            // 差量：只传班主任（任课名单为 null = 本次不动）⇒ 任课段保留
            staffingValidation.assignTeaching(
                clazzId = clazzId,
                campusId = campusA,
                spec = ClazzTeachingSpec(headTeacherId = teacher),
                fromDate = LocalDate.of(2026, 9, 1),
            )
            assertEquals(
                setOf(TeachingType.HEAD_TEACHER, TeachingType.TEACHER),
                employees.findById(teacher)!!.teachings.filter { it.isOpen }.map { it.type }.toSet(),
                "null = 本次不动该类，不得把它当成空清单（旧签名正是这么做的）",
            )

            // 差量：任课名单传空 ⇒ 解除任课，班主任保留
            staffingValidation.assignTeaching(
                clazzId = clazzId,
                campusId = campusA,
                spec = ClazzTeachingSpec(teacherIds = emptyList()),
                fromDate = LocalDate.of(2026, 9, 1),
            )
            assertEquals(
                setOf(TeachingType.HEAD_TEACHER),
                employees.findById(teacher)!!.teachings.filter { it.isOpen }.map { it.type }.toSet(),
                "空清单 = 清空该类",
            )
        }
    }

    @Test
    fun `跨校区任教合法（v3 放开的约束）`() {
        val teacher = onboard(tenantA, campusA, "张三")
        val campusB = EmployeeNumbering.employeeId(tenantA, 3)
        structure.put(campusB, OrgNodeType.CAMPUS, "分校", unitId = campusB)
        val clazzOfCampusB = TestNodeIds.subNodeId(campusB, 1)
        clazzes.putClazz(clazzOfCampusB, campusB, "分校一年一班")

        TenantContext.runWith(tenantA) {
            // v2 会在这里抛"跨单位任教不被支持"（那时班级是"挂载"，受单位约束）；
            // v3 明确允许：总部老师去校区带班是真实业务
            employeeCommands.handle(
                AssignTeachingCmd(teacher, clazzOfCampusB, TeachingType.LIFE_TEACHER, LocalDate.of(2026, 9, 1)),
            )
            val view = employeeQueries.get(teacher)
            assertEquals(campusB, view.teachings.single().campusId, "读侧要能回答'在哪个校区带班'")
            assertEquals("分校", view.teachings.single().campusName)
        }
    }

    @Test
    fun `分配任教写任教段表，同班同类型不可重复，派生角色不落库`() {
        val teacher = onboard(tenantA, campusA, "张三")
        val clazzId = TestNodeIds.subNodeId(campusA, 1)
        clazzes.putClazz(clazzId, campusA, "一年一班")

        TenantContext.runWith(tenantA) {
            employeeCommands.handle(
                AssignTeachingCmd(teacher, clazzId, TeachingType.HEAD_TEACHER, LocalDate.of(2026, 9, 1)),
            )
            assertEquals(1L, MySqlTestSupport.count(dataSource, "t_employee_teaching_$tenantA"))

            // 同班同类型已有开放段 ⇒ 拒绝（拿的是过期视图，静默通过会让"谁加的"不可考）
            assertFailsWith<TeachingAssignmentConflictException> {
                employeeCommands.handle(
                    AssignTeachingCmd(teacher, clazzId, TeachingType.HEAD_TEACHER, LocalDate.of(2026, 9, 1)),
                )
            }

            // 不同类型可以并存：一个人可以在同一个班既当班主任又当任课老师
            employeeCommands.handle(
                AssignTeachingCmd(teacher, clazzId, TeachingType.TEACHER, LocalDate.of(2026, 9, 1)),
            )
            assertEquals(2L, MySqlTestSupport.count(dataSource, "t_employee_teaching_$tenantA"))

            // 派生角色**不落库**：`t_employee_role` 里没有它们（任教关系是唯一事实来源）
            assertEquals(0L, MySqlTestSupport.count(dataSource, "t_employee_role_$tenantA"))

            // 但读侧看得到（`effectiveRoleCodes` = 显式 ∪ 派生）
            val view = employeeQueries.get(teacher)
            assertEquals(
                listOf("teacher", "teacher-head"),
                view.derivedRoleCodes.sorted(),
                "两个开放任教段各自派生一个角色；TEACHER 段派生出的正是 teacher 这个 code",
            )
            assertTrue(view.explicitRoleCodes.isEmpty())
            assertEquals(2, view.teachings.size)
            assertEquals(
                "班主任老师",
                view.teachings.first { it.type == TeachingType.HEAD_TEACHER }.typeName,
            )
        }
    }

    @Test
    fun `任教班级守卫：不存在的班级与已结班的班级都拒绝，且不写任何任教段`() {
        val teacher = onboard(tenantA, campusA, "张三")
        val clazzId = TestNodeIds.subNodeId(campusA, 1)
        // 升级制班级：展示名是供应方合成的"年级·班级名"（读侧要取它，不是原始名）
        clazzes.putClazz(clazzId, campusA, name = "一年一班", displayName = "一年级·一年一班")

        TenantContext.runWith(tenantA) {
            // ① 班级端口里没有这个 id ⇒ 拒绝（V4 起"这是不是班级"只由班级端口回答；
            //    旧实现问的是组织树的 `nodeType`，对班级恒为 null）
            val missing = assertFailsWith<EmployeeSubNodeInvalidException> {
                employeeCommands.handle(
                    AssignTeachingCmd(teacher, noSuchClazz, TeachingType.HEAD_TEACHER, LocalDate.of(2026, 9, 1)),
                )
            }
            assertTrue(missing.message.contains("不存在"), missing.message)

            // ② 已结班的班级不得再绑人（R3/C4）——判定只看 `status`，不用日期推断
            clazzes.closeClazz(clazzId)
            val closed = assertFailsWith<EmployeeSubNodeInvalidException> {
                employeeCommands.handle(
                    AssignTeachingCmd(teacher, clazzId, TeachingType.HEAD_TEACHER, LocalDate.of(2026, 9, 1)),
                )
            }
            assertTrue(closed.message.contains("结班"), closed.message)

            // 两条拒绝都不得留下任教段
            assertEquals(0L, MySqlTestSupport.count(dataSource, "t_employee_teaching_$tenantA"))

            // ③ 重开（结班可逆，org 侧显式命令）后可以正常分配；读侧出参的班级名是**展示名**
            clazzes.putClazz(clazzId, campusA, name = "一年一班", displayName = "一年级·一年一班")
            employeeCommands.handle(
                AssignTeachingCmd(teacher, clazzId, TeachingType.HEAD_TEACHER, LocalDate.of(2026, 9, 1)),
            )
            val teaching = employeeQueries.get(teacher).teachings.single()
            assertEquals("一年级·一年一班", teaching.clazzName, "读侧必须取 ClazzBrief.displayName")
            assertEquals(campusA, teaching.campusId, "校区来自班级快照（ClazzBrief.campusId）")
            assertEquals("总校", teaching.campusName, "校区名仍由组织端口回答")
        }
    }

    // ── 懒开通教师角色（C11 命令路径）与结班事件订阅（2026-10-04 接线）─────────

    /**
     * 回归守卫（缺陷 2）：**HTTP 可达的那条任教路径**（C11 `AssignTeachingCmd`）此前
     * 没有懒开通教师角色——唯一的调用点在 `StaffingValidationAdapter`（C13），
     * 而那个端口在 org 的生产代码里没有消费方。
     *
     * 后果链：任教段建好了、读侧也把派生码 `teacher-head` 并进了 `roleCodes`，
     * 但 `t_role_<tenant>` 里没有对应角色行 ⇒ 权限解析得到**空集** ⇒ 教师登录后零权限。
     */
    @Test
    fun `分配任教（C11 命令路径）同事务懒开通三类教师角色`() {
        val teacher = onboard(tenantA, campusA, "张三")
        val clazzId = TestNodeIds.subNodeId(campusA, 1)
        clazzes.putClazz(clazzId, campusA, "一年一班")

        // 替身是**单例 Bean**（跨用例共享），因此这里记录基线再比较增量，
        // 而不是断言"一条都没有"（本模块另有一条用例走 C13 路径，也会调开通端口）
        val before = roleProvisioning.teacherRoleCalls.size

        TenantContext.runWith(tenantA) {
            // 被守卫拒绝的请求**不得**顺手开通角色：角色开通是写路径的一部分，不是校验的一部分
            assertFailsWith<EmployeeSubNodeInvalidException> {
                employeeCommands.handle(
                    AssignTeachingCmd(teacher, noSuchClazz, TeachingType.HEAD_TEACHER, SEPTEMBER_1),
                )
            }
            assertEquals(
                before,
                roleProvisioning.teacherRoleCalls.size,
                "班级守卫拒掉的请求不该跨上下文去建角色：${roleProvisioning.teacherRoleCalls}",
            )

            employeeCommands.handle(
                AssignTeachingCmd(teacher, clazzId, TeachingType.HEAD_TEACHER, SEPTEMBER_1),
            )
            assertEquals(
                listOf(tenantA),
                roleProvisioning.teacherRoleCalls.drop(before),
                "分配任教必须在**同一个事务**里懒开通三类教师角色（否则派生码在角色目录里查不到 ⇒ 静默零权限）",
            )

            // 幂等：每次分配任教都会走到开通端口（"有任教段必有角色"是强一致诉求，
            // 不做"是否已开通"的本地缓存或本地标记），幂等由供应方的契约保证（已存在即返回）
            employeeCommands.handle(
                AssignTeachingCmd(teacher, clazzId, TeachingType.TEACHER, SEPTEMBER_1),
            )
            assertEquals(listOf(tenantA, tenantA), roleProvisioning.teacherRoleCalls.drop(before))
        }
    }

    /**
     * 缺陷 1 的核心用例：**班级结班 → 截断该班全部开放任教段**（跨上下文事件的消费方）。
     *
     * 四条断言对应四条验收口径：全部开放段被截断到 `closedDate − 1`；非开放段（已有结束日期的）
     * 不被改动；其他班级不受影响；逐段发 E9。
     */
    @Test
    fun `结班事件截断该班全部开放任教段到结班前一天，其他班级与非开放段不受影响，并逐段发 E9`() {
        val headTeacher = onboard(tenantA, campusA, "张三")
        val lifeTeacher = onboard(tenantA, campusA, "李四")
        val clazzId = TestNodeIds.subNodeId(campusA, 1)
        val otherClazzId = TestNodeIds.subNodeId(campusA, 2)
        clazzes.putClazz(clazzId, campusA, "一年一班")
        clazzes.putClazz(otherClazzId, campusA, "一年二班")

        // 已结束的历史段（李四带过一段班主任）——结班**不得**改它（历史事实）
        val historicalEnd = LocalDate.of(2026, 9, 15)

        TenantContext.runWith(tenantA) {
            // 张三：目标班两段（班主任 + 任课）+ 另一个班一段
            employeeCommands.handle(AssignTeachingCmd(headTeacher, clazzId, TeachingType.HEAD_TEACHER, SEPTEMBER_1))
            employeeCommands.handle(AssignTeachingCmd(headTeacher, clazzId, TeachingType.TEACHER, SEPTEMBER_1))
            employeeCommands.handle(AssignTeachingCmd(headTeacher, otherClazzId, TeachingType.HEAD_TEACHER, SEPTEMBER_1))
            // 李四：目标班一段开放（生活老师）+ 一段已结束（班主任，显式截止日走截断路径）
            employeeCommands.handle(AssignTeachingCmd(lifeTeacher, clazzId, TeachingType.LIFE_TEACHER, SEPTEMBER_1))
            employeeCommands.handle(AssignTeachingCmd(lifeTeacher, clazzId, TeachingType.HEAD_TEACHER, SEPTEMBER_1))
            employeeCommands.handle(ReleaseTeachingCmd(lifeTeacher, clazzId, TeachingType.HEAD_TEACHER, historicalEnd))
        }

        clazzClosedListener.on(
            ClazzClosedEvt(
                clazzId = clazzId,
                tenantId = tenantA,
                campusId = campusA,
                closedDate = OCTOBER_1,
                reason = "冒烟：结班",
            ),
        )

        // ① 目标班的**全部**开放段被截断到 `closedDate − 1`（截断而不是删除：历史行仍在）
        assertEquals(
            listOf("2026-09-30", "2026-09-30"),
            teachingEndDates(tenantA, headTeacher, clazzId),
            "张三在该班的两段（班主任 + 任课）必须都被截断——用一次批量调用表达，避免漏掉某个类型",
        )
        // ② 非开放段（已有结束日期的）**不被改动**；只有开放段被截断
        assertEquals(
            listOf("2026-09-15", "2026-09-30"),
            teachingEndDates(tenantA, lifeTeacher, clazzId),
            "李四已结束的那段必须保持 2026-09-15（历史事实），只有开放段被截断",
        )
        // ③ 其他班级的任教段不受影响
        assertEquals(
            listOf("OPEN"),
            teachingEndDates(tenantA, headTeacher, otherClazzId),
            "结班只影响**这个班**：其他班级的任教段必须仍是开放段",
        )
        assertEquals(5L, countTeachings(tenantA, "1 = 1"), "截断不是删除：行数不变")

        TenantContext.runWith(tenantA) {
            assertEquals(
                setOf("teacher-head"),
                employees.findById(headTeacher)!!.derivedRoleCodes(),
                "派生角色随开放段消失：只剩另一个班那段派生的 teacher-head",
            )
            assertTrue(
                employees.findById(lifeTeacher)!!.derivedRoleCodes().isEmpty(),
                "两个班内段都结束后，该员工不再派生任何教师角色（结班后不再持有班主任权限）",
            )
        }

        // ④ 逐段发 E9（下游按事件维护班级名单这类投影，只改状态不发事件会让投影漂移）。
        //    注意：Setup 里那次显式解除（李四的历史段）也发了一条 E9，因此这里断言的是
        //    **结班这条事件带来的增量**，而不是表里的总数。
        val released = tenantEvents(tenantA, StaffingAutoConfiguration.TEACHING_RELEASED_TYPE)
            .map { outboxCodec.decode(StaffingAutoConfiguration.TEACHING_RELEASED_TYPE, it) }
            .map { it as TeachingReleasedEvt }
            .filter { it.clazzId == clazzId && it.releasedEndDate == OCTOBER_1.minusDays(1) }

        assertEquals(
            3,
            released.size,
            "三段被结班截断 ⇒ 三条 E9（张三 2 + 李四 1；李四已结束的那段不产生事件）。" +
                "全部 E9：${tenantEvents(tenantA, StaffingAutoConfiguration.TEACHING_RELEASED_TYPE)}",
        )
        assertTrue(
            released.none { it.physicallyRemoved },
            "结班截断是**截断**（保留历史行），不是当日解除那种物理移除：${released.map { it.physicallyRemoved }}",
        )
        assertEquals(
            1L,
            countEvents(tenantA, StaffingAutoConfiguration.TEACHING_RELEASED_TYPE) - released.size,
            "Setup 里那次显式解除只该留下 1 条 E9（用于自检上面那三条确实来自结班）",
        )
    }

    /**
     * 幂等（两层，都要证明）：
     * ① 去重行 `(eventId, consumer)` —— 发件箱 at-least-once，重复投递是常态；
     * ② **业务幂等** —— 只截断开放段，因此哪怕换一个 eventId 重放（去重行被清理/人工重放），
     *    也不会产生第二次截断或额外事件。
     */
    @Test
    fun `结班事件重复投递幂等：去重行与业务幂等两层都不得产生第二次截断`() {
        val teacher = onboard(tenantA, campusA, "张三")
        val clazzId = TestNodeIds.subNodeId(campusA, 1)
        clazzes.putClazz(clazzId, campusA, "一年一班")
        TenantContext.runWith(tenantA) {
            employeeCommands.handle(AssignTeachingCmd(teacher, clazzId, TeachingType.HEAD_TEACHER, SEPTEMBER_1))
        }

        fun closedEvent() = ClazzClosedEvt(
            clazzId = clazzId,
            tenantId = tenantA,
            campusId = campusA,
            closedDate = OCTOBER_1,
            reason = "冒烟：结班",
        )

        // 同一个事件实例（= 同一个 eventId）——发件箱重试投递的正是这一条
        val event = closedEvent()
        clazzClosedListener.on(event)

        assertEquals(
            listOf(StaffingClazzClosedListener.CONSUMER_NAME),
            MySqlTestSupport.queryStrings(dataSource, "SELECT consumer FROM t_consumed_event_$tenantA"),
            "去重行必须落在**本租户**的分表里，且消费方名是稳定键（改名等于放弃历史去重记录）",
        )
        assertEquals(listOf("2026-09-30"), teachingEndDates(tenantA, teacher, clazzId))
        assertEquals(1L, countEvents(tenantA, StaffingAutoConfiguration.TEACHING_RELEASED_TYPE))

        // ① 同一事件（**同一 eventId**）再投递一次：去重行命中，业务整段跳过
        clazzClosedListener.on(event)
        assertEquals(
            1L,
            MySqlTestSupport.count(dataSource, "t_consumed_event_$tenantA"),
            "同一 eventId 重复投递必须被去重表吞掉（不得再写第二行去重记录）",
        )
        assertEquals(1L, countEvents(tenantA, StaffingAutoConfiguration.TEACHING_RELEASED_TYPE))

        // ② 清掉去重行 + 换一个 eventId（= 去重行被清理 / 事件被人工重放）：
        //    业务幂等兜底——聚合只截断**开放段**，此时该班已无开放段 ⇒ 0 次写入、0 个新事件
        MySqlTestSupport.execute(dataSource, "DELETE FROM t_consumed_event_$tenantA")
        clazzClosedListener.on(closedEvent())
        assertEquals(
            listOf("2026-09-30"),
            teachingEndDates(tenantA, teacher, clazzId),
            "第二次投递不得再改一次截止日（幂等不是'结果恰好相同'，而是根本没有可截断的开放段）",
        )
        assertEquals(
            1L,
            countEvents(tenantA, StaffingAutoConfiguration.TEACHING_RELEASED_TYPE),
            "重复投递不得产生额外的 E9（下游会照它重放解除动作）",
        )
        assertEquals(
            1L,
            MySqlTestSupport.count(dataSource, "t_consumed_event_$tenantA"),
            "重放也要重新落去重行",
        )
    }

    /**
     * 事件到达时该班已无开放段 ⇒ **空操作**，不是错误。
     *
     * 三种来路都会走到这里：重复投递、管理员已手工逐个解除过任教、员工已注销/删除
     * （他们的段已被各自的级联截断）。抛异常只会让发件箱无谓重试到死信。
     */
    @Test
    fun `事件到达时该班已无开放段：空操作（不写库、不发事件、不抛异常）`() {
        val clazzId = TestNodeIds.subNodeId(campusA, 1)
        clazzes.putClazz(clazzId, campusA, "一年一班")

        clazzClosedListener.on(
            ClazzClosedEvt(
                clazzId = clazzId,
                tenantId = tenantA,
                campusId = campusA,
                closedDate = OCTOBER_1,
                reason = "冒烟：空班结班",
            ),
        )

        assertEquals(0L, countTeachings(tenantA, "1 = 1"))
        assertEquals(0L, MySqlTestSupport.count(dataSource, "t_outbox_event_$tenantA"), "空操作不得发事件")
        assertEquals(
            1L,
            MySqlTestSupport.count(dataSource, "t_consumed_event_$tenantA"),
            "空操作也要落去重行：否则每次重试都会白扫一遍全租户的任教段",
        )
    }

    @Test
    fun `三类教师角色不可手工授予（需求 6：只能通过加入班级获得）`() {
        val employeeId = onboard(tenantA, campusA, "张三")

        TenantContext.runWith(tenantA) {
            val exception = assertFailsWith<RoleNotAssignableException> {
                employeeCommands.handle(
                    com.kmpc.staffing.application.command.GrantEmployeeRolesCmd(
                        employeeId,
                        setOf("teacher-head"),
                    ),
                )
            }
            assertTrue(exception.message!!.contains("teacher-head"), exception.message!!)
            assertTrue(employees.findById(employeeId)!!.roleCodes.isEmpty(), "被拒的授权不得写进库")
        }
    }

    @Test
    fun `角色目录替身可新增角色：授角色前必须存在`() {
        roleCatalog.register("new-role")
        TenantContext.runWith(tenantA) {
            val employeeId = employeeCommands.handle(
                OnboardEmployeeCmd(
                    profile = profileOf("张三", nextEmployeePhone()),
                    unitId = campusA,
                    roleCodes = setOf("new-role"),
                ),
            ).aggregateId.toLong()
            assertEquals(setOf("new-role"), employees.findById(employeeId)!!.roleCodes)
        }
    }

    // ── 删除：1 小时窗口 + 软删 + 级联 ───────────────────────────────────────

    @Test
    fun `建档 1 小时内可直接彻底删除，删除后查不到但原生 SQL 仍可审计`() {
        val employeeId = onboard(tenantA, campusA, "张三")
        val accountId = TenantContext.runWith(tenantA) {
            linkCommands.handle(LinkEmployeeAccountCmd(employeeId)).accountId
        }
        val clazzId = TestNodeIds.subNodeId(campusA, 1)
        clazzes.putClazz(clazzId, campusA, "一年一班")

        TenantContext.runWith(tenantA) {
            employeeCommands.handle(
                AssignTeachingCmd(employeeId, clazzId, TeachingType.HEAD_TEACHER, LocalDate.of(2026, 9, 1)),
            )
            // 测试的固定时钟是 2026-09-01，而 `opt_created_at` 是**真实系统时间**（晚于它），
            // 因此 now < recordedAt ⇒ 落在 1 小时窗口内（这正是本用例要验证的路径）
            employeeCommands.handle(DeleteEmployeeCmd(employeeId, "录错了"))
        }

        // ① JPA 读不到（`@SQLRestriction("opt_deleted = 0")` 真的生效）
        TenantContext.runWith(tenantA) {
            assertNull(employees.findById(employeeId), "彻底删除后不得再被查到")
            assertFailsWith<EmployeeNotFoundException> { employeeQueries.get(employeeId) }
            assertTrue(employeeQueries.page().items.isEmpty(), "列表里也不得出现")
            assertEquals(0L, employeeQueries.page().total, "软删行既不进 items，也不进 total")
        }

        // ② 原生 SQL 仍看得到（审计与修复脚本要能读历史行），且标记值是**该行自己的 id**
        assertEquals(
            1L,
            MySqlTestSupport.count(dataSource, "t_employee_$tenantA", "id = $employeeId AND opt_deleted = $employeeId"),
            "软删标记必须是该行自己的 id（不是 1）——唯一键靠它表达'一条有效 + 任意多条历史'",
        )

        // ③ 级联：开放任教段被截断、有效关联被作废
        assertEquals(
            0L,
            MySqlTestSupport.count(
                dataSource,
                "t_employee_teaching_$tenantA",
                "employee_id = $employeeId AND end_date IS NULL",
            ),
            "删除必须截断开放任教段（否则班级名单里会出现已删除的人）",
        )
        assertNull(
            links.findActiveByEmployee(tenantA, employeeId),
            "删除必须作废有效关联（否则该账号再也绑不到新员工：撞唯一索引）",
        )
        assertEquals(1, links.findAllByAccountAndTenant(accountId, tenantA).size)

        // ④ 事件：E10 真的落库
        assertTrue(
            StaffingAutoConfiguration.EMPLOYEE_DELETED_TYPE in outboxEventTypes(tenantA),
            "彻底删除必须落 E10",
        )
    }

    @Test
    fun `建档超过 1 小时且未注销时拒绝彻底删除`() {
        val employeeId = onboard(tenantA, campusA, "张三")

        // 把建档落库时刻改到**固定时钟**的 2 小时前（2026-08-31T22:00Z）：
        // `opt_created_at` 是技术列，业务代码改不到，因此只能在测试里直接改库。
        // 回拨基准必须是 `itClock` 的固定时刻，而不是真实系统时间——
        // 处理器的窗口判定拿的是固定时钟的"现在"，从真实现在回拨 2 小时
        // 仍然是固定时钟的**未来**（now < recordedAt ⇒ 判为窗口内），用例会假通过（实测踩过）。
        val fixedNowMinus2h = Instant.parse("2026-09-01T00:00:00Z").minusSeconds(7200).toEpochMilli()
        MySqlTestSupport.execute(
            dataSource,
            "UPDATE t_employee_$tenantA SET opt_created_at = $fixedNowMinus2h WHERE id = $employeeId",
        )

        TenantContext.runWith(tenantA) {
            assertFailsWith<EmployeeDeleteWindowExpiredException> {
                employeeCommands.handle(DeleteEmployeeCmd(employeeId, null))
            }
            // 先注销再删除是允许的（需求 2 的后半句）
            employeeCommands.handle(ResignEmployeeCmd(employeeId, "超窗了"))
            employeeCommands.handle(DeleteEmployeeCmd(employeeId, null))
            assertNull(employees.findById(employeeId))
        }
    }

    // ── 辅助 ────────────────────────────────────────────────────────────────

    /** 下一个员工手机号（保留号段 `1399999xxxx`，见 AGENTS.md 的测试数据纪律）。 */
    private fun nextEmployeePhone(): String = "1399999${(phoneSequence++).toString().padStart(4, '0')}"

    /** 构造档案（测试里最常用的形态：姓名 + 手机号，入职时间取固定时钟）。 */
    private fun profileOf(
        name: String,
        phone: String,
        idCardNo: String? = null,
        address: String? = null,
    ): EmployeeProfile = EmployeeProfile(
        name = name,
        phone = phone,
        idCardNo = idCardNo,
        address = address,
        onboardedAt = Instant.parse("2026-09-01T00:00:00Z"),
    )

    /** 建档并返回**员工 id**（回执里的 `aggregateId` 是字符串，这里按类型归一转成 `Long`）。 */
    private fun onboard(
        tenantId: Long,
        unitId: Long,
        name: String,
        phone: String = nextEmployeePhone(),
        roles: Set<String> = emptySet(),
    ): Long = TenantContext.runWith(tenantId) {
        employeeCommands.handle(
            OnboardEmployeeCmd(profile = profileOf(name, phone), unitId = unitId, roleCodes = roles),
        ).aggregateId.toLong()
    }

    /** 某租户的关联行数（按租户收窄：整表计数会被同库其他租户的行污染）。 */
    private fun countLinks(tenantId: Long): Long =
        MySqlTestSupport.countStaffingLinks(dataSource, listOf(tenantId))

    /** 某租户的**员工序号计数器**行数（`p_seq_counter` 里 `staffing:employee:<tenantId>` 的行数）。 */
    private fun countEmployeeCounters(tenantId: Long): Long =
        MySqlTestSupport.count(dataSource, "p_seq_counter", "name = 'staffing:employee:$tenantId'")

    /**
     * 某租户员工序号计数器的 `next_val`（不存在时返回空列表，让断言自己说清楚）。
     *
     * 断言它的推进（"发到几号了"）而不是只断言发出的 id：自愈若不推进计数器，
     * 下一次建档又会落后，缺陷只是被推迟了一次请求。
     */
    private fun counterValues(tenantId: Long): List<String> =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT next_val FROM p_seq_counter WHERE name = 'staffing:employee:$tenantId'",
        )

    /** 某租户 `t_employee_teaching` 里满足条件的任教段行数。 */
    private fun countTeachings(tenantId: Long, where: String): Long =
        MySqlTestSupport.count(dataSource, "t_employee_teaching_$tenantId", where)

    /**
     * 某员工在某班的任教段截止日（按类型升序；开放段读成 `"OPEN"`）。
     *
     * 用哨兵串而不是 `null`：`queryStrings` 只回字符串，而"开放段"与"截止日恰好是空值"
     * 在断言里必须能一眼区分（`assertEquals(listOf("OPEN"), …)` 的自解释性也更好）。
     */
    private fun teachingEndDates(tenantId: Long, employeeId: Long, clazzId: Long): List<String> =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT IFNULL(DATE_FORMAT(end_date, '%Y-%m-%d'), 'OPEN') FROM t_employee_teaching_$tenantId " +
                "WHERE employee_id = $employeeId AND clazz_id = $clazzId ORDER BY teaching_type",
        )

    /** 某租户发件箱里某类型事件的条数。 */
    private fun countEvents(tenantId: Long, eventType: String): Long =
        MySqlTestSupport.count(dataSource, "t_outbox_event_$tenantId", "event_type = '$eventType'")

    /** 某租户发件箱里某类型事件的负载（原生 SQL 读，解码交给真实的编解码器）。 */
    private fun tenantEvents(tenantId: Long, eventType: String): List<String> =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT payload FROM t_outbox_event_$tenantId WHERE event_type = '$eventType'",
        )

    private fun outboxTables(): List<String> = TestTables.OUTBOX_TENANT_TEMPLATES.flatMap { template ->
        TestTables.staffingTenantIds().map { "${template}_$it" }
    }

    private fun outboxEventTypes(tenantId: Long): List<String> =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT DISTINCT event_type FROM t_outbox_event_$tenantId",
        )
}
