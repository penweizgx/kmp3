package com.kmpc.staffing.it

import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.port.StructureQueryPort
import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.contracts.vo.ClazzBrief
import com.kmpc.contracts.vo.ClazzStatus
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.OrgNodeBrief
import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.contracts.vo.TeachingType
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.contracts.port.TenantBrief
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import com.kmpc.platform.testing.TestTenants
import com.kmpc.staffing.application.command.AssignTeachingCmd
import com.kmpc.staffing.application.command.EmployeeAccountLinkHandler
import com.kmpc.staffing.application.command.EmployeeCommandHandler
import com.kmpc.staffing.application.command.LinkEmployeeAccountCmd
import com.kmpc.staffing.application.command.OnboardEmployeeCmd
import com.kmpc.staffing.application.query.EmployeePageRequest
import com.kmpc.staffing.application.query.EmployeeQueryService
import com.kmpc.staffing.application.query.NodeRef
import com.kmpc.staffing.domain.employee.EmployeeListFilter
import com.kmpc.staffing.domain.employee.EmployeeListKeyword
import com.kmpc.staffing.domain.employee.EmployeeNumbering
import com.kmpc.staffing.domain.employee.EmployeeProfile
import com.kmpc.staffing.domain.employee.TestNodeIds
import org.hibernate.engine.spi.SessionFactoryImplementor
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 员工列表查询次数护栏：结合 Hibernate `Statistics` 与端口计数代理证明 SQL 条数与员工数无关。
 * 注：本类不检查返回行数，行级证据见 `EmployeeListPaginationIT`。详见 `docs/backend/design-notes/staffing.md`。
 */
@SpringBootTest(
    classes = [EmployeeListQueryCountIT.TestApplication::class],
    // 只在本类打开 SQL 统计：`Statistics` 是 Hibernate 的全局开关，打开它会让每条语句多一次累加
    // （代价可忽略，但它属于"探针"，不该悄悄改掉同模块其它测试类的运行条件）。
    properties = ["spring.jpa.properties.hibernate.generate_statistics=true"],
)
class EmployeeListQueryCountIT {

    /**
     * 测试用组合根（与 `StaffingIntegrationTest` 同构），差别只有一处：
     * 组织结构端口与班级端口**包了一层计数代理**（见类 KDoc 的"测量方法"）。
     */
    @SpringBootApplication
    @EntityScan("com.kmpc")
    class TestApplication {

        @Bean
        fun itOnboardingStepReportingPort(): InMemoryOnboardingStepReportingPort =
            InMemoryOnboardingStepReportingPort()

        @Bean
        fun itIdGenerator(): IdGenerator = object : IdGenerator {
            private val counter = AtomicLong(8_000_000_000L)
            override fun nextId(): Long = counter.getAndIncrement()
        }

        @Bean
        fun itClock(): Clock = Clock.fixed(Instant.parse("2026-09-01T00:00:00Z"), ZoneOffset.UTC)

        /** 组织结构替身（包了计数代理：本类要断言的是"它被调用了几次"）。 */
        @Bean
        fun itStructureQueryPort(): CountingStructureQueryPort =
            CountingStructureQueryPort(InMemoryStructureQueryPort())

        /** 班级查询替身（同样计数）。 */
        @Bean
        fun itClazzQueryPort(): CountingClazzQueryPort = CountingClazzQueryPort(InMemoryClazzQueryPort())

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
            private val names = mapOf(
                TestTenants.STAFFING_A to "集成测试机构 A",
                TestTenants.STAFFING_B to "集成测试机构 B",
            )

            override fun statusOf(tenantId: Long): TenantStatus? =
                if (names.containsKey(tenantId)) TenantStatus.ACTIVE else null

            override fun nameOf(tenantId: Long): String? = names[tenantId]

            override fun briefsOf(tenantIds: Collection<Long>): Map<Long, TenantBrief> =
                tenantIds.distinct()
                    .mapNotNull { id -> names[id]?.let { TenantBrief(tenantId = id, name = it, status = TenantStatus.ACTIVE) } }
                    .associateBy { it.tenantId }

