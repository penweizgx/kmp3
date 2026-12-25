package com.kmpc.staffing.it

import com.kmpc.contracts.port.TenantBrief
import com.kmpc.contracts.port.TenantViewPort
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
import com.kmpc.staffing.application.query.ClazzTeachingQueryService
import com.kmpc.staffing.application.query.ClazzTeachingView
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
import kotlin.test.assertTrue

/**
 * 班级任教名单（`UC-Q5` / F4-A）的语句条数与 JDBC 行数护栏。
 * 证明模块内实测恒 1 条 SQL（组合根 2 条），且仅取回本班开放段（不触达三个集合表）。详见 `docs/backend/design-notes/staffing.md`。
 */
@SpringBootTest(
    classes = [ClazzTeachingQueryCountIT.TestApplication::class],
    // 只在本类打开 SQL 统计（`Statistics` 是 Hibernate 的全局开关）：探针不该悄悄改掉别的测试类的运行条件
    properties = ["spring.jpa.properties.hibernate.generate_statistics=true"],
)
class ClazzTeachingQueryCountIT {

    @SpringBootApplication
    @EntityScan("com.kmpc")
    class TestApplication {

        @Bean
        fun itOnboardingStepReportingPort(): InMemoryOnboardingStepReportingPort =
            InMemoryOnboardingStepReportingPort()

        /** 固定起始号（与别的 IT 刻意错开）。 */
        @Bean
        fun itIdGenerator(): IdGenerator = object : IdGenerator {
            private val counter = AtomicLong(8_950_000_000L)
            override fun nextId(): Long = counter.getAndIncrement()
        }

        @Bean
        fun itClock(): Clock = Clock.fixed(Instant.parse("2026-10-01T00:00:00Z"), ZoneOffset.UTC)

        @Bean
        fun itStructureQueryPort(): InMemoryStructureQueryPort = InMemoryStructureQueryPort()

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
            override fun statusOf(tenantId: Long): TenantStatus? =
                if (tenantId == TestTenants.STAFFING_A) TenantStatus.ACTIVE else null

            override fun nameOf(tenantId: Long): String? =
                if (tenantId == TestTenants.STAFFING_A) "任教名单计数机构" else null

            override fun briefsOf(tenantIds: Collection<Long>): Map<Long, TenantBrief> =
                tenantIds.distinct()
                    .filter { it == TestTenants.STAFFING_A }
                    .associateWith { TenantBrief(tenantId = it, name = "任教名单计数机构", status = TenantStatus.ACTIVE) }

            override fun allTenants(): List<TenantBrief> = emptyList()
        }

