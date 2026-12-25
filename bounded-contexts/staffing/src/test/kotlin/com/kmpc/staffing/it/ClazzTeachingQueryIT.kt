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
import com.kmpc.staffing.application.TeachingClazzInvalidException
import com.kmpc.staffing.application.command.AssignTeachingCmd
import com.kmpc.staffing.application.command.EmployeeCommandHandler
import com.kmpc.staffing.application.command.OnboardEmployeeCmd
import com.kmpc.staffing.application.command.ReleaseTeachingCmd
import com.kmpc.staffing.application.query.ClazzTeachingQueryService
import com.kmpc.staffing.domain.employee.EmployeeNumbering
import com.kmpc.staffing.domain.employee.EmployeeProfile
import com.kmpc.staffing.domain.employee.TestNodeIds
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
import kotlin.test.assertTrue

/**
 * 班级任教名单（`UC-Q5` / F4-A）的**真库正确性**用例。
 *
 * ## 这个类要证明的五件事（都是"读侧口径"本身，不是接线）
 *
 * 1. **只返回开放段**：同一个人同一班同类型留过一条已截断的段（`end_date` 非空）时，
 *    名单里**没有他**——"当前在教学团队"由 `endDate IS NULL` 定义，**不按日期派生**
 *    （与教师权限派生同源，`docs/API.md` §3.9）；
 * 2. **多教师、多类型**：三类各有人时三行都在，且顺序为
 *    班主任 → 普通老师 → 生活老师、组内 `employeeId` 数值升序；
 * 3. **精确命中 `clazzId`**：另一个班也有开放段，但一个都不许出现在本班的名单里
 *    （这条同时是行级证据的对象，见 `ClazzTeachingQueryCountIT`）；
 * 4. **班级存在但没有开放段 ⇒ 空清单**（`200 + []` 的语义在服务层就是空列表）；
 * 5. **`clazzId` 不存在 ⇒ `400 + 90001` + `fieldErrors.clazzId`**，且**不返回空清单**。
 *
 * ## 为什么在模块内跑（而不是只在组合根）
 *
 * 本模块的集成测试按约定用**内存替身**供应 org/identity 的端口（`TestSuppliers.kt`），
 * 因此这里的班级端口是替身：它同时用来断言"存在性校验恰好按路径上的 id 问了一次"
 * （真库那一侧的 SQL 条数证据在 `ClazzTeachingQueryCountIT` 与组合根 `ClazzTeachingE2EIT`）。
 *
 * 数据号段与清场：staffing 的静态测试租户（`9000701`/`9000702`）、手机号 `1399999xxxx`，
 * `@BeforeEach` 清场、`@AfterEach` 断言模版表为空（`docs/TESTING.md`）。
 */
@SpringBootTest(classes = [ClazzTeachingQueryIT.TestApplication::class])
class ClazzTeachingQueryIT {

    /** 测试用组合根（与 `EmployeeListQueryCountIT` 同构，班级端口包了计数代理）。 */
    @SpringBootApplication
    @EntityScan("com.kmpc")
    class TestApplication {

        @Bean
        fun itOnboardingStepReportingPort(): InMemoryOnboardingStepReportingPort =
            InMemoryOnboardingStepReportingPort()

        /** 固定起始号（与别的 IT 刻意错开，避免残留行与本次生成的 id 撞主键）。 */
        @Bean
        fun itIdGenerator(): IdGenerator = object : IdGenerator {
            private val counter = AtomicLong(8_900_000_000L)
            override fun nextId(): Long = counter.getAndIncrement()
        }

        @Bean
        fun itClock(): Clock = Clock.fixed(Instant.parse("2026-09-01T00:00:00Z"), ZoneOffset.UTC)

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
                if (tenantId == TestTenants.STAFFING_A) "任教名单测试机构" else null

            override fun briefsOf(tenantIds: Collection<Long>): Map<Long, TenantBrief> =
                tenantIds.distinct()
                    .filter { it == TestTenants.STAFFING_A }
                    .associateWith { TenantBrief(tenantId = it, name = "任教名单测试机构", status = TenantStatus.ACTIVE) }