            override fun allTenants(): List<TenantBrief> =
                names.entries.sortedBy { it.key }
                    .map { TenantBrief(tenantId = it.key, name = it.value, status = TenantStatus.ACTIVE) }
        }
    }

    @Autowired private lateinit var employeeCommands: EmployeeCommandHandler

    @Autowired private lateinit var linkCommands: EmployeeAccountLinkHandler

    @Autowired private lateinit var employeeQueries: EmployeeQueryService

    @Autowired private lateinit var structure: CountingStructureQueryPort

    @Autowired private lateinit var clazzes: CountingClazzQueryPort

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var entityManagerFactory: jakarta.persistence.EntityManagerFactory

    private val tenantA: Long = TestTenants.STAFFING_A

    private val campusA: Long = EmployeeNumbering.employeeId(TestTenants.STAFFING_A, 2)

    private val SEPTEMBER_1: LocalDate = LocalDate.of(2026, 9, 1)

    private var phoneSequence = 200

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

        phoneSequence = 200

        // 组织树：A 租户的总部 + 一个校区；每个用例自己再挂部门与班级
        structure.put(EmployeeNumbering.employeeId(tenantA, 1), OrgNodeType.HQ, "集成测试机构 A")
        structure.put(campusA, OrgNodeType.CAMPUS, "总校", unitId = campusA)
    }

    @AfterEach
    fun assertTemplatesEmpty() {
        TenantContext.clear()
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TestTables.STAFFING_TEMPLATES)
        MySqlTestSupport.deleteAll(
            dataSource,
            TestTables.OUTBOX_TENANT_TEMPLATES.flatMap { t -> TestTables.staffingTenantIds().map { "${t}_$it" } },
        )
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))
    }

    // ── 护栏：列表查询次数与员工数无关 ──────────────────────────────────────

    /**
     * 本次改造的**护栏用例**：租户里 1 名员工与 5 名员工，一次 `list()` 的
     * ①真库 SQL 语句数、②组织结构端口调用次数、③班级端口调用次数，三组数字必须分别相等。
     *
     * 每个员工都带齐"会触发点查"的全部形态：部门挂载（组织端口点名）、任教段（班级端口 + 校区名）、
     * 显式角色（`EAGER` 集合表）、有效账号关联（关联表点查）。少任何一项，
     * 对应那条点查的回归就会在这个用例里**测不出来**。
     */
    @Test
    fun `列表装配的查询次数与员工数无关：1 名与 5 名逐项相等`() {
        val departmentId = TestNodeIds.subNodeId(campusA, 1)
        structure.put(departmentId, OrgNodeType.DEPARTMENT, "教务部", unitId = campusA)
        val clazzId = TestNodeIds.subNodeId(campusA, 2)
        clazzes.putClazz(clazzId, campusA, name = "一年一班", displayName = "一年级·一年一班")

        onboardFullShape("张三", departmentId, clazzId)

        TenantContext.runWith(tenantA) {
            val numberOfOne = measure { employeeQueries.page() }

            repeat(4) { index -> onboardFullShape("员工$index", departmentId, clazzId) }

            val numberOfFive = measure { employeeQueries.page() }

            println(
                "[查询计数] 1 名员工：SQL=${numberOfOne.sqlStatements} 组织端口=${numberOfOne.structureCalls} " +
                    "班级端口=${numberOfOne.clazzCalls}",
            )
            println(
                "[查询计数] 5 名员工：SQL=${numberOfFive.sqlStatements} 组织端口=${numberOfFive.structureCalls} " +
                    "班级端口=${numberOfFive.clazzCalls}",
            )

            assertEquals(5, employeeQueries.page().items.size, "前置自检：页面上确实有 5 名员工")

            assertEquals(
                numberOfOne.sqlStatements,
                numberOfFive.sqlStatements,
                "员工从 1 名增到 5 名后，列表装配打库的语句数从 ${numberOfOne.sqlStatements} 变成 " +
                    "${numberOfFive.sqlStatements}——列表装配里又出现了随行数增长的查询（N+1）",
            )
            assertEquals(
                numberOfOne.structureCalls,
                numberOfFive.structureCalls,
                "组织结构端口的调用次数随员工数增长（${numberOfOne.structureCalls} → ${numberOfFive.structureCalls}）：" +
                    "逐员工的 nodeName/fullPath 点查回来了",
            )
            assertEquals(
                numberOfOne.clazzCalls,
                numberOfFive.clazzCalls,
                "班级端口的调用次数随员工数增长（${numberOfOne.clazzCalls} → ${numberOfFive.clazzCalls}）：" +
                    "`clazzBriefs` 必须整页调用一次，而不是每个员工一次",
            )
        }
    }

    /**
     * 绝对值预算：一次列表调用打库的次数是一个**常数**，不随行数（也不随部门数/校区数）变化。
     *
     * 与上一条的"1 名 = 5 名"互为补充：那条防"随人数增长"，这条把常数本身钉住——
     * 否则"把 N+1 换成 20 次固定点查"也能让上一条通过。数字写死是刻意的：
     * 变动必须有人来解释（并在 `docs/ddd-modeling-v3/staffing/query-readmodels.md` 更新账）。
     */
    @Test
    fun `列表装配的查询次数是常数：5 名员工共 7 条 SQL`() {
        val departmentId = TestNodeIds.subNodeId(campusA, 1)
        structure.put(departmentId, OrgNodeType.DEPARTMENT, "教务部", unitId = campusA)
        val clazzId = TestNodeIds.subNodeId(campusA, 2)
        clazzes.putClazz(clazzId, campusA, name = "一年一班", displayName = "一年级·一年一班")

        repeat(5) { index -> onboardFullShape("员工$index", departmentId, clazzId) }

        TenantContext.runWith(tenantA) {
            val measured = measure { employeeQueries.page() }
            println("[查询计数] 5 名员工：SQL=${measured.sqlStatements} 组织端口=${measured.structureCalls} " +
                "班级端口=${measured.clazzCalls}（本模块的 org/班级端口是内存替身，故 SQL 只数本上下文的表）")
            assertEquals(
                LIST_SQL_BUDGET,
                measured.sqlStatements,
                "列表装配的 SQL 条数超出预算：count 1 + 员工 1 + 三个集合表各 1（SUBSELECT 批量）+ 有效关联 1",
            )
            assertEquals(
                LIST_STRUCTURE_BUDGET,
                measured.structureCalls,
                "组织结构端口应整页调用一次（名字 + 全路径一次取回），实际 ${measured.structureCalls} 次",
            )
            assertEquals(
                LIST_CLAZZ_BUDGET,
                measured.clazzCalls,
                "班级端口应整页调用一次，实际 ${measured.clazzCalls} 次",
            )
        }
    }

    /**
     * `keyword` **只改 `where`**（2026-10-05 片2）：带上关键字之后，一次列表调用的
     * ①真库 SQL 语句数、②组织端口调用次数、③班级端口调用次数，必须与**不带关键字**逐项相等，
     * 且仍等于常数预算。
     *
     * ## 为什么这条要单独钉（它防的不是 N+1，是"关键字偷偷改掉分页"）
     *
     * 关键字是新加的**筛选维度**，最容易写出的两种错误实现是：
     * ① **取回本页后在内存里筛** —— 每页行数被削少、`total` 与筛选脱节，且**不报错**；
     * ② **为了算 `total` 再取一次全量**（或对每个关键字分支各发一次查询）—— 语句数翻倍。
     * 两种都不会让 `keyword` 的"命中与否"用例变红，只有计数护栏抓得住。
     * 行数那一半由 `EmployeeListKeywordIT` 在 JDBC 层数（带关键字时集合表仍只取本页行数）。
     */
    @Test
    fun `keyword 只改 where：语句条数与端口调用次数与不带关键字逐项相等`() {
        val departmentId = TestNodeIds.subNodeId(campusA, 1)
        structure.put(departmentId, OrgNodeType.DEPARTMENT, "教务部", unitId = campusA)
        val clazzId = TestNodeIds.subNodeId(campusA, 2)
        clazzes.putClazz(clazzId, campusA, name = "一年一班", displayName = "一年级·一年一班")

        // 5 名员工里只有 2 名命中关键字：命中集**小于整页**，才看得出"没有偷偷退回全量"
        repeat(2) { index -> onboardFullShape("命中$index", departmentId, clazzId) }
        repeat(3) { index -> onboardFullShape("无关$index", departmentId, clazzId) }

        TenantContext.runWith(tenantA) {
            val withoutKeyword = measure { employeeQueries.page() }
            val withKeyword = measure {
                employeeQueries.page(filter = EmployeeListFilter(keyword = EmployeeListKeyword.parse("命中")))
            }
            println(
                "[查询计数] 关键字：不带关键字 SQL=${withoutKeyword.sqlStatements}；" +
                    "带关键字 SQL=${withKeyword.sqlStatements}（命中 2 名 / 共 5 名）",
            )

            val matched = employeeQueries.page(filter = EmployeeListFilter(keyword = EmployeeListKeyword.parse("命中")))
            assertEquals(2, matched.items.size, "前置自检：关键字命中 2 名（不是 5 名 ⇒ 条件真的生效了）")
            assertEquals(2L, matched.total, "total 是**关键字之后**的条数（不是全租户 5 人）")

            assertEquals(
                withoutKeyword.sqlStatements,
                withKeyword.sqlStatements,
                "带关键字之后语句数从 ${withoutKeyword.sqlStatements} 变成 ${withKeyword.sqlStatements}：" +
                    "关键字只该改 where（多出来的查询意味着「按关键字另取一次数」这类实现回来了）",
            )
            assertEquals(
                LIST_SQL_BUDGET,
                withKeyword.sqlStatements,
                "带关键字的列表装配仍是常数预算（count 1 + 本页 id 1 + 聚合 1 + 三个集合表 3 + 有效关联 1）",
            )
            assertEquals(
                withoutKeyword.structureCalls,
                withKeyword.structureCalls,
                "组织端口的调用次数不该因为关键字而变化（关键字只覆盖本上下文的列，不查别的上下文）",
            )
            assertEquals(
                withoutKeyword.clazzCalls,
                withKeyword.clazzCalls,
                "班级端口的调用次数不该因为关键字而变化",
            )
            assertEquals(1, withKeyword.structureCalls, "命中 2 名仍是一次批量取名字")
            assertEquals(1, withKeyword.clazzCalls, "命中 2 名仍是一次批量取班级快照")
        }
    }

    /**
     * 越界页**只发 count 一条**（不发列表查询）。
     *
     * 这条同时钉住两件事：① 越界那条快路径省掉的是"员工行 + 三个集合表"共 4 条；
     * ② `total` 仍然是**真实的筛选后条数**（越界不等于空结果）。
     *
     * ⚠️ 与班级列表同一取舍：越界最常见的成因是数据在两次请求之间被删了，
     * 答 `200` + 空页 + 真 `total` 让前端把页面夹回最后一页；答 `400` 会把正常翻页变成红色报错。
     */
    @Test
    fun `越界页只发一条 count，且 total 仍是真实条数`() {
        val departmentId = TestNodeIds.subNodeId(campusA, 1)
        structure.put(departmentId, OrgNodeType.DEPARTMENT, "教务部", unitId = campusA)
        val clazzId = TestNodeIds.subNodeId(campusA, 2)
        clazzes.putClazz(clazzId, campusA, name = "一年一班", displayName = "一年级·一年一班")

        repeat(3) { index -> onboardFullShape("员工$index", departmentId, clazzId) }

        TenantContext.runWith(tenantA) {
            val outOfRange = measure { employeeQueries.page(request = EmployeePageRequest(page = 99, size = 10)) }
            println("[查询计数] 越界页：SQL=${outOfRange.sqlStatements}")

            assertEquals(
                COUNT_ONLY_SQL_BUDGET,
                outOfRange.sqlStatements,
                "越界页应当**只发 count**（员工行与三个集合表都不该发）：实际 ${outOfRange.sqlStatements} 条",
            )
            assertEquals(
                0,
                outOfRange.structureCalls,
                "越界页没有员工要装配 ⇒ 组织端口一次都不该被调用",
            )
            assertEquals(
                0,
                outOfRange.clazzCalls,
                "越界页没有任教段要查 ⇒ 班级端口一次都不该被调用",
            )

            val page = employeeQueries.page(request = EmployeePageRequest(page = 99, size = 10))
            assertEquals(emptyList(), page.items, "越界页的 items 是空数组（不是 null、也不是 400）")
            assertEquals(3L, page.total, "越界页的 total 仍是真实的筛选后条数")
            assertEquals(99, page.page, "页号按请求原值回显（不夹紧）")
            assertEquals(1, page.totalPages, "totalPages = ceil(3 / 10) = 1")
        }
    }

    // ── 内容不变：批量装配的字段与"逐员工点查"时代一致 ────────────────────────

    /**
     * 纯性能改造的**内容护栏**：列表返回的每个字段都与改造前逐条点查时一致
     * （脱敏、部门名、单位名与全路径、任教段的班级展示名与校区名、显式/派生角色、有效账号 id）。
     *
     * 并且刻意覆盖"组织树里查不到"的分支：把部门与校区**从端口里摘掉**之后，
     * 名称必须原样给 `null`（改造前 `nodeName` 返回 null，批量取回时必须是"映射里没有 ⇒ null"），
     * 而不是抛异常、也不是编一个空串。
     */
    @Test
    fun `批量装配的字段与逐条点查一致，节点缺失时名称照旧为 null`() {
        val departmentId = TestNodeIds.subNodeId(campusA, 1)
        structure.put(departmentId, OrgNodeType.DEPARTMENT, "教务部", unitId = campusA)
        val clazzId = TestNodeIds.subNodeId(campusA, 2)
        clazzes.putClazz(clazzId, campusA, name = "一年一班", displayName = "一年级·一年一班")

        val employeeId = onboardFullShape("张三", departmentId, clazzId)

        TenantContext.runWith(tenantA) {
            val view = employeeQueries.page().items.single()
            assertEquals(employeeId, view.employeeId)
            assertEquals(tenantA, view.tenantId)
            assertEquals("张三", view.name)
            assertEquals("139****0200", view.phone, "手机号脱敏口径不得随装配方式变化")
            assertEquals("总校", view.unitName)
            assertEquals("总校", view.unitPath, "顶层单位的全路径就是它自己的名字")
            assertEquals(listOf("教务部"), view.departments.map { it.name })
            assertEquals(listOf(departmentId), view.departments.map { it.nodeId })
            assertEquals(listOf("coach"), view.explicitRoleCodes)
            assertEquals(listOf("teacher"), view.derivedRoleCodes)
            assertEquals("一年级·一年一班", view.teachings.single().clazzName, "任教段取的是班级展示名")
            assertEquals("总校", view.teachings.single().campusName)
            assertNotNull(view.accountId, "有效关联的账号 id 必须在批量装配后照旧下发")

            // 详情路径与列表走同一套装配：同一条记录的两个出口必须一字不差
            assertEquals(view, employeeQueries.get(employeeId), "列表与详情必须共用一份装配（不得各写一遍）")

            // ① 部门节点从端口里消失 ⇒ 部门名 null（而不是异常或空串）
            structure.hide(departmentId)
            val withoutDepartment = employeeQueries.page().items.single()
            assertEquals(listOf(NodeRef(departmentId, null)), withoutDepartment.departments)
            assertNull(withoutDepartment.departments.single().name)
            assertEquals("总校", withoutDepartment.unitName, "缺失的只是部门，单位名不受影响")

            // ② 校区也消失 ⇒ 单位名、单位全路径、任教校区名三处一起变 null
            structure.hide(campusA)
            val withoutCampus = employeeQueries.page().items.single()
            assertNull(withoutCampus.unitName)
            assertNull(withoutCampus.unitPath)
            assertNull(withoutCampus.teachings.single().campusName)
            assertEquals(
                "一年级·一年一班",
                withoutCampus.teachings.single().clazzName,
                "班级快照来自班级端口，与组织节点的缺失无关",
            )
        }
    }

    // ── 测量与构造 ──────────────────────────────────────────────────────────

    /** 一次测量的三个数字（见类 KDoc 的"测量方法"）。 */
    private data class Measurement(val sqlStatements: Long, val structureCalls: Int, val clazzCalls: Int)

    /**
     * 测一次列表读侧调用（`page(...)`）。
     *
     * 先清空统计与端口计数、再执行、再读——**计数窗口只覆盖被测的那一次调用**
     * （否则造数据的写入会混进来，数字就不可解释了）。
     */
    private fun measure(call: () -> Any): Measurement {
        val statistics = entityManagerFactory.unwrap(SessionFactoryImplementor::class.java).statistics
        structure.resetCounters()
        clazzes.resetCounters()
        statistics.clear()
        call()
        return Measurement(
            sqlStatements = statistics.prepareStatementCount,
            structureCalls = structure.calls,
            clazzCalls = clazzes.calls,
        )
    }

    /** 建档（带部门 + 显式角色）→ 分配任教 → 建有效账号关联：把四条点查路径全部打开。 */
    private fun onboardFullShape(name: String, departmentId: Long, clazzId: Long): Long {
        val employeeId = TenantContext.runWith(tenantA) {
            employeeCommands.handle(
                OnboardEmployeeCmd(
                    profile = EmployeeProfile(
                        name = name,
                        phone = nextEmployeePhone(),
                        onboardedAt = Instant.parse("2026-09-01T00:00:00Z"),
                    ),
                    unitId = campusA,
                    departmentIds = setOf(departmentId),
                    roleCodes = setOf("coach"),
                ),
            ).aggregateId.toLong()
        }
        TenantContext.runWith(tenantA) {
            employeeCommands.handle(AssignTeachingCmd(employeeId, clazzId, TeachingType.TEACHER, SEPTEMBER_1))
            linkCommands.handle(LinkEmployeeAccountCmd(employeeId))
        }
        return employeeId
    }

    /** 下一个员工手机号（保留号段 `1399999xxxx`）。 */
    private fun nextEmployeePhone(): String = "1399999${(phoneSequence++).toString().padStart(4, '0')}"

    private companion object {
        /**
         * 5 名员工时列表装配的 SQL 预算：**count 1** + 本页 id 1 + 员工聚合 1 + 三个集合表（批量）3 + 有效关联 1。
         *
         * 两格是 2026-10-05 分页改造加的：
         * - `count`（`EmployeeRepository.countByFilter`）给出 `total`；
         * - **本页 id**（标量投影）是**两段式**分页的第一段。为什么不能只发一条带
         *   `limit ? offset ?` 的聚合查询：本表三个集合是 `EAGER + @Fetch(SUBSELECT)`，
         *   而 Hibernate 的集合子查询**不带上层的 limit**（实测：`size=2` 的一页，
         *   三个集合表各取回全租户的 5 行）。先取 id 再 `where e.id in (:ids)` 取聚合，
         *   集合子查询的宿主范围才被限制在本页——**用一条语句换回行数**。
         *   `EmployeeListPaginationIT` 在 JDBC 层数**行数**，是这条的护栏。
         */
        const val LIST_SQL_BUDGET = 7L

        /**
         * 越界页的 SQL 预算：只有 count 一条。
         *
         * 越界那条路径**不发列表查询**（也不装配）⇒ 本页 id、员工聚合与三个集合表共 5 条全省掉。
         */
        const val COUNT_ONLY_SQL_BUDGET = 1L

        /** 组织结构端口的预算：整页一次（名字 + 全路径）。 */
        const val LIST_STRUCTURE_BUDGET = 1

        /** 班级端口的预算：整页一次。 */
        const val LIST_CLAZZ_BUDGET = 1
    }
}