        /** 把容器里的 `dataSource` 换成记录行数的包装（`SqlRowRecorder`）。 */
        @Bean
        fun itSqlRowCounting(): SqlRowCountPostProcessor = SqlRowCountPostProcessor()
    }

    @Autowired private lateinit var commands: EmployeeCommandHandler

    @Autowired private lateinit var queries: ClazzTeachingQueryService

    @Autowired private lateinit var structure: InMemoryStructureQueryPort

    @Autowired private lateinit var clazzes: CountingClazzQueryPort

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var entityManagerFactory: jakarta.persistence.EntityManagerFactory

    @Autowired private lateinit var sqlRowCounting: SqlRowCountPostProcessor

    private val tenantA: Long = TestTenants.STAFFING_A

    private val campusA: Long = EmployeeNumbering.employeeId(tenantA, 2)

    private val clazzA: Long = TestNodeIds.subNodeId(campusA, 2)

    private val clazzB: Long = TestNodeIds.subNodeId(campusA, 3)

    private val september1: LocalDate = LocalDate.of(2026, 9, 1)

    private var phoneSequence = 400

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

        phoneSequence = 400

        structure.put(EmployeeNumbering.employeeId(tenantA, 1), OrgNodeType.HQ, "任教名单计数机构")
        structure.put(campusA, OrgNodeType.CAMPUS, "总校", unitId = campusA)
        clazzes.putClazz(clazzA, campusA, name = "一年一班", displayName = "一年级·一年一班")
        clazzes.putClazz(clazzB, campusA, name = "一年二班", displayName = "一年级·一年二班")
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
     * **本片的主护栏**：语句条数与任教段条数无关（1 位 → 4 位逐项相等），并给出绝对预算。
     *
     * "1 位"与"4 位"两次测量都带着**另一个班的 3 条开放段**与**1 条已截断的段**——
     * 数据集在两次测量之间只多了 3 条**本班**的段，因此任何"随本班人数增长的查询"都会现形。
     */
    @Test
    fun `语句条数与任教段条数无关：1 位与 4 位逐项相等`() {
        val headTeacher = onboard("张三")
        val released = onboard("李四")
        val otherHead = onboard("钱七")
        val otherTeacher1 = onboard("孙八")
        val otherTeacher2 = onboard("周九")

        TenantContext.runWith(tenantA) {
            commands.handle(AssignTeachingCmd(headTeacher, clazzA, TeachingType.HEAD_TEACHER, september1))
            commands.handle(AssignTeachingCmd(released, clazzA, TeachingType.TEACHER, september1))
            commands.handle(
                ReleaseTeachingCmd(released, clazzA, TeachingType.TEACHER, releasedEndDate = LocalDate.of(2026, 9, 30)),
            )
            commands.handle(AssignTeachingCmd(otherHead, clazzB, TeachingType.HEAD_TEACHER, september1))
            commands.handle(AssignTeachingCmd(otherTeacher1, clazzB, TeachingType.TEACHER, september1))
            commands.handle(AssignTeachingCmd(otherTeacher2, clazzB, TeachingType.TEACHER, september1))
        }

        TenantContext.runWith(tenantA) {
            val one = measure { queries.teachingsOf(clazzA) }
            assertEquals(1, one.rows.size, "前置自检：此刻本班只有 1 条开放段")

            // 本班再加 3 条（不同类型/不同人）⇒ 4 条开放段，干扰班与已截断的段都不变
            val extra = (1..3).map { onboard("本班$it") }
            extra.forEachIndexed { index, employeeId ->
                commands.handle(
                    AssignTeachingCmd(
                        employeeId,
                        clazzA,
                        if (index == 0) TeachingType.TEACHER else TeachingType.LIFE_TEACHER,
                        september1,
                    ),
                )
            }

            val four = measure { queries.teachingsOf(clazzA) }

            println(
                "[查询计数] 本班 1 条段：SQL=${one.sqlStatements} 班级端口=${one.clazzCalls}；" +
                    "本班 4 条段：SQL=${four.sqlStatements} 班级端口=${four.clazzCalls}",
            )

            assertEquals(4, four.rows.size, "前置自检：此刻本班 4 条开放段")
            assertEquals(
                one.sqlStatements,
                four.sqlStatements,
                "本班任教段从 1 条增到 4 条后打库语句数变了（${one.sqlStatements} → ${four.sqlStatements}）：" +
                    "读侧出现了随行数增长的查询（N+1）",
            )
            assertEquals(
                one.clazzCalls,
                four.clazzCalls,
                "班级端口调用次数随任教段条数增长（${one.clazzCalls} → ${four.clazzCalls}）：存在性校验应当每次调用恰好一次",
            )
        }
    }

    /**
     * 绝对预算 + **行数**：一次调用恒 [CLAZZ_TEACHINGS_SQL_BUDGET] 条语句，
     * 取数那条的行数**恰好等于本班的开放任教段条数**（全表 5 条，本班 2 条）。
     *
     * 行级断言是本类存在的理由：把 `where t.clazzId = :clazzId` 写漏时，语句条数**照样是 1**，
     * 只有行数会从 2 变成 5。
     */
    @Test
    fun `语句条数与行数：一次调用 1 条 SQL，且只取本班的开放段`() {
        val headTeacher = onboard("张三")
        val teacher = onboard("王五")
        val other1 = onboard("钱七")
        val other2 = onboard("孙八")
        val other3 = onboard("周九")
        val released = onboard("李四")

        TenantContext.runWith(tenantA) {
            commands.handle(AssignTeachingCmd(headTeacher, clazzA, TeachingType.HEAD_TEACHER, september1))
            commands.handle(AssignTeachingCmd(teacher, clazzA, TeachingType.TEACHER, september1))
            commands.handle(AssignTeachingCmd(other1, clazzB, TeachingType.HEAD_TEACHER, september1))
            commands.handle(AssignTeachingCmd(other2, clazzB, TeachingType.TEACHER, september1))
            commands.handle(AssignTeachingCmd(other3, clazzB, TeachingType.LIFE_TEACHER, september1))
            // 已截断的段：`end_date is null` 若写漏，本班的行数会变成 3
            commands.handle(AssignTeachingCmd(released, clazzA, TeachingType.LIFE_TEACHER, september1))
            commands.handle(
                ReleaseTeachingCmd(released, clazzA, TeachingType.LIFE_TEACHER, releasedEndDate = LocalDate.of(2026, 9, 30)),
            )
        }

        val recorder = sqlRowCounting.recorder
        assertNotNull(recorder, "SqlRowCountPostProcessor 没有包装 dataSource —— 行级证据取不到，不要用别的手段绕过")
        recorder.clear()

        val measured = TenantContext.runWith(tenantA) { measure { queries.teachingsOf(clazzA) } }

        println("[查询计数] 班级任教名单一次调用：SQL=${measured.sqlStatements} 班级端口=${measured.clazzCalls}")
        val statements = recorder.statements
        println("[行级证据] 本次调用打出的语句（表 → 行数）：")
        statements.forEach { println("  ${it.rows} 行  ${it.sql.replace(Regex("\\s+"), " ").take(240)}") }

        assertEquals(
            listOf(headTeacher, teacher),
            measured.rows.map { it.employeeId },
            "前置自检：名单恰好是本班的两个开放段（已截断的那个不在里面）",
        )
        assertEquals(
            CLAZZ_TEACHINGS_SQL_BUDGET,
            measured.sqlStatements,
            "一次调用的语句条数超出预算：只有一条 tuple 投影取数（本模块的班级端口是内存替身，不发 SQL）",
        )
        assertEquals(CLAZZ_TEACHINGS_CLAZZ_PORT_BUDGET, measured.clazzCalls, "存在性校验应当恰好一次")

        // ── 行级证据 ──────────────────────────────────────────────────────────
        val employeeTable = "t_employee_$tenantA"
        assertEquals(1, statements.size, "一次调用只该有一条语句，实际：${statements.map { it.outerTable }}")

        val query = statements.single()
        assertEquals(employeeTable, query.outerTable, "取数语句的最外层表应是员工表（join 任课表在同一句里）")
        assertEquals(
            2,
            query.rows,
            "取数语句取回了 ${query.rows} 行，而不是本班的 2 行 —— " +
                "全表共 5 条开放段：行数偏大说明 `clazz_id = ?` 或 `end_date is null` 没生效。SQL=${query.sql}",
        )
        assertTrue(query.sql.lowercase().contains("join t_employee_teaching"), "应当是与任教段的同句 join：${query.sql}")

        // 空白统一后再比：Hibernate 生成的 SQL 里有换行与制表（`clazz_id\n\tAND` 形态），
        // 直接比 `clazz_id=?` 会假红（第一次就是这么红的）。
        val normalized = query.sql.replace(Regex("\\s+"), " ").lowercase()
        assertTrue(normalized.contains("t1_0.end_date is null"), "过滤条件里必须有 `end_date is null`：${query.sql}")
        assertTrue(normalized.contains("clazz_id = ?"), "过滤条件里必须有 `clazz_id = ?`：${query.sql}")
        assertTrue(normalized.contains("order by"), "裸行顺序可复现（order by e.id）：${query.sql}")
        assertTrue(
            normalized.contains("opt_deleted = 0"),
            "实体基类的软删过滤必须在（软删员工的开放段不得出现在名单里）：${query.sql}",
        )

        // 三个集合表**一条语句都没有**：元组投影不加载任何 @ElementCollection
        listOf(
            "t_employee_department_$tenantA",
            "t_employee_teaching_$tenantA",
            "t_employee_role_$tenantA",
        ).forEach { collectionTable ->
            assertTrue(
                statements.none { it.isCollectionOf(collectionTable) },
                "$collectionTable 出现了一条独立语句 —— 元组投影不该触发任何集合加载：" +
                    statements.map { it.sql },
            )
        }
    }

    /** 空名单也是 1 条语句 0 行：班级存在但没有开放段时**不发第二次查询**。 */
    @Test
    fun `空名单：1 条语句 0 行`() {
        onboard("张三")

        val recorder = sqlRowCounting.recorder
        assertNotNull(recorder)
        recorder.clear()

        val measured = TenantContext.runWith(tenantA) { measure { queries.teachingsOf(clazzA) } }

        assertTrue(measured.rows.isEmpty(), "前置自检：本班没有开放任教段")
        assertEquals(CLAZZ_TEACHINGS_SQL_BUDGET, measured.sqlStatements, "空名单也应当只发那一条取数语句")
        assertEquals(1, recorder.statements.size)
        assertEquals(0, recorder.statements.single().rows, "没有行可取时行数是 0")
    }

    // ── 夹具 ───────────────────────────────────────────────────────────────

    private data class Measurement(
        val sqlStatements: Long,
        val clazzCalls: Int,
        val rows: List<ClazzTeachingView>,
    )

    /** 计数窗口只覆盖被测的那一次调用（造数据的写入不混进来）。 */
    private fun measure(call: () -> List<ClazzTeachingView>): Measurement {
        val statistics = entityManagerFactory.unwrap(SessionFactoryImplementor::class.java).statistics
        clazzes.resetCounters()
        statistics.clear()
        // ⚠️ 顺序要紧：**先执行**再把两个计数读出来（写在 data class 的具名参数里会先求值）
        val rows = call()
        return Measurement(
            sqlStatements = statistics.prepareStatementCount,
            clazzCalls = clazzes.calls,
            rows = rows,
        )
    }

    private fun onboard(name: String): Long = TenantContext.runWith(tenantA) {
        commands.handle(
            OnboardEmployeeCmd(
                profile = EmployeeProfile(
                    name = name,
                    phone = nextPhone(),
                    onboardedAt = Instant.parse("2026-09-01T00:00:00Z"),
                ),
                unitId = campusA,
            ),
        ).aggregateId.toLong()
    }

    private fun nextPhone(): String = "1399999${(phoneSequence++).toString().padStart(4, '0')}"

    private companion object {
        /**
         * 一次 `teachingsOf(clazzId)` 的 SQL 预算（**实测**，见类 KDoc）：
         * 只有一条 tuple 投影取数；存在性校验走的是内存替身（不发 SQL）。
         */
        const val CLAZZ_TEACHINGS_SQL_BUDGET = 1L

        /** 跨上下文端口的调用预算：每次调用恰好一次 `clazzBriefs`。 */
        const val CLAZZ_TEACHINGS_CLAZZ_PORT_BUDGET = 1
    }
}
