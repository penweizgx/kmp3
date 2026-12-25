package com.kmpc.staffing.it

import com.kmpc.contracts.port.StaffDirectoryPort
import com.kmpc.contracts.port.StructureQueryPort
import com.kmpc.contracts.port.TenantBrief
import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.contracts.vo.ClazzBrief
import com.kmpc.contracts.vo.OrgNodeBrief
import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import com.kmpc.platform.testing.TestTenants
import com.kmpc.staffing.application.command.EmployeeAccountLinkHandler
import com.kmpc.staffing.application.command.EmployeeCommandHandler
import com.kmpc.staffing.application.command.LinkEmployeeAccountCmd
import com.kmpc.staffing.application.command.OnboardEmployeeCmd
import com.kmpc.staffing.domain.employee.EmployeeNumbering
import com.kmpc.staffing.domain.employee.EmployeeProfile
import jakarta.persistence.EntityManagerFactory
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean

/**
 * 工作空间清单装配的真库 SQL 计数护栏（与 `WorkspaceAssemblyQueryCountTest` 互补）。
 * 钉住关联清单恒 1 条、员工点查每关联 1 条，以及跨上下文端口调用次数。详见 `docs/backend/design-notes/staffing.md`。
 */
@SpringBootTest(
    classes = [WorkspaceListQueryCountIT.TestApplication::class],
    // 只在本类打开 SQL 统计：它是 Hibernate 的探针，不该悄悄改掉同模块其它测试类的运行条件
    properties = ["spring.jpa.properties.hibernate.generate_statistics=true"],
)
class WorkspaceListQueryCountIT {

    /**
     * 测试用组合根（与 `EmployeeListQueryCountIT` 同构），差别只有一处：
     * 组织端口与租户视图端口**包了一层计数探针**，且探针把"点查"与"批量"**分开计数**
     * （合起来数会让 `0 点查 + 2 批量` 与 `2 点查 + 0 批量` 看起来一样，而那正是本类要区分的）。
     */
    @SpringBootApplication
    @EntityScan("com.kmpc")
    class TestApplication {

        @Bean
        fun itOnboardingStepReportingPort(): InMemoryOnboardingStepReportingPort =
            InMemoryOnboardingStepReportingPort()

        @Bean
        fun itIdGenerator(): IdGenerator = object : IdGenerator {
            private val counter = AtomicLong(8_900_000_000L)
            override fun nextId(): Long = counter.getAndIncrement()
        }

        @Bean
        fun itClock(): Clock = Clock.fixed(Instant.parse("2026-09-01T00:00:00Z"), ZoneOffset.UTC)

        @Bean
        fun itStructureQueryPort(): WorkspaceStructureProbe =
            WorkspaceStructureProbe(InMemoryStructureQueryPort())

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

        /** 租户视图替身（计数）：本类要断言"逐关联的 statusOf/nameOf 有没有回来"。 */
        @Bean
        fun itTenantViewPort(): WorkspaceTenantViewProbe = WorkspaceTenantViewProbe(
            mapOf(
                TestTenants.STAFFING_A to "集成测试机构 A",
                TestTenants.STAFFING_B to "集成测试机构 B",
            ),
        )
    }

    @Autowired private lateinit var employeeCommands: EmployeeCommandHandler

    @Autowired private lateinit var linkCommands: EmployeeAccountLinkHandler

    /**
     * 按**端口类型**注入（`StaffingAutoConfiguration` 里这个 Bean 的声明返回类型是
     * `StaffDirectoryPort`；按实现类注入会让"Bean 的声明类型"成为测试的隐式依赖）。
     */
    @Autowired private lateinit var staffDirectory: StaffDirectoryPort

    @Autowired private lateinit var structure: WorkspaceStructureProbe

    @Autowired private lateinit var tenantView: WorkspaceTenantViewProbe

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var entityManagerFactory: EntityManagerFactory

    private val tenantA: Long = TestTenants.STAFFING_A

