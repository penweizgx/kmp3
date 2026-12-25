package com.kmpc.enrollment.it

import com.kmpc.contracts.security.CampusContext
import org.springframework.security.access.AccessDeniedException
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.enrollment.application.command.AssignStudentCmd
import com.kmpc.enrollment.application.command.AssignStudentResult
import com.kmpc.enrollment.application.command.ClazzMembershipCommandHandler
import com.kmpc.enrollment.application.command.DuplicateLeftHint
import com.kmpc.enrollment.application.command.EnrollmentCommandMeta
import com.kmpc.enrollment.application.command.LeaveSchoolCmd
import com.kmpc.enrollment.application.command.LeaveSchoolResult
import com.kmpc.enrollment.application.command.RegisterStudentCmd
import com.kmpc.enrollment.application.command.RegisterStudentResult
import com.kmpc.enrollment.application.command.RemoveStudentCmd
import com.kmpc.enrollment.application.command.RemoveStudentResult
import com.kmpc.enrollment.application.command.ReviseStudentCmd
import com.kmpc.enrollment.application.command.ReviseStudentResult
import com.kmpc.enrollment.application.command.StudentCommandHandler
import com.kmpc.enrollment.application.query.StudentPageRequest
import com.kmpc.enrollment.application.query.StudentPageView
import com.kmpc.enrollment.application.query.StudentQueryService
import com.kmpc.enrollment.domain.membership.ClazzMembershipClosedEvt
import com.kmpc.enrollment.domain.membership.MembershipNumbering
import com.kmpc.enrollment.domain.membership.MembershipType
import com.kmpc.enrollment.domain.student.Student
import com.kmpc.enrollment.domain.student.StudentLeftEvt
import com.kmpc.enrollment.domain.student.StudentListFilter
import com.kmpc.enrollment.domain.student.StudentNumbering
import com.kmpc.enrollment.domain.student.StudentRegisteredEvt
import com.kmpc.enrollment.domain.student.StudentRevisedEvt
import com.kmpc.enrollment.domain.student.StudentStatus
import com.kmpc.enrollment.infrastructure.outbox.EnrollmentEventTypeRegistrar
import com.kmpc.platform.outbox.codec.JacksonOutboxEventCodec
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
import org.springframework.context.annotation.Bean
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * enrollment S1（学生档案 / EC1 + 端点 47）的真实 MySQL 集成测试。
 *
 * 只覆盖"非真库 + 非真接线证伪不了"的性质：
 *
 * 1. **租户分表路由**：`t_student_<tenantId>` / `t_enrollment_command_<tenantId>` /
 *    `t_outbox_event_<tenantId>` 三张分表都按当前租户上下文落，A 读不到 B；
 * 2. **学籍号**：`租户号(7) + 序号(5)`，序号由 `p_seq_counter` 行锁发放，**直接插行/计数器回拨都不重号**；
 * 3. **commandId 幂等**：重复提交返回首次回执、只落一行、只发一条事件；`RESERVED` 未完成 ⇒ `90011`；
 * 4. **发件箱**：`StudentRegisteredEvt` 的类型已登记（编解码器解得出语义，而不是靠字符串 contains）；
 * 5. **守卫失败要整体回滚**：包括 `t_enrollment_command` 的幂等预留行（`p_seq_counter` 的推进同理）。
 *
 * 测试类放在 `com.kmpc.enrollment.it`（**不是**四层包内）是刻意的：包位置决定 Spring 的默认扫描范围，
 * 放进四层包里会让"测试自己扫到了什么"掩盖"`EnrollmentAutoConfiguration` 是否真的接上了"。
 *
 * 本类**不加 `@Transactional`**：清场走 `@BeforeEach` 的 `DELETE`（与 staffing/org 的 IT 一致）。
 * 加了事务会让 `@AfterEach` 里另开连接的清表等本用例未提交的行锁，表现为 10 分钟锁超时。
 */
@SpringBootTest(classes = [StudentIntegrationTest.TestApplication::class])
class StudentIntegrationTest {

    @SpringBootApplication
    @EntityScan("com.kmpc")
    @org.springframework.context.annotation.Import(AttendanceTransferTestConfiguration::class)
    class TestApplication {

        /**
         * 固定时钟：业务今天恒为 2026-10-10（Asia/Shanghai）。
         *
         * 覆盖 `EnrollmentAutoConfiguration.enrollmentClock` 的 `@ConditionalOnMissingBean(Clock::class)`，
         * 让"出生日期晚于今天被拒"这类用例不依赖运行日期。
         */
        @Bean
        fun itClock(): Clock = Clock.fixed(Instant.parse("2026-10-10T00:00:00Z"), ZoneOffset.UTC)

        /**
         * 班级查询端口替身：S2 起 `EnrollmentAutoConfiguration` 把 `ClazzQueryPort` 声明成
         * **必需外部依赖**（刻意不提供默认放行实现 ⇒ 缺它启动即失败）。本模块的 IT 不引 org
         * （真实组合由组合根 E2E 证明），因此在这里供给替身。本类（EC1/端点 47/48）用不到它，
         * 但上下文需要它存在。
         */
        @Bean
        fun itClazzQueryPort(): InMemoryClazzQueryPort = InMemoryClazzQueryPort()
    }

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var commands: StudentCommandHandler

    @Autowired private lateinit var queries: StudentQueryService

    /** 真实的事件编解码器：断言落在**事件语义**上，而不是 JSON 的书写形式。 */
    @Autowired private lateinit var outboxCodec: JacksonOutboxEventCodec

    /** EC5 离校要枚举并关闭全部开放归属 ⇒ 本类也要能入班（S4）。 */
    @Autowired private lateinit var membershipCommands: ClazzMembershipCommandHandler

    /** 班级事实替身（S2 起 `ClazzQueryPort` 是必需外部依赖；EC5 用它取班级生效结束日）。 */
    @Autowired private lateinit var clazzes: InMemoryClazzQueryPort

    private val campusId: Long = 9_000_501L

    private val clazzA: Long = 9_000_501L

    private val clazzB: Long = 9_000_502L

    private val sessionFrom: LocalDate = LocalDate.of(2026, 9, 1)

    /** 结束学期的最后一天：`endTermId` 非空时它就是班级在读期的上界。 */
    private val sessionEnd: LocalDate = LocalDate.of(2027, 2, 5)

    private val endTermId: Long = 9_000_000_200L

    private val tenantA: Long = TestTenants.ENROLLMENT_A

    private val tenantB: Long = TestTenants.ENROLLMENT_B

    /** 固定时钟下的业务今天（`Clock` 是 UTC 2026-10-10T00:00Z ⇒ 上海时间当天 08:00）。 */
    private val businessToday: LocalDate = LocalDate.of(2026, 10, 10)

    /** 命令携带的时间；它就是 `StudentRegisteredEvt.registeredAt` 的来源，因此可断言。 */
    private val requestedAt: Instant = Instant.parse("2026-10-10T02:00:00Z")