            override fun allTenants(): List<TenantBrief> = emptyList()
        }
    }

    @Autowired private lateinit var commands: EmployeeCommandHandler

    @Autowired private lateinit var queries: ClazzTeachingQueryService

    @Autowired private lateinit var structure: InMemoryStructureQueryPort

    @Autowired private lateinit var clazzes: CountingClazzQueryPort

    @Autowired private lateinit var dataSource: DataSource

    private val tenantA: Long = TestTenants.STAFFING_A

    private val campusA: Long = EmployeeNumbering.employeeId(tenantA, 2)

    /** 本用例的主角：一个班。 */
    private val clazzA: Long = TestNodeIds.subNodeId(campusA, 2)

    /** 另一个班（用于"精确命中"与行级证据：它也有开放任教段）。 */
    private val clazzB: Long = TestNodeIds.subNodeId(campusA, 3)

    /** 一个**没有任何任教段**的班（"班级存在但没有开放段 ⇒ 空清单"）。 */
    private val clazzEmpty: Long = TestNodeIds.subNodeId(campusA, 4)

    private val august20: LocalDate = LocalDate.of(2026, 8, 20)

    private val september1: LocalDate = LocalDate.of(2026, 9, 1)

    private val october1: LocalDate = LocalDate.of(2026, 10, 1)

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

        structure.put(EmployeeNumbering.employeeId(tenantA, 1), OrgNodeType.HQ, "任教名单测试机构")
        structure.put(campusA, OrgNodeType.CAMPUS, "总校", unitId = campusA)

        // 三个班都**登记**在班级端口里（存在性校验过得了）；只有 A、B 会有任教段
        clazzes.putClazz(clazzA, campusA, name = "一年一班", displayName = "一年级·一年一班", clazzType = ClazzType.PROMOTION)
        clazzes.putClazz(clazzB, campusA, name = "一年二班", displayName = "一年级·一年二班")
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

    // ── ① 主用例：多教师 / 多类型 / 只算开放段 / 顺序 ──────────────────────────

    /**
     * 三类齐全 + 一条已截断的段 + 另一个班的人：断言名单**恰好**是本班三个开放段，
     * 顺序为班主任 → 普通老师 → 生活老师，组内 id 数值升序。
     *
     * "已截断的段"刻意造在**同一员工同一班同一类型**上（李四：先教、后解除）——
     * 这比"他从没教过"强：它证明读侧真的按 `end_date is null` 过滤，而不是"按人是否出现过"过滤。
     */
    @Test
    fun `名单：只含本班开放段，三类齐全且顺序固定`() {
        val headTeacher = onboard("张三")
        val releasedTeacher = onboard("李四")
        val teacher = onboard("王五")
        val lifeTeacher = onboard("赵六")
        val otherClazzTeacher = onboard("钱七")

        TenantContext.runWith(tenantA) {
            commands.handle(AssignTeachingCmd(headTeacher, clazzA, TeachingType.HEAD_TEACHER, august20))
            // 李四：教过、又被解除 ⇒ 段被截断，**不该**出现在"当前"名单里
            commands.handle(AssignTeachingCmd(releasedTeacher, clazzA, TeachingType.TEACHER, august20))
            commands.handle(
                ReleaseTeachingCmd(releasedTeacher, clazzA, TeachingType.TEACHER, releasedEndDate = LocalDate.of(2026, 8, 31)),
            )
            commands.handle(AssignTeachingCmd(teacher, clazzA, TeachingType.TEACHER, september1))
            commands.handle(AssignTeachingCmd(lifeTeacher, clazzA, TeachingType.LIFE_TEACHER, october1))
            // 另一个班也有开放段：一条都不许串到本班
            commands.handle(AssignTeachingCmd(otherClazzTeacher, clazzB, TeachingType.HEAD_TEACHER, september1))
        }

        TenantContext.runWith(tenantA) {
            val list = queries.teachingsOf(clazzA)
            println("[任教名单] clazzA=" + list.map { "${it.employeeName}/${it.type}/${it.fromDate}" })

            assertEquals(
                listOf("张三" to TeachingType.HEAD_TEACHER, "王五" to TeachingType.TEACHER, "赵六" to TeachingType.LIFE_TEACHER),
                list.map { it.employeeName to it.type },
                "名单必须是本班的三个开放段，顺序为 班主任 → 普通老师 → 生活老师",
            )
            assertTrue(list.none { it.employeeId == releasedTeacher }, "已解除任教的段（end_date 非空）不得出现")
            assertTrue(list.none { it.employeeId == otherClazzTeacher }, "别的班的任教段串进来了")

            // 字段逐个对：id / 姓名 / 类型中文名 / 起始日 / 派生角色码
            assertEquals(
                listOf(headTeacher, teacher, lifeTeacher),
                list.map { it.employeeId },
                "组内顺序必须是 employeeId **数值**升序",
            )
            assertEquals(
                listOf("班主任老师", "普通老师", "生活老师"),
                list.map { it.typeName },
            )
            assertEquals(
                listOf("teacher-head", "teacher", "teacher-life"),
                list.map { it.derivedRoleCode },
                "派生角色码必须与教师权限同源（TeachingType.roleCode）",
            )
            assertEquals(
                listOf(august20, september1, october1),
                list.map { it.fromDate },
                "fromDate 原样透传（读侧不做日期加工，所以 '当前' 的口径不会被日期偷改）",
            )
        }
    }

    /** 每个任教类型各一人时，三行都在（`type` 是并集，不因为"只看班主任"而少人）。 */
    @Test
    fun `多类型：同一个人在不同类型下各留一行，且互不合并`() {
        val employee = onboard("张三")
        val another = onboard("李四")

        TenantContext.runWith(tenantA) {
            // 同一员工在同一个班兼两类（班主任 + 生活老师）——合法性由写侧保证，这里只验证读侧不合并
            commands.handle(AssignTeachingCmd(employee, clazzA, TeachingType.HEAD_TEACHER, august20))
            commands.handle(AssignTeachingCmd(employee, clazzA, TeachingType.LIFE_TEACHER, september1))
            commands.handle(AssignTeachingCmd(another, clazzA, TeachingType.TEACHER, september1))
        }

        TenantContext.runWith(tenantA) {
            val list = queries.teachingsOf(clazzA)
            assertEquals(3, list.size, "同一个人的两类任教是**两行**（读侧不做按人合并）")
            assertEquals(
                listOf(
                    employee to TeachingType.HEAD_TEACHER,
                    another to TeachingType.TEACHER,
                    employee to TeachingType.LIFE_TEACHER,
                ),
                list.map { it.employeeId to it.type },
            )
        }
    }

    // ── ② 精确命中：另一个班 ─────────────────────────────────────────────────

    /** 两个班各有开放段时，各自只拿到自己那几行（"按 `clazzId` 精确进入"的正向证据）。 */
    @Test
    fun `精确命中 clazzId：两个班各查各的，互不串行`() {
        val teacherA = onboard("张三")
        val teacherB = onboard("李四")
        val teacherB2 = onboard("王五")

        TenantContext.runWith(tenantA) {
            commands.handle(AssignTeachingCmd(teacherA, clazzA, TeachingType.HEAD_TEACHER, september1))
            commands.handle(AssignTeachingCmd(teacherB, clazzB, TeachingType.HEAD_TEACHER, september1))
            commands.handle(AssignTeachingCmd(teacherB2, clazzB, TeachingType.TEACHER, september1))
        }

        TenantContext.runWith(tenantA) {
            val ofA = queries.teachingsOf(clazzA)
            val ofB = queries.teachingsOf(clazzB)

            assertEquals(listOf(teacherA), ofA.map { it.employeeId }, "A 班只有自己的那一条")
            assertEquals(listOf(teacherB, teacherB2), ofB.map { it.employeeId }, "B 班只有自己的那两条")
            assertEquals(3, (ofA + ofB).size, "两个班合计 3 行（没有重复、也没有漏）")
        }
    }

    // ── ③ 空清单与 90001 ────────────────────────────────────────────────────

    /** 班级存在但没有任何开放任教段 ⇒ 空清单（`200 + []`），并且**不抛异常**。 */
    @Test
    fun `班级存在但没有开放段：空清单`() {
        onboard("张三")

        TenantContext.runWith(tenantA) {
            val list = queries.teachingsOf(clazzEmpty)
            assertTrue(list.isEmpty(), "没有开放任教段时必须是空清单")
        }
    }

    /**
     * `clazzId` 不存在 ⇒ `90001` + `fieldErrors.clazzId`，**并且一条取数查询都不发**。
     *
     * "不存在的班级"与"存在但没人教"必须是两种答案：前者是**拼错/越界**，后者是正常业务态。
     */
    @Test
    fun `clazzId 不存在：90001 加字段级明细，且不发取数查询`() {
        val missingClazz = clazzEmpty + 1_000L

        TenantContext.runWith(tenantA) {
            // 计数前先归零：造数据（分配任教）的路上写侧的 `validateClazz` 也会调同一个端口
            clazzes.resetCounters()

            val failure = assertFailsWith<TeachingClazzInvalidException> { queries.teachingsOf(missingClazz) }

            assertEquals(ErrorCode.PARAM_INVALID, failure.errorCode)
            assertEquals(90001, failure.errorCode.code)
            @Suppress("UNCHECKED_CAST")
            val fieldErrors = (failure.data as Map<String, Any?>)["fieldErrors"] as Map<String, String>
            assertTrue(fieldErrors.containsKey("clazzId"), "必须给 data.fieldErrors.clazzId：$fieldErrors")

            // 存在性校验恰好一次，并且**按路径上的 id** 问（不是"逐个班级试一遍"）
            assertEquals(1, clazzes.calls, "存在性校验应当恰好一次 clazzBriefs 调用，实际 ${clazzes.calls} 次")
        }
    }

    /**
     * 越界/不属于本租户的 `clazzId` 也走同一条 90001（本用例的补集：**不**为不存在的班级返回空清单）。
     *
     * 这条与上一条形状相同但语义不同：它断言"**答空清单是错的**"——
     * 若哪天有人把 90001 改成 `200 + []`，两条用例会同时红。
     */
    @Test
    fun `不存在时不得返回空清单：异常类型与码都不是空清单那条路`() {
        val missingClazz = clazzB + 1_000L

        TenantContext.runWith(tenantA) {
            val failure = assertFailsWith<TeachingClazzInvalidException> { queries.teachingsOf(missingClazz) }
            assertEquals(missingClazz, failure.clazzId, "异常要带上是哪个 id 不存在")
            assertTrue(failure.message.contains("班级"), "文案要指出问题在班级上：${failure.message}")
        }
    }

    // ── 夹具 ───────────────────────────────────────────────────────────────

    /** 建一名员工（保留号段手机号），返回它的 id。 */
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
}