    private val tenantB: Long = TestTenants.STAFFING_B

    /** 组织节点的 id 与员工 id 同构（`租户 id + 序号`），与 `EmployeeListQueryCountIT` 一致。 */
    private val headquartersA: Long = EmployeeNumbering.employeeId(tenantA, 1)

    private val campusA: Long = EmployeeNumbering.employeeId(tenantA, 2)

    private val headquartersB: Long = EmployeeNumbering.employeeId(tenantB, 1)

    private var phoneSequence = 300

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

        phoneSequence = 300
        // 探针是单例 Bean，跨用例共享：不在每个用例开头清零的话，
        // 上一个用例的调用会累加到本用例的断言上（`briefsRequested` 尤其明显）。
        tenantView.resetCounters()
        structure.resetCounters()
        structure.put(headquartersA, OrgNodeType.HQ, "集成测试机构 A")
        structure.put(campusA, OrgNodeType.CAMPUS, "总校", unitId = campusA)
        structure.put(headquartersB, OrgNodeType.HQ, "集成测试机构 B")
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

    // ── 护栏：真库语句数与跨上下文端口次数 ──────────────────────────────────

    /**
     * **本类的护栏用例**：同一个账号有 1 个与 2 个工作空间（2 个租户）时，
     * 四组数字——①真库语句数、②租户端口次数、③组织端口批量次数、④组织端口点查次数。
     *
     * 改造前：租户端口 `2 次/关联`（`statusOf` + `nameOf`）、组织点查 `1 次/关联`、
     * 组织批量 0 次 ⇒ 2 个工作空间时是 `6 / 1 / 0`（端口那一侧）；
     * 改造后：租户端口**恒 1 次**、组织点查**恒 0 次**、组织批量**恰好每租户 1 次**。
     *
     * SQL 那一侧**只断言"恰好每关联一份员工点查"**，不断言"总数不变"——
     * 理由见类 KDoc：一条关联 = 一个不同的租户，员工在租户分表里，这个下界绕不过去。
     */
    @Test
    fun `工作空间清单的端口次数与租户数无关的部分恒定，员工点查恰好每关联一份`() {
        // 账号①：在 A、B 两个租户各有一名**同手机号**员工 ⇒ 同一个账号、两条有效关联
        val sharedPhone = nextPhone()
        val employeeInA = onboard(tenantA, campusA, "张三", sharedPhone)
        val employeeInB = onboard(tenantB, headquartersB, "张三", sharedPhone)
        val sharedAccount = TenantContext.runWith(tenantA) {
            linkCommands.handle(LinkEmployeeAccountCmd(employeeInA)).accountId
        }
        val sameAccountInB = TenantContext.runWith(tenantB) {
            linkCommands.handle(LinkEmployeeAccountCmd(employeeInB)).accountId
        }
        assertEquals(sharedAccount, sameAccountInB, "同一手机号在另一个租户关联到的是同一个账号")

        // 账号②：只在 A 租户有一条关联（对照组，1 个工作空间）
        val singleAccount = TenantContext.runWith(tenantA) {
            linkCommands.handle(LinkEmployeeAccountCmd(onboard(tenantA, campusA, "李四", nextPhone()))).accountId
        }

        val one = measure { staffDirectory.findWorkspaces(singleAccount) }
        val two = measure { staffDirectory.findWorkspaces(sharedAccount) }

        println(
            "[查询计数] 1 个工作空间：SQL=${one.sqlStatements} 租户端口=${one.tenantCalls} " +
                "组织批量=${one.structureBatchCalls} 组织点查=${one.structurePointCalls}",
        )
        println(
            "[查询计数] 2 个工作空间：SQL=${two.sqlStatements} 租户端口=${two.tenantCalls} " +
                "组织批量=${two.structureBatchCalls} 组织点查=${two.structurePointCalls}",
        )

        assertEquals(
            listOf(tenantA),
            staffDirectory.findWorkspaces(singleAccount).map { it.tenantId },
            "前置自检：1 条关联只装配出 1 个工作空间",
        )
        assertEquals(
            listOf(tenantA, tenantB),
            staffDirectory.findWorkspaces(sharedAccount).map { it.tenantId },
            "前置自检：2 个租户的工作空间都装配出来了，且按租户 id 升序",
        )

        // ① 与租户数无关的两项（本次改造的目标）
        assertEquals(
            one.tenantCalls,
            two.tenantCalls,
            "租户端口的调用次数随工作空间数增长（${one.tenantCalls} → ${two.tenantCalls}）：" +
                "逐关联的 statusOf/nameOf 点查回来了",
        )
        assertEquals(
            0,
            two.structurePointCalls,
            "组织端口不得再出现点查（实际 ${two.structurePointCalls} 次）",
        )
        assertEquals(
            0,
            one.structurePointCalls,
            "组织端口不得再出现点查（实际 ${one.structurePointCalls} 次）",
        )

        // ② 绝对预算
        assertEquals(TENANT_CALL_BUDGET, one.tenantCalls, "1 个工作空间：租户快照整批一次")
        assertEquals(TENANT_CALL_BUDGET, two.tenantCalls, "2 个工作空间：租户快照仍整批一次")
        assertEquals(1, one.structureBatchCalls, "1 个租户：组织端口批量一次")
        assertEquals(2, two.structureBatchCalls, "2 个租户：组织端口恰好每租户批量一次")
        assertEquals(
            ONE_WORKSPACE_SQL_BUDGET,
            one.sqlStatements,
            "1 条关联的真库预算：关联清单 1 条 + 员工点查 ${EMPLOYEE_READ_SQL_PER_LINK} 条",
        )
        assertEquals(
            TWO_WORKSPACE_SQL_BUDGET,
            two.sqlStatements,
            "2 条关联的真库预算：关联清单 1 条 + 员工点查 2 × ${EMPLOYEE_READ_SQL_PER_LINK} 条",
        )
    }