/**
 * `StructureQueryPort` 的**计数代理**（本类专用，不是通用夹具）。
 *
 * 为什么需要它：本模块的集成测试用内存替身供应 org 的端口（见 `TestSuppliers.kt` 的 KDoc），
 * 而内存替身不发 SQL ⇒ "每个员工各查一次 `nodeName`/`fullPath`"这种 N+1 在
 * `prepareStatementCount` 里**看不到**。把调用次数记下来，才能为这条跨上下文路径立护栏。
 *
 * [hide] 是刻意提供的：它模拟"组织树里查不到这个节点"（生产里的真实分支——
 * 节点被删或 id 不属于本租户），用于断言批量装配在节点缺失时仍然给 `null`。
 */
class CountingStructureQueryPort(
    private val delegate: InMemoryStructureQueryPort,
) : StructureQueryPort by delegate {

    private val hidden = mutableSetOf<Long>()

    /** 自上次 [resetCounters] 以来，本端口被调用了多少次（含批量的那一次）。 */
    var calls: Int = 0
        private set

    fun resetCounters() {
        calls = 0
    }

    /** 登记一个节点（转发给内存替身）。 */
    fun put(nodeId: Long, type: OrgNodeType, name: String, unitId: Long = nodeId) {
        hidden -= nodeId
        delegate.put(nodeId, type, name, unitId)
    }

    /** 让该节点"查不到"（模拟组织树里的缺失分支）。 */
    fun hide(nodeId: Long) {
        hidden += nodeId
    }

    override fun existsNode(nodeId: Long): Boolean {
        calls++
        return nodeId !in hidden && delegate.existsNode(nodeId)
    }

    override fun nodeName(nodeId: Long): String? {
        calls++
        return if (nodeId in hidden) null else delegate.nodeName(nodeId)
    }

    override fun nodeType(nodeId: Long): OrgNodeType? {
        calls++
        return if (nodeId in hidden) null else delegate.nodeType(nodeId)
    }

    override fun unitOf(nodeId: Long): Long? {
        calls++
        return if (nodeId in hidden) null else delegate.unitOf(nodeId)
    }

    override fun fullPath(nodeId: Long): String? {
        calls++
        return if (nodeId in hidden) null else delegate.fullPath(nodeId)
    }

    /**
     * 批量取节点快照（名字 + 全路径）：**整页一次**——本方法存在与否正是本类的护栏对象，
     * 因此它的调用次数也要计入 [calls]（"1 名员工 1 次、5 名员工 5 次"必须能被发现）。
     */
    override fun nodeBriefs(nodeIds: Collection<Long>): Map<Long, OrgNodeBrief> {
        calls++
        return delegate.nodeBriefs(nodeIds).filterKeys { it !in hidden }
    }

    @Deprecated("V4 起班级不在组织树内（见 ClazzQueryPort）；本端口只据点与部门。")
    override fun existsOpenClazz(clazzId: Long): Boolean {
        calls++
        return delegate.existsOpenClazz(clazzId)
    }

    @Deprecated("V4 起班级不在组织树内（见 ClazzQueryPort）；本端口只据点与部门。")
    override fun activeClazzIds(campusId: Long): List<Long> {
        calls++
        return delegate.activeClazzIds(campusId)
    }

    @Deprecated("V4 起班级不在组织树内（见 ClazzQueryPort）；本端口只据点与部门。")
    override fun clazzBrief(clazzIds: Collection<Long>): List<ClazzBrief> {
        calls++
        return delegate.clazzBrief(clazzIds)
    }
}