    @BeforeEach
    fun prepareSchema() {
        // 与生产"租户开通时按模版建分表"是同一条路径（ADR-0001）
        MySqlTestSupport.ensureTenantClones(dataSource, TestTables.ENROLLMENT_TEMPLATES, TestTables.enrollmentTenantIds())
        MySqlTestSupport.ensureTenantClones(
            dataSource,
            TestTables.OUTBOX_TENANT_TEMPLATES,
            TestTables.enrollmentTenantIds(),
        )
        // 清场用 DELETE（TRUNCATE 是 DDL，会隐式提交并破坏测试的事务语义）
        MySqlTestSupport.deleteAll(dataSource, TestTables.enrollmentAllTables())
        MySqlTestSupport.deleteAll(dataSource, outboxTables())
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))
        // 序号计数器必须清：否则第二次运行的学籍号从上次的号接着涨，而"1 号学生"正是本类要断言的
        MySqlTestSupport.deleteEnrollmentSequences(dataSource, TestTables.enrollmentTenantIds())
        // 班级替身是单例 Bean，跨用例共享 ⇒ 每个用例从"没有登记任何班级"开始
        clazzes.clear()
    }

    @AfterEach
    fun assertTemplatesEmpty() {
        TenantContext.clear()
        // 漏过租户改写的写入会落进模版表，被这条断言显式抓住（ADR-0004）
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TestTables.ENROLLMENT_TEMPLATES)
        MySqlTestSupport.deleteAll(dataSource, outboxTables())
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))
    }

    // ── 主链路：命令 → 分表 → 发件箱 ─────────────────────────────────────────

    @Test
    fun `建档写租户分表、事件进租户发件箱、学籍号是租户号拼序号`() {
        val result = register(name = "  小明  ", gender = " 男 ", birthDate = LocalDate.of(2020, 3, 1))

        // 学籍号形状：9000801 × 100000 + 1 = 900080100001
        assertEquals(StudentNumbering.studentId(tenantA, 1), result.studentId)
        assertEquals(900_080_100_001L, result.studentId)
        assertEquals(StudentStatus.ACTIVE, result.status)
        // 建档必带一位联系人（R11，增量二）⇒ 回执里 EE1 之后跟着建档时创建的那条的 EE8
        assertEquals(listOf("StudentRegisteredEvt", "GuardianContactAddedEvt"), result.eventTypes)
        assertNull(result.duplicateLeftHint)

        // 落库：姓名/性别已归一化；回执里的 version 就是库里的 opt_version（不是自己编的）
        assertEquals(
            "小明|男|2020-03-01|ACTIVE|${result.version}",
            studentRow(tenantA, result.studentId),
        )

        // 发件箱：类型已登记、负载可解码回事件对象
        // （逐字段断言，不比整个 data class：eventId/occurredAt 是发事件时生成的，
        //   测试无从预知；把不可预知的部分排除在断言之外，剩下的就是真正的契约）
        val payloads = tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_STUDENT_REGISTERED)
        assertEquals(1, payloads.size)
        val decoded = outboxCodec.decode(EnrollmentEventTypeRegistrar.NAME_STUDENT_REGISTERED, payloads.single())
        val registered = assertIs<StudentRegisteredEvt>(decoded)
        assertEquals(result.studentId, registered.studentId)
        assertEquals(tenantA, registered.tenantId)
        assertEquals("小明", registered.name)
        assertEquals("男", registered.gender)
        assertEquals(LocalDate.of(2020, 3, 1), registered.birthDate)
        assertEquals(requestedAt, registered.registeredAt)
        assertEquals(result.studentId.toString(), registered.aggregateId)

        // 另一个租户的分表里什么都没有（分表路由 + 租户隔离）
        assertEquals(0L, studentRows(tenantB))
        assertEquals(0L, MySqlTestSupport.count(dataSource, "t_enrollment_command_$tenantB"))
    }

    // ── commandId 幂等（EC1 的对外契约）─────────────────────────────────────

    @Test
    fun `同一 commandId 重复提交返回首次结果 只落一行一事件 不多发号`() {
        val commandId = UUID.randomUUID()

        val first = register(name = "小明", commandId = commandId)
        val second = register(name = "小明", commandId = commandId)

        assertEquals(first.studentId, second.studentId)
        assertEquals(first.version, second.version)
        assertEquals(first.eventTypes, second.eventTypes)
        assertEquals(1L, studentRows(tenantA))
        assertEquals(
            1,
            tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_STUDENT_REGISTERED).size,
            "重放不得再发一条事件",
        )

        // 幂等记录落 t_enrollment_command 且已 COMPLETED
        assertEquals(1L, MySqlTestSupport.count(dataSource, "t_enrollment_command_$tenantA"))
        assertEquals(
            listOf("COMPLETED"),
            MySqlTestSupport.queryStrings(dataSource, "SELECT command_status FROM t_enrollment_command_$tenantA"),
        )

        // 重放**不消耗**序号：下一个学生仍然是 2 号
        assertEquals(StudentNumbering.studentId(tenantA, 2), register(name = "小红").studentId)
    }

    @Test
    fun `同一 commandId 的预留未完成时 返回 90011 而不是重复执行`() {
        val commandId = UUID.randomUUID()
        // 手工造一个"正在处理"的预留行：模拟同一 commandId 的并发重入
        MySqlTestSupport.execute(
            dataSource,
            "INSERT INTO t_enrollment_command_$tenantA " +
                "(id, tenant_id, command_name, command_status, event_types, requested_at, " +
                "opt_created_at, opt_modified_at, opt_version, opt_deleted) " +
                "VALUES (UNHEX(REPLACE('$commandId', '-', '')), $tenantA, 'EC1_REGISTER_STUDENT', 'RESERVED', " +
                "'{\"eventTypes\":[]}', NOW(6), 0, 0, 0, 0)",
        )

        val error = assertFailsWith<BizException> { register(name = "小明", commandId = commandId) }

        assertEquals(ErrorCode.COMMAND_IDEMPOTENCY_CONFLICT, error.errorCode)
        assertEquals(0L, studentRows(tenantA), "冲突路径不得建出学籍")
    }

    @Test
    fun `并发同 commandId 时 不会建出两条学籍`() {
        val commandId = UUID.randomUUID()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)

        try {
            val futures = (1..2).map {
                pool.submit<Any> {
                    start.await()
                    asTenant(tenantA) {
                        try {
                            commands.handle(
                                RegisterStudentCmd(
                                    meta = metaOf(commandId, tenantA),
                                    name = "并发",
                                    gender = null,
                                    birthDate = null,
                                    guardians = testGuardians,
                                ),
                            )
                        } catch (e: BizException) {
                            e.errorCode
                        }
                    }
                }
            }
            start.countDown()
            val outcomes = futures.map { it.get(60, TimeUnit.SECONDS) }

            // 两种合法交错：后到者看到 COMPLETED（都成功、回执相同），
            // 或后到者在 flush 时撞主键（一条 90011）。**无论哪种都只能有一条学籍、一条事件**。
            val successes = outcomes.filterIsInstance<RegisterStudentResult>()
            assertTrue(successes.isNotEmpty(), "至少要有一条成功：$outcomes")
            assertTrue(successes.all { it.studentId == successes.first().studentId }, "成功回执必须指向同一条学籍")
            outcomes.filterIsInstance<ErrorCode>().forEach {
                assertEquals(ErrorCode.COMMAND_IDEMPOTENCY_CONFLICT, it)
            }

            assertEquals(1L, studentRows(tenantA))
            assertEquals(
                1,
                tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_STUDENT_REGISTERED).size,
            )
            assertEquals(1L, MySqlTestSupport.count(dataSource, "t_enrollment_command_$tenantA"))
        } finally {
            pool.shutdownNow()
        }
    }

    // ── 建档守卫：失败必须整体回滚 ─────────────────────────────────────────

    @Test
    fun `建档守卫失败返回 400 且幂等预留与序号推进一起回滚`() {
        val cases = listOf<Pair<String, () -> RegisterStudentResult>>(
            "姓名空白" to { register(name = "   ") },
            "姓名超长" to { register(name = "名".repeat(Student.MAX_NAME_LENGTH + 1)) },
            "性别超长" to { register(name = "小明", gender = "性".repeat(Student.MAX_GENDER_LENGTH + 1)) },
            "出生日期在业务今天之后" to { register(name = "小明", birthDate = businessToday.plusDays(1)) },
        )

        cases.forEach { (label, call) ->
            val error = assertFailsWith<BizException>(label) { call() }
            assertEquals(ErrorCode.PARAM_INVALID, error.errorCode, label)
        }

        assertEquals(0L, studentRows(tenantA), "守卫失败不能留下学籍行")
        assertEquals(
            0L,
            MySqlTestSupport.count(dataSource, "t_enrollment_command_$tenantA"),
            "失败的幂等预留必须随事务回滚（否则同一 commandId 会被永久判为 InFlight）",
        )
        assertEquals(
            0,
            tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_STUDENT_REGISTERED).size,
        )
    }

    // ── 同名同生日：合法，命中 LEFT 只提示 ─────────────────────────────────

    @Test
    fun `同名同生日不判重 命中已离校学籍只提示不拒绝 且发号会自愈`() {
        // 直接落一条已离校学籍：EC5（离校）要到 S4 才交付，本用例只是"造一个既成事实"。
        // 走裸 SQL 而不是 `students.save`：仓储的 `save` 在**事务内**才会 persist，
        // 这里没有事务（本类刻意不加 `@Transactional`），`persist` 会抛 TransactionRequiredException。
        val leftId = StudentNumbering.studentId(tenantA, 42)
        insertLeftStudent(tenantId = tenantA, studentId = leftId, name = "小明", birthDate = "2020-03-01")

        val result = register(name = "小明", birthDate = LocalDate.of(2020, 3, 1))

        assertTrue(result.studentId != leftId, "不判重：新建一条，而不是复用离校学籍")
        // 发号自愈：库里已有的 42 号把新号下限抬到 43（否则会撞主键）
        assertEquals(StudentNumbering.studentId(tenantA, 43), result.studentId)
        assertEquals(
            DuplicateLeftHint(studentId = leftId, name = "小明", birthDate = LocalDate.of(2020, 3, 1)),
            result.duplicateLeftHint,
        )
        assertEquals(2L, studentRows(tenantA))

        // 出生日期缺失 ⇒ 不查询、不提示（姓名不足以判定"同一个孩子"）
        assertNull(register(name = "小明", birthDate = null).duplicateLeftHint)
    }

    // ── 列表（端点 47 的读侧语义）──────────────────────────────────────────

    @Test
    fun `当前校区限定学籍计数未分班写入和回执且无头兼容旧档案`() {
        val commandId = UUID.randomUUID()
        register("待核档案")
        try {
            CampusContext.bind(campusId)
            val first = register("甲校学生", commandId = commandId)
            clazzes.putClazz(clazzId = clazzB, campusId = campusId + 1, name = "异校班", effectiveFromDate = sessionFrom)
            assertFailsWith<BizException> { assign(studentId = first.studentId, clazzId = clazzB) }
            CampusContext.clear()
            CampusContext.bind(campusId + 1)
            val second = register("乙校学生")
            assertFailsWith<AccessDeniedException> { register("甲校学生", commandId = commandId) }
            assertFailsWith<AccessDeniedException> { leave(first.studentId, businessToday) }
            val page = listStudents(StudentListFilter.of(null, null))
            assertEquals(1L, page.total)
            assertEquals(second.studentId, page.items.single().studentId)
            val pending = asTenant(tenantA) { queries.unassigned(null, StudentPageRequest(page = 1, size = 1)) }
            assertEquals(1L, pending.total)
            assertEquals(second.studentId, pending.items.single().studentId)
        } finally {
            CampusContext.clear()
        }
        assertEquals(3L, listStudents(StudentListFilter.of(null, null)).total)
    }

    @Test
    fun `列表缺省只看在读 关键字匹配姓名 强制本租户 并回显 asOfDate`() {
        register(name = "小明", birthDate = LocalDate.of(2020, 3, 1))
        register(name = "小红", birthDate = LocalDate.of(2021, 5, 2))
        register(name = "别家孩子", birthDate = null, tenantId = tenantB)
        insertLeftStudent(tenantId = tenantA, studentId = StudentNumbering.studentId(tenantA, 42), name = "已离校小明", birthDate = null)

        val page = listStudents(StudentListFilter.of(null, null))
        assertEquals(2L, page.total, "缺省是 ACTIVE：离校生不进默认列表")
        assertEquals(businessToday, page.asOfDate)
        assertEquals(listOf("小明", "小红"), page.items.map { it.name }, "缺省按 id 升序（建档顺序）")
        assertTrue(
            page.items.all { it.primaryClazzId == null && it.primaryClazzDisplayName == null },
            "这几个学生都还没有归属，主班两字段必须是 null（不是 0 或空串）",
        )

        val leftPage = listStudents(StudentListFilter.of(null, "LEFT"))
        assertEquals(1L, leftPage.total)
        assertEquals("已离校小明", leftPage.items.single().name)

        val keywordPage = listStudents(StudentListFilter.of("小明", null))
        assertEquals(1L, keywordPage.total, "关键字只匹配姓名；离校生不在默认状态里")
        assertEquals("小明", keywordPage.items.single().name)

        // 分页壳：total 是全量、items 是当页；越界页码给空页而不是报错
        // （`totalPages` 由控制器转成 `StudentPage` 时才有，见 `StudentApiTest` 的断言）
        val firstPage = listStudents(StudentListFilter.of(null, null), StudentPageRequest(page = 1, size = 1))
        assertEquals(2L, firstPage.total)
        assertEquals(1, firstPage.items.size)
        val outOfRange = listStudents(StudentListFilter.of(null, null), StudentPageRequest(page = 9, size = 20))
        assertTrue(outOfRange.items.isEmpty())
        assertEquals(2L, outOfRange.total)

        // 排序字段非法 ⇒ 400（解析先于 count，因此越界页码也拦得住）
        assertFailsWith<BizException> {
            listStudents(StudentListFilter.of(null, null), StudentPageRequest(page = 9, sort = listOf("phone")))
        }

        // 跨租户：A 看不到 B 的孩子
        assertEquals(0L, listStudents(StudentListFilter.of("别家", null)).total)
        assertEquals(1L, listStudents(StudentListFilter.of(null, null), tenantId = tenantB).total)
    }

    @Test
    fun `按学籍号精确查询命中单个学生 并回显他当前的性别与出生日期`() {
        val target = register(name = "小明", gender = "男", birthDate = LocalDate.of(2020, 3, 1))
        register(name = "小红", birthDate = LocalDate.of(2021, 5, 2))

        val page = listStudents(StudentListFilter.of(null, null, studentId = target.studentId))

        assertEquals(1L, page.total, "按学籍号查，total 只可能是 0 或 1")
        val item = page.items.single()
        assertEquals("小明", item.name)
        assertEquals("男", item.gender)
        assertEquals(LocalDate.of(2020, 3, 1), item.birthDate)
        assertEquals(StudentStatus.ACTIVE, item.status)
    }

    @Test
    fun `按学籍号精确查询时缺省状态不限 已离校学生也查得到`() {
        val target = register(name = "已离校小明", birthDate = LocalDate.of(2020, 3, 1))
        MySqlTestSupport.execute(
            dataSource,
            "UPDATE t_student_$tenantA SET status = 'LEFT' WHERE id = ${target.studentId}",
        )

        // 反证：不带 studentId 时缺省仍是 ACTIVE，同一个孩子在默认列表里查不到
        assertEquals(0L, listStudents(StudentListFilter.of(null, null)).total, "默认列表只看在读")

        // 详情页/深链在取数前无从预知该学生是否已离校：缺省不限，否则 LEFT 会被说成"不存在"
        val page = listStudents(StudentListFilter.of(null, null, studentId = target.studentId))
        assertEquals(1L, page.total)
        assertEquals("已离校小明", page.items.single().name)
        assertEquals(StudentStatus.LEFT, page.items.single().status)

        // 显式 status 与学籍号正交：两种情形都按显式值过滤
        assertEquals(0L, listStudents(StudentListFilter.of(null, "ACTIVE", studentId = target.studentId)).total)
        assertEquals(1L, listStudents(StudentListFilter.of(null, "LEFT", studentId = target.studentId)).total)
    }

    @Test
    fun `按学籍号精确查询不存在或非法形态一律空页 不报错`() {
        val existing = register(name = "小明")

        // 未发放的号（+1）与非法形态（不大于 0）都只是查不到：不新增错误码，也不是 500
        listOf(existing.studentId + 1, 0L, -1L).forEach { unknown ->
            val page = listStudents(StudentListFilter.of(null, null, studentId = unknown))
            assertTrue(page.items.isEmpty(), "studentId=$unknown 不该命中任何学生")
            assertEquals(0L, page.total, "studentId=$unknown 的空页 total 必须是 0")
        }
    }

    // ── 主班投影（端点 47）：读侧派生，不落库 ─────────────────────────────

    @Test
    fun `列表带出当前主班 展示名取自班级侧 辅助班不占主班`() {
        clazzes.putClazz(
            clazzId = clazzA,
            campusId = campusId,
            name = "太阳班",
            displayName = "中班·太阳班",
            effectiveFromDate = sessionFrom,
        )
        clazzes.putClazz(
            clazzId = clazzB,
            campusId = campusId,
            name = "月亮班",
            displayName = "中班·月亮班",
            effectiveFromDate = sessionFrom,
        )
        val assigned = register("有主班的")
        register("未分班的")
        val primary = assign(studentId = assigned.studentId, clazzId = clazzA)
        assign(studentId = assigned.studentId, clazzId = clazzB, type = MembershipType.AUXILIARY)

        val items = listStudents(StudentListFilter.of(null, null)).items.associateBy { it.name }

        assertEquals(clazzA, items.getValue("有主班的").primaryClazzId, "辅助班不得顶掉主班")
        assertEquals(
            "中班·太阳班",
            items.getValue("有主班的").primaryClazzDisplayName,
            "展示名取自 ClazzBrief.displayName（读侧派生），服务端不拼接",
        )
        assertNull(items.getValue("未分班的").primaryClazzId)
        assertNull(items.getValue("未分班的").primaryClazzDisplayName)

        // 投影是读侧派生：库里只有归属行可用，学生行上没有"主班"列可写
        assertEquals("PRIMARY|$clazzA|2026-09-01|null|0", membershipRow(tenantA, primary.membershipId))
        assertEquals("有主班的|<null>|2020-03-01|ACTIVE|0", studentRow(tenantA, assigned.studentId))
    }

    @Test
    fun `班级到期或关系被移出后 列表不再报当前主班`() {
        clazzes.putClazz(
            clazzId = clazzA,
            campusId = campusId,
            name = "太阳班",
            displayName = "中班·太阳班",
            effectiveFromDate = sessionFrom,
            effectiveToDate = sessionEnd,
        )
        val studentId = register("小明").studentId
        val primary = assign(studentId = studentId, clazzId = clazzA)
        fun currentPrimary(): Long? =
            listStudents(StudentListFilter.of(null, null, studentId = studentId)).items.single().primaryClazzId

        assertEquals(clazzA, currentPrimary())

        // 班级读完（asOfDate 落在班级生效结束日之后）⇒ "当前主班"不成立，即使关系还开着（未收口）
        clazzes.reviseSession(clazzId = clazzA, effectiveFromDate = sessionFrom, effectiveToDate = LocalDate.of(2026, 9, 30))
        assertNull(currentPrimary(), "班级已到期 ⇒ 不再是当前主班（派生口径含班级生效结束日）")
        assertEquals(
            "PRIMARY|$clazzA|2026-09-01|null|0",
            membershipRow(tenantA, primary.membershipId),
            "读侧判定不得改动事实（valid_to 仍是 null）",
        )

        // 关系被移出（结束日早于业务今天）⇒ 同理
        clazzes.reviseSession(clazzId = clazzA, effectiveFromDate = sessionFrom, effectiveToDate = sessionEnd)
        assertEquals(clazzA, currentPrimary())
        remove(primary.membershipId, validTo = businessToday.minusDays(1))
        assertNull(currentPrimary())
    }

    @Test
    fun `未分班查询先筛有效归属再分页且排除离校学生`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班", effectiveFromDate = sessionFrom)
        clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "月亮班", effectiveFromDate = sessionFrom)
        val assigned = register("小明").studentId
        assign(studentId = assigned, clazzId = clazzA)
        val first = register("小红").studentId
        val expired = register("小兰").studentId
        assign(studentId = expired, clazzId = clazzB)
        clazzes.reviseSession(clazzB, sessionFrom, businessToday.minusDays(1))
        val left = register("小华").studentId
        leave(left, businessToday)
        val pages = asTenant(tenantA) {
            (1..3).map { queries.unassigned("小", StudentPageRequest(page = it, size = 1)) }
        }
        assertEquals(listOf(2L, 2L, 2L), pages.map { it.total })
        assertEquals(listOf(first, expired), pages.flatMap { it.items }.map { it.studentId })
        assertEquals(businessToday, pages.first().asOfDate)
    }

    @Test
    fun `未分班按学号跨批次统计和分页`() {
        val rows = (1..201).joinToString(",") { sequence ->
            "(${StudentNumbering.studentId(tenantA, sequence)}, $tenantA, '跨批次学生', 'ACTIVE', 0, 0, 0, 0)"
        }
        MySqlTestSupport.execute(
            dataSource,
            "INSERT INTO t_student_$tenantA " +
                "(id, tenant_id, name, status, opt_created_at, opt_modified_at, opt_version, opt_deleted) VALUES $rows",
        )
        val last = asTenant(tenantA) { queries.unassigned(null, StudentPageRequest(page = 201, size = 1)) }
        assertEquals(201L, last.total)
        assertEquals(StudentNumbering.studentId(tenantA, 201), last.items.single().studentId)
    }

    @Test
    fun `同一学生出现多条有效主班时 列表返回 null 而不是任取一条`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班", effectiveFromDate = sessionFrom)
        clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "月亮班", effectiveFromDate = sessionFrom)
        val studentId = register("破损数据").studentId
        assign(studentId = studentId, clazzId = clazzA)

        // 第二条绕过写侧守卫裸插：不变量 ② 靠"写侧校验 + 学籍行加锁"而不是 DB 约束（Q3），
        // 因此这种破损状态在库里**能存在**——读侧必须答"答不上来"而不是任取一条
        insertMembershipRow(
            tenantId = tenantA,
            membershipId = MembershipNumbering.membershipId(tenantA, 2),
            studentId = studentId,
            membershipType = "PRIMARY",
            clazzId = clazzB,
        )

        val item = listStudents(StudentListFilter.of(null, null, studentId = studentId)).items.single()
        assertNull(item.primaryClazzId, "两条有效主班是数据破损，契约要求返回 null（并告警），不得任取一条")
        assertNull(item.primaryClazzDisplayName)
        val unassigned = asTenant(tenantA) { queries.unassigned(null, StudentPageRequest()) }
        assertEquals(0L, unassigned.total, "多条有效主班属于异常")
    }

    @Test
    fun `班级快照缺失时主班投影按未分班返回 不猜`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班", effectiveFromDate = sessionFrom)
        val studentId = register("小明").studentId
        assign(studentId = studentId, clazzId = clazzA)
        assertEquals(
            clazzA,
            listStudents(StudentListFilter.of(null, null, studentId = studentId)).items.single().primaryClazzId,
        )

        // 跨上下文事实消失（班级被逻辑删除）：宁可说"暂无当前主班"，也不拿归属行里的 clazzId 硬撑
        clazzes.removeClazz(clazzA)
        assertNull(
            listStudents(StudentListFilter.of(null, null, studentId = studentId)).items.single().primaryClazzId,
        )
        val unassigned = asTenant(tenantA) { queries.unassigned(null, StudentPageRequest()) }
        assertEquals(0L, unassigned.total, "班级快照缺失时无法确认未分班")
    }

    // ── 序号发放：计数器落后/缺失都要自愈 ──────────────────────────────────

    @Test
    fun `序号计数器回拨或被删时自愈 不重号`() {
        repeat(5) { register(name = "学生${it + 1}") }
        assertEquals(StudentNumbering.studentId(tenantA, 6), register(name = "第六个").studentId)

        // 人为回拨计数器：必须按"本租户已发放的最大序号"重新抬起来
        MySqlTestSupport.execute(
            dataSource,
            "UPDATE p_seq_counter SET next_val = 1 WHERE name = 'enrollment:student:$tenantA'",
        )
        assertEquals(StudentNumbering.studentId(tenantA, 7), register(name = "第七个").studentId)

        // 计数器整行被删（新建库/被清理）：同样自愈
        MySqlTestSupport.execute(dataSource, "DELETE FROM p_seq_counter WHERE name = 'enrollment:student:$tenantA'")
        assertEquals(StudentNumbering.studentId(tenantA, 8), register(name = "第八个").studentId)

        assertEquals(8L, studentRows(tenantA))
    }

    // ── EC5 离校（S4）：状态机终态 + 级联关闭全部开放归属 ──────────────────

    @Test
    fun `离校把学籍置 LEFT 并关闭全部开放归属 事件顺序 1 加 N`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班", effectiveFromDate = sessionFrom)
        clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "月亮班", effectiveFromDate = sessionFrom)
        val studentId = register("离校生").studentId
        val primary = assign(studentId = studentId, clazzId = clazzA)
        val auxiliary = assign(studentId = studentId, clazzId = clazzB, type = MembershipType.AUXILIARY)
        val leftDate = LocalDate.of(2026, 10, 15)
        val commandId = UUID.randomUUID()

        val result = leave(studentId = studentId, leftDate = leftDate, reason = "随家迁出", commandId = commandId)

        assertEquals(StudentStatus.LEFT, result.status)
        assertEquals(leftDate, result.leftDate)
        assertEquals(1L, result.version, "学籍行 0→1")
        assertEquals(
            listOf("StudentLeftEvt", "ClazzMembershipClosedEvt", "ClazzMembershipClosedEvt"),
            result.eventTypes,
            "EE2 排第一，随后每个被关闭的关系一条 EE5",
        )
        assertEquals(
            setOf(primary.membershipId, auxiliary.membershipId),
            result.closedMemberships.map { it.membershipId }.toSet(),
        )
        assertTrue(result.closedMemberships.all { it.validTo == leftDate })

        assertEquals("离校生|<null>|2020-03-01|LEFT|1", studentRow(tenantA, studentId))
        assertEquals("PRIMARY|$clazzA|2026-09-01|$leftDate|1", membershipRow(tenantA, primary.membershipId))
        assertEquals(
            "AUXILIARY|$clazzB|2026-09-01|$leftDate|1",
            membershipRow(tenantA, auxiliary.membershipId),
            "辅助班关系照关，类型不被改写",
        )

        // EE2：leftDate 是业务日、leftAt 是命令时刻
        val leftPayloads = tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_STUDENT_LEFT)
        assertEquals(1, leftPayloads.size)
        val leftEvent = assertIs<StudentLeftEvt>(
            outboxCodec.decode(EnrollmentEventTypeRegistrar.NAME_STUDENT_LEFT, leftPayloads.single()),
        )
        assertEquals(studentId, leftEvent.studentId)
        assertEquals(tenantA, leftEvent.tenantId)
        assertEquals(leftDate, leftEvent.leftDate)
        assertEquals("随家迁出", leftEvent.reason)
        assertEquals(requestedAt, leftEvent.leftAt)
        assertEquals(studentId.toString(), leftEvent.aggregateId)

        // EE5：validTo（业务日）与 closeDate（操作日）各自保留，reason 标明离校来源
        val closedPayloads = tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_CLOSED)
        assertEquals(2, closedPayloads.size)
        closedPayloads.forEach { payload ->
            val closedEvent = assertIs<ClazzMembershipClosedEvt>(
                outboxCodec.decode(EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_CLOSED, payload),
            )
            assertEquals(studentId, closedEvent.studentId)
            assertEquals(leftDate, closedEvent.validTo)
            assertEquals(businessToday, closedEvent.closeDate)
            assertEquals("离校关闭（原因为学生离校）：随家迁出", closedEvent.reason)
        }

        // EC5 走幂等预留：命令表 = 1 条 EC1 + 2 条 EC2 + 1 条 EC5
        assertEquals(4L, MySqlTestSupport.count(dataSource, "t_enrollment_command_$tenantA"))
    }

    @Test
    fun `离校上限取班级结束日与离校日较早者`() {
        clazzes.putClazz(
            clazzId = clazzA,
            campusId = campusId,
            name = "结束学期已定",
            endTermId = endTermId,
            effectiveFromDate = sessionFrom,
            effectiveToDate = sessionEnd,
        )
        clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "长期班", effectiveFromDate = sessionFrom)
        val studentId = register("毕业离校").studentId
        val bounded = assign(studentId = studentId, clazzId = clazzA)
        val unbounded = assign(studentId = studentId, clazzId = clazzB, type = MembershipType.AUXILIARY)

        val result = leave(studentId = studentId, leftDate = LocalDate.of(2027, 7, 1), reason = "毕业")

        assertEquals(
            sessionEnd,
            result.closedMemberships.single { it.membershipId == bounded.membershipId }.validTo,
            "班级先结束 ⇒ 取班级结束日",
        )
        assertEquals(
            LocalDate.of(2027, 7, 1),
            result.closedMemberships.single { it.membershipId == unbounded.membershipId }.validTo,
            "长期班没有上界 ⇒ 只受离校日约束",
        )
        assertEquals("PRIMARY|$clazzA|2026-09-01|$sessionEnd|1", membershipRow(tenantA, bounded.membershipId))
        assertEquals(
            "AUXILIARY|$clazzB|2026-09-01|2027-07-01|1",
            membershipRow(tenantA, unbounded.membershipId),
        )
    }

    @Test
    fun `已离校学生再离校一律 50004 同一 commandId 也是`() {
        val studentId = register("已离校").studentId
        val commandId = UUID.randomUUID()
        leave(studentId = studentId, leftDate = LocalDate.of(2026, 10, 15), reason = "第一次", commandId = commandId)
        val commandsAfterFirst = MySqlTestSupport.count(dataSource, "t_enrollment_command_$tenantA")

        val replay = assertFailsWith<BizException> {
            leave(
                studentId = studentId,
                leftDate = LocalDate.of(2026, 10, 15),
                reason = "第一次",
                commandId = commandId,
            )
        }
        val fresh = assertFailsWith<BizException> {
            leave(studentId = studentId, leftDate = LocalDate.of(2026, 10, 16), reason = "第二次")
        }

        assertEquals(ErrorCode.MEMBERSHIP_ALREADY_CLOSED, replay.errorCode)
        assertEquals(ErrorCode.MEMBERSHIP_ALREADY_CLOSED, fresh.errorCode, "终态是终态，与 commandId 是否重复无关")
        // 终态检查在幂等块**外**：重放连幂等预留都不占，命令表不增
        assertEquals(commandsAfterFirst, MySqlTestSupport.count(dataSource, "t_enrollment_command_$tenantA"))
        assertEquals(1, tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_STUDENT_LEFT).size)
        assertEquals("已离校|<null>|2020-03-01|LEFT|1", studentRow(tenantA, studentId))
    }

    @Test
    fun `开放归属生效日晚于离校日时 离校被拒并列出冲突`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "下学期班", effectiveFromDate = sessionFrom)
        val studentId = register("提前离校").studentId
        val future = assign(studentId = studentId, clazzId = clazzA, validFrom = LocalDate.of(2026, 12, 1))

        val error = assertFailsWith<BizException> {
            leave(studentId = studentId, leftDate = LocalDate.of(2026, 10, 15), reason = "提前离校")
        }

        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
        val message = error.message.orEmpty()
        assertTrue(message.contains("membershipId=${future.membershipId}"), message)
        assertTrue(message.contains("clazzId=$clazzA"), message)
        assertTrue(message.contains("validFrom=2026-12-01"), message)

        // 整条命令回滚：学籍没离校、关系仍开放、一条事件都没发、幂等预留也没留下
        assertEquals("ACTIVE", studentStatus(tenantA, studentId))
        assertEquals("PRIMARY|$clazzA|2026-12-01|null|0", membershipRow(tenantA, future.membershipId))
        assertEquals(0, tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_STUDENT_LEFT).size)
        assertEquals(0, tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_CLOSED).size)
        assertEquals(
            2L,
            MySqlTestSupport.count(dataSource, "t_enrollment_command_$tenantA"),
            "EC5 的幂等预留要随回滚一起消失（只剩 EC1 建档与 EC2 入班两条）",
        )
    }

    @Test
    fun `离校只关开放关系 已闭合关系与同班其他学生不受影响`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班", effectiveFromDate = sessionFrom)
        clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "月亮班", effectiveFromDate = sessionFrom)
        val leaving = register("离校生").studentId
        val staying = register("留下生").studentId
        val closedEarly = assign(studentId = leaving, clazzId = clazzB, type = MembershipType.AUXILIARY)
        remove(
            membershipId = closedEarly.membershipId,
            validTo = LocalDate.of(2026, 9, 30),
            reason = "提前结束",
            commandId = UUID.randomUUID(),
        )
        val open = assign(studentId = leaving, clazzId = clazzA)
        val other = assign(studentId = staying, clazzId = clazzA)

        // EC4 移出也会发 EE5 ⇒ 这里断言的是**增量**，不是总数
        val closedBefore = tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_CLOSED).size
        leave(studentId = leaving, leftDate = LocalDate.of(2026, 10, 15), reason = "离校")

        assertEquals(
            "AUXILIARY|$clazzB|2026-09-01|2026-09-30|1",
            membershipRow(tenantA, closedEarly.membershipId),
            "已闭合关系不被离校改写（闭合是终态）",
        )
        assertEquals("PRIMARY|$clazzA|2026-09-01|2026-10-15|1", membershipRow(tenantA, open.membershipId))
        assertEquals("PRIMARY|$clazzA|2026-09-01|null|0", membershipRow(tenantA, other.membershipId))
        assertEquals("ACTIVE", studentStatus(tenantA, staying), "同班其他学生不受影响")
        assertEquals(
            closedBefore + 1,
            tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_CLOSED).size,
            "离校只关那一条开放关系 ⇒ 只多出一条 EE5",
        )
    }

    // ── EC7 更正（端点 56，S5）───────────────────────────────────────────────

    @Test
    fun `更正把新值写进分表 发出可解码的 EE7 且回执给出改动清单`() {
        val studentId = register("小明", gender = "男").studentId
        assertEquals("小明|男|2020-03-01|ACTIVE|0", studentRow(tenantA, studentId))

        val result = revise(studentId = studentId, name = "  小红  ", gender = "女")

        assertEquals(listOf(Student.FIELD_NAME, Student.FIELD_GENDER), result.changedFields)
        assertEquals(listOf("StudentRevisedEvt"), result.eventTypes)
        assertEquals(1L, result.version, "更正走 UPDATE ⇒ opt_version 由 0 变 1")
        assertEquals("小红|女|2020-03-01|ACTIVE|1", studentRow(tenantA, studentId))

        val payloads = tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_STUDENT_REVISED)
        assertEquals(1, payloads.size)
        val revised = assertIs<StudentRevisedEvt>(
            outboxCodec.decode(EnrollmentEventTypeRegistrar.NAME_STUDENT_REVISED, payloads.single()),
        )
        assertEquals(studentId, revised.studentId)
        assertEquals(tenantA, revised.tenantId)
        assertEquals("小红", revised.name, "事件带的是更正后的全量值")
        assertEquals("女", revised.gender)
        assertEquals(LocalDate.of(2020, 3, 1), revised.birthDate)
        assertEquals("登记时写错了", revised.reason)
        assertEquals(listOf(Student.FIELD_NAME, Student.FIELD_GENDER), revised.changedFields)
        assertEquals(requestedAt, revised.revisedAt)
        assertEquals(studentId.toString(), revised.aggregateId)

        // 更正是"立即纠正"，不是"删除重建"：学籍只有一条、EE1 只有一条
        assertEquals(1L, studentRows(tenantA))
        assertEquals(1, tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_STUDENT_REGISTERED).size)
        // 另一个租户依然什么都看不到
        assertEquals(0L, studentRows(tenantB))
    }

    @Test
    fun `同一 commandId 重放更正返回首次回执与首次改动清单 只发一条事件`() {
        val studentId = register("小明").studentId
        val commandId = UUID.randomUUID()

        val first = revise(studentId = studentId, name = "小红", commandId = commandId)
        val second = revise(studentId = studentId, name = "小红", commandId = commandId)

        assertEquals(listOf(Student.FIELD_NAME), first.changedFields)
        assertEquals(
            first.changedFields,
            second.changedFields,
            "改动清单必须随首次回执一起落库，重放才读得出来（它无法从当前值重算）",
        )
        assertEquals(first.version, second.version)
        assertEquals(first.eventTypes, second.eventTypes)
        assertEquals("小红|<null>|2020-03-01|ACTIVE|1", studentRow(tenantA, studentId))
        assertEquals(
            1,
            tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_STUDENT_REVISED).size,
            "重放不得再发一条 EE7",
        )
        assertEquals(
            listOf("EC7_REVISE_STUDENT"),
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT command_name FROM t_enrollment_command_$tenantA WHERE command_name = 'EC7_REVISE_STUDENT'",
            ),
        )
    }

    @Test
    fun `更正没有产生实际变化时 400 加 90001 且整条命令回滚`() {
        val studentId = register("小明").studentId

        val error = assertFailsWith<BizException> { revise(studentId = studentId, name = "小明") }

        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
        assertTrue(error.message.orEmpty().contains("没有产生任何实际变化"), error.message.orEmpty())
        assertEquals("小明|<null>|2020-03-01|ACTIVE|0", studentRow(tenantA, studentId), "被拒绝的更正不改库")
        assertEquals(0, tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_STUDENT_REVISED).size)
        assertEquals(
            1L,
            MySqlTestSupport.count(dataSource, "t_enrollment_command_$tenantA"),
            "被拒绝的更正不留幂等预留行（只剩 EC1 那条）",
        )
    }

    @Test
    fun `已离校学生也能更正档案 状态保持 LEFT 且归属关系不受影响`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班", effectiveFromDate = sessionFrom)
        val studentId = register("小明").studentId
        val membership = assign(studentId = studentId, clazzId = clazzA)
        leave(studentId = studentId, leftDate = LocalDate.of(2026, 10, 15), reason = "离校")
        assertEquals("LEFT", studentStatus(tenantA, studentId))

        val result = revise(studentId = studentId, name = "小红")

        assertEquals(listOf(Student.FIELD_NAME), result.changedFields)
        assertEquals("小红|<null>|2020-03-01|LEFT|2", studentRow(tenantA, studentId))
        assertEquals("LEFT", studentStatus(tenantA, studentId), "更正不得把 LEFT 改回 ACTIVE")
        assertEquals(
            "PRIMARY|$clazzA|2026-09-01|2026-10-15|1",
            membershipRow(tenantA, membership.membershipId),
            "更正不触发任何级联：归属关系保持离校时写下的结束日",
        )
    }

    @Test
    fun `clearGender 与 clearBirthDate 才把列写空 未提供的列保持原值`() {
        val studentId = register("小明", gender = "男", birthDate = LocalDate.of(2020, 3, 1)).studentId
        assertEquals("小明|男|2020-03-01|ACTIVE|0", studentRow(tenantA, studentId))

        val clearedGender = revise(studentId = studentId, clearGender = true)

        assertEquals(listOf(Student.FIELD_GENDER), clearedGender.changedFields)
        assertEquals(
            "小明|<null>|2020-03-01|ACTIVE|1",
            studentRow(tenantA, studentId),
            "未提供 birthDate ⇒ 出生日期保持原值（清空必须显式 clearBirthDate）",
        )

        val clearedBirthDate = revise(studentId = studentId, clearBirthDate = true)

        assertEquals(listOf(Student.FIELD_BIRTH_DATE), clearedBirthDate.changedFields)
        assertEquals("小明|<null>|<null>|ACTIVE|2", studentRow(tenantA, studentId))
    }

    @Test
    fun `更正别的租户的学籍只能得到 50001 且不留痕`() {
        val studentId = register("小明").studentId

        val error = assertFailsWith<BizException> {
            revise(studentId = studentId, name = "小红", tenantId = tenantB)
        }

        assertEquals(ErrorCode.STUDENT_NOT_FOUND, error.errorCode)
        assertEquals("小明|<null>|2020-03-01|ACTIVE|0", studentRow(tenantA, studentId))
        assertEquals(0L, studentRows(tenantB))
    }

    // ── helpers ───────────────────────────────────────────────────────────

    private fun <T> asTenant(tenantId: Long, block: () -> T): T = TenantContext.runWith(tenantId) { block() }

    private fun metaOf(commandId: UUID, tenantId: Long): EnrollmentCommandMeta = EnrollmentCommandMeta(
        commandId = commandId,
        tenantId = tenantId,
        actorId = 0L,
        requestedAt = requestedAt,
    )

    private fun register(
        name: String,
        gender: String? = null,
        birthDate: LocalDate? = LocalDate.of(2020, 3, 1),
        tenantId: Long = tenantA,
        commandId: UUID = UUID.randomUUID(),
    ): RegisterStudentResult = asTenant(tenantId) {
        commands.handle(
            RegisterStudentCmd(
                meta = metaOf(commandId, tenantId),
                name = name,
                gender = gender,
                birthDate = birthDate,
                guardians = testGuardians,
            ),
        )
    }

    private fun listStudents(
        filter: StudentListFilter,
        request: StudentPageRequest = StudentPageRequest(),
        tenantId: Long = tenantA,
    ): StudentPageView = asTenant(tenantId) { queries.list(filter, request) }

    /** 入班（EC2）：EC5 的级联关闭需要真实的开放关系，所以这里走真命令而不是裸插行。 */
    private fun assign(
        studentId: Long,
        clazzId: Long,
        type: MembershipType = MembershipType.PRIMARY,
        validFrom: LocalDate = sessionFrom,
        tenantId: Long = tenantA,
    ): AssignStudentResult = asTenant(tenantId) {
        membershipCommands.handle(
            AssignStudentCmd(
                meta = metaOf(UUID.randomUUID(), tenantId),
                studentId = studentId,
                clazzId = clazzId,
                membershipType = type,
                validFrom = validFrom,
            ),
        )
    }

    /** 移出（EC4）：用来构造"已闭合的关系"，验证离校不会回头改写它。 */
    private fun remove(
        membershipId: Long,
        validTo: LocalDate,
        reason: String = "移出",
        tenantId: Long = tenantA,
        commandId: UUID = UUID.randomUUID(),
    ): RemoveStudentResult = asTenant(tenantId) {
        membershipCommands.handle(
            RemoveStudentCmd(
                meta = metaOf(commandId, tenantId),
                membershipId = membershipId,
                validTo = validTo,
                reason = reason,
            ),
        )
    }

    /** 更正（EC7）：`reason` 固定成断言里用到的文案，`commandId` 可指定用来验证幂等。 */
    private fun revise(
        studentId: Long,
        name: String? = null,
        gender: String? = null,
        birthDate: LocalDate? = null,
        clearGender: Boolean = false,
        clearBirthDate: Boolean = false,
        reason: String = "登记时写错了",
        tenantId: Long = tenantA,
        commandId: UUID = UUID.randomUUID(),
    ): ReviseStudentResult = asTenant(tenantId) {
        commands.handle(
            ReviseStudentCmd(
                meta = metaOf(commandId, tenantId),
                studentId = studentId,
                name = name,
                gender = gender,
                birthDate = birthDate,
                clearGender = clearGender,
                clearBirthDate = clearBirthDate,
                reason = reason,
            ),
        )
    }

    private fun leave(
        studentId: Long,
        leftDate: LocalDate,
        reason: String = "离校",
        tenantId: Long = tenantA,
        commandId: UUID = UUID.randomUUID(),
    ): LeaveSchoolResult = asTenant(tenantId) {
        commands.handle(
            LeaveSchoolCmd(
                meta = metaOf(commandId, tenantId),
                studentId = studentId,
                leftDate = leftDate,
                reason = reason,
            ),
        )
    }

    /** 一行归属的关键列：`类型|班级|生效日|结束日(null = 开放)|opt_version`。 */
    private fun membershipRow(tenantId: Long, membershipId: Long): String? =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT CONCAT_WS('|', membership_type, clazz_id, valid_from, COALESCE(valid_to, 'null'), opt_version) " +
                "FROM t_clazz_membership_$tenantId WHERE id = $membershipId",
        ).firstOrNull()

    private fun studentStatus(tenantId: Long, studentId: Long): String? =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT status FROM t_student_$tenantId WHERE id = $studentId",
        ).firstOrNull()

    private fun studentRows(tenantId: Long): Long = MySqlTestSupport.count(dataSource, "t_student_$tenantId")

    /** 一行学籍的**全部关键列**拼成一个字符串，便于一条断言覆盖整行。 */
    private fun studentRow(tenantId: Long, studentId: Long): String? =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT CONCAT_WS('|', name, COALESCE(gender, '<null>'), COALESCE(birth_date, '<null>'), status, opt_version) " +
                "FROM t_student_$tenantId WHERE id = $studentId",
        ).firstOrNull()

    /**
     * 直接落一条**已离校**学籍行。
     *
     * 为什么不用仓储：本类刻意不加 `@Transactional`（清场靠 `@BeforeEach` 的 DELETE，
     * 事务里清表会与未提交的行互相等锁），而 `JpaStudentRepository.save` 的新建分支走
     * `persist`，在无事务的线程上会抛 `TransactionRequiredException`。
     *
     * 为什么日期用字符串字面量：`MySqlTestSupport.execute(..., vararg params)` 的 KDoc
     * 明确写着"只用于非时间列"（时间列的绑定语义由 `hibernate.jdbc.time_zone` 决定），
     * 这里 `birth_date` 是 `DATE` 且值是测试常量，直接内联字面量最不容易失真。
     */
    private fun insertLeftStudent(tenantId: Long, studentId: Long, name: String, birthDate: String?) {
        val dateLiteral = birthDate?.let { "'$it'" } ?: "NULL"
        MySqlTestSupport.execute(
            dataSource,
            "INSERT INTO t_student_$tenantId " +
                "(id, tenant_id, name, gender, birth_date, status, opt_created_at, opt_modified_at, opt_version, opt_deleted) " +
                "VALUES ($studentId, $tenantId, '$name', NULL, $dateLiteral, 'LEFT', 0, 0, 0, 0)",
        )
    }

    /**
     * 裸插一行归属，绕过写侧守卫。
     *
     * 只用于**造数据破损**：不变量 ②（同一学生同一 PRIMARY 不重叠）是靠"写侧校验 + 学籍行加锁"
     * 而不是数据库约束（Q3），因此读侧必须对"库里真的有多条"这种状态有明确回答（`null` + 告警），
     * 而这个状态只能用裸插造出来。日期用字符串字面量（同 [insertLeftStudent]，`valid_from` 是 `DATE`）。
     */
    private fun insertMembershipRow(
        tenantId: Long,
        membershipId: Long,
        studentId: Long,
        membershipType: String,
        clazzId: Long,
    ) {
        MySqlTestSupport.execute(
            dataSource,
            "INSERT INTO t_clazz_membership_$tenantId " +
                "(id, tenant_id, student_id, clazz_id, membership_type, valid_from, valid_to, grade_override, " +
                "source_command_id, opt_created_at, opt_modified_at, opt_version, opt_deleted) " +
                "VALUES ($membershipId, $tenantId, $studentId, $clazzId, '$membershipType', '$sessionFrom', NULL, NULL, " +
                "'it-raw-$membershipId', 0, 0, 0, 0)",
        )
    }

    private fun tenantOutboxPayloads(tenantId: Long, eventType: String): List<String> =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT payload FROM t_outbox_event_$tenantId WHERE event_type = '$eventType'",
        )

    private fun outboxTables(): List<String> =
        TestTables.templatesWithClones(TestTables.OUTBOX_TENANT_TEMPLATES, TestTables.enrollmentTenantIds())
}