    /**
     * 内容与**租户隔离**护栏（真库）：批量装配的字段与"改造前逐条点查"的口径一致。
     *
     * 真库上这一条尤其重要：少了它，"员工从 A 租户读到了 B 租户的表"这类错误不会报错，
     * 只会**静默读错数据**（两个租户都有 `张三` 这个名字，只有员工 id 与单位名能区分）。
     */
    @Test
    fun `真库上跨租户装配的字段与租户隔离都正确`() {
        val sharedPhone = nextPhone()
        val employeeInA = onboard(tenantA, campusA, "张三", sharedPhone)
        val employeeInB = onboard(tenantB, headquartersB, "王五", sharedPhone)
        val account = TenantContext.runWith(tenantA) {
            linkCommands.handle(LinkEmployeeAccountCmd(employeeInA)).accountId
        }
        TenantContext.runWith(tenantB) {
            linkCommands.handle(LinkEmployeeAccountCmd(employeeInB))
        }

        val workspaces = staffDirectory.findWorkspaces(account)

        assertEquals(2, workspaces.size)
        val inA = workspaces.first { it.tenantId == tenantA }
        val inB = workspaces.first { it.tenantId == tenantB }
        assertEquals(employeeInA, inA.employeeId)
        assertEquals("张三", inA.employeeName)
        assertEquals("总校", inA.unitName, "A 租户的单位名来自 A 的分表")
        assertEquals(employeeInB, inB.employeeId)
        assertEquals("王五", inB.employeeName, "B 租户的员工名来自 B 的分表——读到 A 的数据就是越权")
        assertEquals("集成测试机构 B", inB.unitName)
        assertTrue(workspaces.all { it.tenantStatus == TenantStatus.ACTIVE }, "这条路径的 tenantStatus 恒为 ACTIVE")
        assertTrue(workspaces.all { !it.platformAdmin }, "员工关系路径的工作空间都不是平台管理员")
        assertEquals(
            listOf(tenantA, tenantB),
            tenantView.briefsRequested.sorted(),
            "租户快照只该问被关联到的租户",
        )
    }