/**
 * `ClazzQueryPort` 的**计数代理**（同 [CountingStructureQueryPort] 的理由）。
 *
 * 班级端口本身已经是**批量**方法（`clazzBriefs(clazzIds)`），缺陷不在它的实现上，
 * 而在调用方**逐员工**调用它：`clazzBriefs` 在内存替身里也是一次调用，
 * 因此"1 名员工 1 次、5 名员工 5 次"这种回归只能靠计数发现。
 */
class CountingClazzQueryPort(
    private val delegate: InMemoryClazzQueryPort,
) : ClazzQueryPort by delegate {

    /** 自上次 [resetCounters] 以来，本端口被调用了多少次。 */
    var calls: Int = 0
        private set

    fun resetCounters() {
        calls = 0
    }

    fun putClazz(
        clazzId: Long,
        campusId: Long,
        name: String,
        displayName: String = name,
        status: ClazzStatus = ClazzStatus.ACTIVE,
        clazzType: ClazzType = ClazzType.NON_PROMOTION,
    ) {
        delegate.putClazz(clazzId, campusId, name, displayName, status, clazzType)
    }

    override fun exists(clazzId: Long): Boolean {
        calls++
        return delegate.exists(clazzId)
    }

    override fun clazzName(clazzId: Long): String? {
        calls++
        return delegate.clazzName(clazzId)
    }

    override fun campusOf(clazzId: Long): Long? {
        calls++
        return delegate.campusOf(clazzId)
    }

    override fun clazzType(clazzId: Long): ClazzType? {
        calls++
        return delegate.clazzType(clazzId)
    }

    override fun existsOpen(clazzId: Long): Boolean {
        calls++
        return delegate.existsOpen(clazzId)
    }

    override fun activeClazzIds(campusId: Long): List<Long> {
        calls++
        return delegate.activeClazzIds(campusId)
    }

    override fun clazzBriefs(clazzIds: Collection<Long>): List<ClazzBrief> {
        calls++
        return delegate.clazzBriefs(clazzIds)
    }
}