    // ── 测量与构造 ──────────────────────────────────────────────────────────

    /** 一次测量的四个数字。 */
    private data class Measurement(
        val sqlStatements: Long,
        val tenantCalls: Int,
        val structureBatchCalls: Int,
        val structurePointCalls: Int,
    )

    /**
     * 测一次 `findWorkspaces`：先清空统计与探针、再执行、再读——
     * **计数窗口只覆盖被测的那一次调用**（否则造数据的写入会混进来，数字就不可解释了）。
     */
    private fun measure(call: () -> List<*>): Measurement {
        val statistics = entityManagerFactory.unwrap(SessionFactoryImplementor::class.java).statistics
        tenantView.resetCounters()
        structure.resetCounters()
        statistics.clear()
        call()
        return Measurement(
            sqlStatements = statistics.prepareStatementCount,
            tenantCalls = tenantView.calls,
            structureBatchCalls = structure.batchCalls,
            structurePointCalls = structure.pointCalls,
        )
    }

    /** 建档（不挂部门与任教段：本类只关心工作空间清单的装配）。 */
    private fun onboard(tenantId: Long, unitId: Long, name: String, phone: String): Long =
        TenantContext.runWith(tenantId) {
            employeeCommands.handle(
                OnboardEmployeeCmd(
                    profile = EmployeeProfile(name = name, phone = phone, onboardedAt = Instant.EPOCH),
                    unitId = unitId,
                ),
            ).aggregateId.toLong()
        }

    /** 下一个员工手机号（保留号段 `1399999xxxx`，见 `docs/TESTING.md`）。 */
    private fun nextPhone(): String = "1399999${(phoneSequence++).toString().padStart(4, '0')}"

    private companion object {
        /** 租户端口的预算：整批一次，**与工作空间数无关**。 */
        const val TENANT_CALL_BUDGET = 1

        /**
         * 读一名员工打几条语句。
         *
         * 数字是**实测**得到的（本类跑出的 `[查询计数]` 行 + 临时打开 `org.hibernate.SQL`
         * 逐条核对），不是推算：员工行 1 条，外加 `t_employee_teaching` / `t_employee_role` /
         * `t_employee_department` 三个 `@Fetch(SUBSELECT)` 集合表各 1 条。
         *
         * `SUBSELECT` 只在**同一次查询**内批量：`findWorkspaces` 是**逐租户**各调一次
         * `findById`（每次一个独立 `EntityManager`），所以这里是 `4 × 关联数`，
         * 而不是像员工列表那样"4 条覆盖整页"。写死是刻意的——变动必须有人来解释。
         */
        const val EMPLOYEE_READ_SQL_PER_LINK = 4L

        /** 1 条关联的真库预算：关联清单 1 条 + 员工点查。 */
        const val ONE_WORKSPACE_SQL_BUDGET = 1L + EMPLOYEE_READ_SQL_PER_LINK

        /** 2 条关联的真库预算：关联清单 1 条 + 2 份员工点查（每关联恰好一份）。 */
        const val TWO_WORKSPACE_SQL_BUDGET = 1L + 2L * EMPLOYEE_READ_SQL_PER_LINK
    }
}

/**
 * `TenantViewPort` 的**计数探针**（本类专用，不是通用夹具）。
 *
 * 为什么需要它：本模块的 IT 用内存替身供应 platform-tenant 的端口（见 `TestSuppliers.kt`），
 * 内存替身不发 SQL ⇒ "逐关联的 `statusOf` + `nameOf`"在 `prepareStatementCount` 里看不到。
 * 把调用次数记下来，才能为这条跨上下文路径立护栏。
 *
 * [briefsRequested] 记的是**批量调用真的问过哪些租户**（按首次出现顺序去重）：
 * 只数次数不够——"问了错误的租户"同样要能被发现。
 */
class WorkspaceTenantViewProbe(
    private val names: Map<Long, String>,
) : TenantViewPort {

    /** 自上次 [resetCounters] 以来本端口被调用了多少次（点查与批量都算，这正是护栏对象）。 */
    var calls: Int = 0
        private set

    /** 历次批量调用问过的租户（按首次出现顺序去重）。 */
    val briefsRequested: MutableList<Long> = mutableListOf()

    fun resetCounters() {
        calls = 0
        briefsRequested.clear()
    }

    override fun statusOf(tenantId: Long): TenantStatus? {
        calls++
        return if (names.containsKey(tenantId)) TenantStatus.ACTIVE else null
    }

    override fun nameOf(tenantId: Long): String? {
        calls++
        return names[tenantId]
    }

    override fun briefsOf(tenantIds: Collection<Long>): Map<Long, TenantBrief> {
        calls++
        val distinct = tenantIds.distinct()
        briefsRequested += distinct
        return distinct
            .mapNotNull { id ->
                names[id]?.let { TenantBrief(tenantId = id, name = it, status = TenantStatus.ACTIVE) }
            }
            .associateBy { it.tenantId }
    }

    override fun allTenants(): List<TenantBrief> {
        calls++
        return names.entries
            .sortedBy { it.key }
            .map { TenantBrief(tenantId = it.key, name = it.value, status = TenantStatus.ACTIVE) }
    }
}

/**
 * `StructureQueryPort` 的**计数探针**：点查（[pointCalls]）与批量（[batchCalls]）**分开计数**。
 *
 * 为什么不复用 `EmployeeListQueryCountIT` 里那个同名替身：那个只记合并次数，
 * 而本类要区分的正是"批量 1 次"与"点查 1 次"——合并计数会让
 * `0 点查 + 2 批量`（正确）与 `2 点查 + 0 批量`（回归）看起来完全一样。
 */
class WorkspaceStructureProbe(
    private val delegate: InMemoryStructureQueryPort,
) : StructureQueryPort by delegate {

    var pointCalls: Int = 0
        private set

    var batchCalls: Int = 0
        private set

    fun resetCounters() {
        pointCalls = 0
        batchCalls = 0
    }

    /** 登记一个节点（转发给内存替身）。 */
    fun put(nodeId: Long, type: OrgNodeType, name: String, unitId: Long = nodeId) {
        delegate.put(nodeId, type, name, unitId)
    }

    override fun existsNode(nodeId: Long): Boolean {
        pointCalls++
        return delegate.existsNode(nodeId)
    }

    override fun nodeName(nodeId: Long): String? {
        pointCalls++
        return delegate.nodeName(nodeId)
    }

    override fun nodeType(nodeId: Long): OrgNodeType? {
        pointCalls++
        return delegate.nodeType(nodeId)
    }

    override fun unitOf(nodeId: Long): Long? {
        pointCalls++
        return delegate.unitOf(nodeId)
    }

    override fun fullPath(nodeId: Long): String? {
        pointCalls++
        return delegate.fullPath(nodeId)
    }

    override fun nodeBriefs(nodeIds: Collection<Long>): Map<Long, OrgNodeBrief> {
        batchCalls++
        return delegate.nodeBriefs(nodeIds)
    }

    @Deprecated("V4 起班级不在组织树内（见 ClazzQueryPort）；本端口只据点与部门。")
    override fun existsOpenClazz(clazzId: Long): Boolean {
        pointCalls++
        return delegate.existsOpenClazz(clazzId)
    }

    @Deprecated("V4 起班级不在组织树内（见 ClazzQueryPort）；本端口只据点与部门。")
    override fun activeClazzIds(campusId: Long): List<Long> {
        pointCalls++
        return delegate.activeClazzIds(campusId)
    }

    @Deprecated("V4 起班级不在组织树内（见 ClazzQueryPort）；本端口只据点与部门。")
    override fun clazzBrief(clazzIds: Collection<Long>): List<ClazzBrief> {
        pointCalls++
        return delegate.clazzBrief(clazzIds)
    }
}
