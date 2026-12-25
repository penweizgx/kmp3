package com.kmpc.enrollment.it

import com.kmpc.contracts.port.AttendanceEnrollmentQueryPort
import com.kmpc.contracts.port.AttendanceTransferQueryPort
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.ClazzStatus
import com.kmpc.enrollment.application.command.AssignStudentCmd
import com.kmpc.enrollment.application.command.AssignStudentResult
import com.kmpc.enrollment.application.command.ClazzMembershipCommandHandler
import com.kmpc.enrollment.application.command.DEFAULT_EXPIRE_LIMIT
import com.kmpc.enrollment.application.command.EnrollmentCommandMeta
import com.kmpc.enrollment.application.command.EnrollmentCommandNames
import com.kmpc.enrollment.application.command.ExpireMembershipsCmd
import com.kmpc.enrollment.application.command.ExpireMembershipsResult
import com.kmpc.enrollment.application.command.ExpiredMembership
import com.kmpc.enrollment.application.command.LeaveSchoolCmd
import com.kmpc.enrollment.application.command.RegisterStudentCmd
import com.kmpc.enrollment.application.command.RegisterStudentResult
import com.kmpc.enrollment.application.command.RemoveStudentCmd
import com.kmpc.enrollment.application.command.RemoveStudentResult
import com.kmpc.enrollment.application.command.SkippedMembership
import com.kmpc.enrollment.application.command.StudentCommandHandler
import com.kmpc.enrollment.application.command.TransferStudentCmd
import com.kmpc.enrollment.application.command.TransferStudentResult
import com.kmpc.enrollment.domain.membership.ClazzMembershipClosedEvt
import com.kmpc.enrollment.domain.membership.ClazzMembershipExpiredEvt
import com.kmpc.enrollment.domain.membership.ClazzMembershipOpenedEvt
import com.kmpc.enrollment.domain.membership.ClazzMembershipTransferredEvt
import com.kmpc.enrollment.domain.membership.MembershipNumbering
import com.kmpc.enrollment.domain.membership.MembershipType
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
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * enrollment S2（班级归属 / EC2 入班 + 端点 49）的真实 MySQL 集成测试。
 *
 * 只覆盖"非真库 + 非真接线证伪不了"的性质：
 *
 * 1. **租户分表路由**：`t_clazz_membership_<tenantId>` / `t_enrollment_command_<tenantId>` /
 *    `t_outbox_event_<tenantId>` 都按当前租户上下文落，A 读不到 B；
 * 2. **归属序号**：`租户号(7) + 归属序号(5)`，与学生序号**计数器独立**（`p_seq_counter` 两支），
 *    计数器回拨/被清掉时从表里最大 id 自愈，不重号；
 * 3. **commandId 幂等**：重复提交返回首次回执、只落一行、只发一条事件、不重复发号；
 *    `RESERVED` 未完成 ⇒ `90011`；守卫失败时**幂等预留与序号一起回滚**（同 commandId 可重试成功）；
 * 4. **不变量 ②（同一学生同一 PRIMARY 时段不重叠）**：串行用例钉语义、
 *    **并发用例钉机制**（两个线程同时给同一学生入两个主班，恰一个成功、恰一条 EE3）；
 * 5. **守卫的错误码**：班级不存在 `20002`、已结班 `90001`、在读期 `90001`、
 *    学生不存在/已离校 `50001`、主班冲突 `50003`、同班重复 `90001`、容量 `90001`。
 *
 * ## 为什么继承能力用替身而不是真实 org
 *
 * 真实组合（`OhsPortAdapters` 供给 `ClazzQueryPort`）由组合根端到端 IT 证明；这里用
 * [InMemoryClazzQueryPort]（只回答事实、不含规则），失败时才能确定是 enrollment 的守卫错了。
 *
 * 本类**不加 `@Transactional`**（清场走 `@BeforeEach` 的 DELETE，与 S1/staffing/org 一致）。
 */
@SpringBootTest(classes = [MembershipIntegrationTest.TestApplication::class])
class MembershipIntegrationTest {

    @SpringBootApplication
    @EntityScan("com.kmpc")
    @org.springframework.context.annotation.Import(AttendanceTransferTestConfiguration::class)
    class TestApplication {

        /** 固定时钟：业务今天恒为 2026-10-10，让"在读期/容量"这类断言不依赖运行日期。 */
        @Bean
        fun itClock(): Clock = Clock.fixed(Instant.parse("2026-10-10T00:00:00Z"), ZoneOffset.UTC)

        /** 班级事实的替身（S2 起 `ClazzQueryPort` 是必需外部依赖）。 */
        @Bean
        fun itClazzQueryPort(): InMemoryClazzQueryPort = InMemoryClazzQueryPort()
    }

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var studentCommands: StudentCommandHandler

    @Autowired private lateinit var commands: ClazzMembershipCommandHandler

    @Autowired private lateinit var attendanceEnrollment: AttendanceEnrollmentQueryPort

    @Autowired private lateinit var attendanceTransfers: AttendanceTransferQueryPort

    @Autowired private lateinit var transactionTemplate: org.springframework.transaction.support.TransactionTemplate

    @Autowired private lateinit var clazzes: InMemoryClazzQueryPort

    @Autowired private lateinit var outboxCodec: JacksonOutboxEventCodec

    private val tenantA: Long = TestTenants.ENROLLMENT_A

    private val tenantB: Long = TestTenants.ENROLLMENT_B

    private val requestedAt: Instant = Instant.parse("2026-10-10T02:00:00Z")

    private val campusId: Long = 9_000_501L

    private val clazzA: Long = 9_000_501L

    private val clazzB: Long = 9_000_502L

    private val clazzC: Long = 9_000_503L

    private val sessionFrom: LocalDate = LocalDate.of(2026, 9, 1)

    /** 班级结束学期的最后一天（`effectiveToDate` 的投影值，也是到期收口要写入的 `valid_to`）。 */
    private val sessionEnd: LocalDate = LocalDate.of(2027, 2, 5)

    /** `endTermId` 非空即"结束学期已定"⇒ 参与到期收口（具体值无关，只要非空）。 */
    private val endTermId: Long = 9_000_000_200L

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

    // ── 1. 落库、分表、事件与回执 ─────────────────────────────────────────

    @Test
    fun `入班落库到本租户分表 回执带班级快照并发出归属打开事件`() {
        val studentId = register("小明").studentId
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班", displayName = "2026秋·太阳班")
        val commandId = UUID.randomUUID()

        val result = assign(studentId = studentId, clazzId = clazzA, commandId = commandId)

        assertEquals(
            MembershipNumbering.membershipId(tenantA, 1),
            result.membershipId,
            "归属序号从 1 起，与学生序号计数器无关",
        )
        assertEquals(studentId, result.studentId)
        assertEquals(clazzA, result.clazzId)
        assertEquals("2026秋·太阳班", result.clazzName, "班名是读侧派生的 displayName，不是归属自己存的列")
        assertEquals(campusId, result.campusId)
        assertEquals(MembershipType.PRIMARY, result.membershipType)
        assertEquals(sessionFrom, result.validFrom)
        assertNull(result.validTo, "新建归属于开放态：结束日必须原样下发 null")
        assertEquals(listOf(EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_OPENED), result.eventTypes)

        assertEquals(
            "PRIMARY|null|$commandId",
            membershipBriefRow(tenantA, result.membershipId),
            "行里落的结束日是 NULL、来源命令是本次 commandId",
        )
        assertEquals(1L, membershipRows(tenantA))
        assertEquals(0L, membershipRows(tenantB), "A 的归属不得落到 B 的分表")

        val payloads = tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_OPENED)
        val opened = assertIs<ClazzMembershipOpenedEvt>(
            outboxCodec.decode(EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_OPENED, payloads.single()),
        )
        assertEquals(result.membershipId, opened.membershipId)
        assertEquals(studentId, opened.studentId)
        assertEquals(tenantA, opened.tenantId)
        assertEquals(clazzA, opened.clazzId)
        assertEquals(MembershipType.PRIMARY, opened.membershipType)
        assertEquals(sessionFrom, opened.validFrom)
        assertEquals(result.membershipId.toString(), opened.aggregateId)
    }

    // ── 2. 幂等 ──────────────────────────────────────────────────────────

    @Test
    fun `同 commandId 重复提交返回首次回执 只落一行一条事件 不重复发号`() {
        val studentId = register("小明").studentId
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
        val commandId = UUID.randomUUID()

        val first = assign(studentId = studentId, clazzId = clazzA, commandId = commandId)
        // 首次成功之后把班级改成"已结班"：重放**不得**重新跑守卫
        // （否则"班级后来结班了"会让重放从成功变报错，而契约要求返回首次结果）。
        // 注意**不能**把班级整个删掉——班级快照的取数刻意留在幂等块外（取不到就 20002），
        // 这条差别见 `ClazzMembershipCommandHandler` 的 KDoc。
        clazzes.closeClazz(clazzA)

        val replay = assign(studentId = studentId, clazzId = clazzA, commandId = commandId)

        assertEquals(first, replay, "重放必须原样返回首次回执")
        assertEquals(1L, membershipRows(tenantA))
        assertEquals(
            1L,
            MySqlTestSupport.count(
                dataSource,
                "t_enrollment_command_$tenantA",
                "command_name = '${EnrollmentCommandNames.ASSIGN_STUDENT}'",
            ),
            "重放不得再写一条命令行（本租户的 EC1 建档行不计入）",
        )
        assertEquals(
            1,
            tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_OPENED).size,
        )
        assertEquals(2, nextMembershipSequenceFromCounter(tenantA), "计数器只应推进一次（下次发号是 2）")
    }

    @Test
    fun `同一 commandId 的预留行未完成时重入返回 90011`() {
        val studentId = register("小明").studentId
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
        val commandId = UUID.randomUUID()

        // 手工造一个"正在处理"的预留行：模拟同一 commandId 的并发重入
        MySqlTestSupport.execute(
            dataSource,
            "INSERT INTO t_enrollment_command_$tenantA " +
                "(id, tenant_id, command_name, command_status, event_types, requested_at, " +
                "opt_created_at, opt_modified_at, opt_version, opt_deleted) " +
                "VALUES (UNHEX(REPLACE('$commandId', '-', '')), $tenantA, 'EC2_ASSIGN_STUDENT', 'RESERVED', " +
                "'{\"eventTypes\":[]}', NOW(6), 0, 0, 0, 0)",
        )

        val error = assertFailsWith<BizException> {
            assign(studentId = studentId, clazzId = clazzA, commandId = commandId)
        }

        assertEquals(ErrorCode.COMMAND_IDEMPOTENCY_CONFLICT, error.errorCode)
        assertEquals(0L, membershipRows(tenantA), "冲突路径不得建出归属")
    }

    @Test
    fun `守卫失败时幂等预留与序号一起回滚 同 commandId 重试拿到同一个号`() {
        val studentId = register("小明").studentId
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班", capacity = 1)
        val commandId = UUID.randomUUID()

        // 先把容量占满（另一个学生），再让同一个 commandId 撞容量守卫
        val other = register("小红").studentId
        assign(studentId = other, clazzId = clazzA)

        val error = assertFailsWith<BizException> {
            assign(studentId = studentId, clazzId = clazzA, commandId = commandId)
        }
        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
        assertEquals(1L, membershipRows(tenantA), "被拒绝的命令不得留下归属")
        assertEquals(
            1L,
            MySqlTestSupport.count(
                dataSource,
                "t_enrollment_command_$tenantA",
                "command_name = '${EnrollmentCommandNames.ASSIGN_STUDENT}' and command_status = 'COMPLETED'",
            ),
            "被拒绝的命令不得留下 COMPLETED 幂等行（只有那条成功的 EC2）",
        )

        // 放开容量后用同一个 commandId 重试：必须成功，且序号是 2（前一次失败没有吃掉号）
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班", capacity = 2)
        val retried = assign(studentId = studentId, clazzId = clazzA, commandId = commandId)

        assertEquals(MembershipNumbering.membershipId(tenantA, 2), retried.membershipId)
    }

    // ── 3. 不变量 ②（主班不重叠）──────────────────────────────────────────

    @Test
    fun `同一学生同时段已有主班时 再次入主班被拒 50003 并指出冲突归属`() {
        val studentId = register("小明").studentId
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
        clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "月亮班")
        val first = assign(studentId = studentId, clazzId = clazzA)

        val error = assertFailsWith<BizException> { assign(studentId = studentId, clazzId = clazzB) }

        assertEquals(ErrorCode.PRIMARY_MEMBERSHIP_CONFLICT, error.errorCode)
        assertTrue(
            first.membershipId.toString() in error.message.orEmpty(),
            "报错必须指出冲突的那条归属（否则运维只能猜）：${error.message}",
        )
        assertEquals(1L, membershipRows(tenantA))
    }

    @Test
    fun `辅助班可以与主班重叠 但同一班级不得重复入班`() {
        val studentId = register("小明").studentId
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
        clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "美术班")
        assign(studentId = studentId, clazzId = clazzA, type = MembershipType.PRIMARY)

        val auxiliary = assign(studentId = studentId, clazzId = clazzB, type = MembershipType.AUXILIARY)
        assertEquals(MembershipType.AUXILIARY, auxiliary.membershipType)
        assertEquals(2L, membershipRows(tenantA))

        // 同一班级再来一条辅助班：重叠，拒（90001）
        val error = assertFailsWith<BizException> {
            assign(studentId = studentId, clazzId = clazzB, type = MembershipType.AUXILIARY)
        }
        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
        assertEquals(2L, membershipRows(tenantA))
    }

    @Test
    fun `并发给同一学生入两个主班时 恰一个成功恰一条归属一条事件`() {
        val studentId = register("小明").studentId
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
        clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "月亮班")

        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures = listOf(clazzA, clazzB).map { clazzId ->
                pool.submit<Any> {
                    start.await()
                    asTenant(tenantA) {
                        try {
                            commands.handle(
                                AssignStudentCmd(
                                    meta = metaOf(UUID.randomUUID(), tenantA),
                                    studentId = studentId,
                                    clazzId = clazzId,
                                    membershipType = MembershipType.PRIMARY,
                                    validFrom = sessionFrom,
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

            val successes = outcomes.filterIsInstance<AssignStudentResult>()
            assertEquals(1, successes.size, "恰一个成功，实际：$outcomes")
            outcomes.filterIsInstance<ErrorCode>().forEach {
                assertEquals(ErrorCode.PRIMARY_MEMBERSHIP_CONFLICT, it)
            }
            assertEquals(1L, membershipRows(tenantA))
            assertEquals(
                1,
                tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_OPENED).size,
            )
        } finally {
            pool.shutdownNow()
        }
    }

    // ── 4. 守卫：班级与学生 ──────────────────────────────────────────────

    @Test
    fun `班级不存在返回 20002 已结班返回 90001`() {
        val studentId = register("小明").studentId
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")

        val missing = assertFailsWith<BizException> { assign(studentId = studentId, clazzId = clazzB) }
        assertEquals(ErrorCode.CLAZZ_NOT_FOUND, missing.errorCode)

        clazzes.closeClazz(clazzA)
        val closed = assertFailsWith<BizException> { assign(studentId = studentId, clazzId = clazzA) }
        assertEquals(ErrorCode.PARAM_INVALID, closed.errorCode)
        assertTrue("已结班" in closed.message.orEmpty(), "报错要说清是结班，不是别的 90001：${closed.message}")
        assertEquals(0L, membershipRows(tenantA))
    }

    @Test
    fun `学生不存在或已离校 一律 50001`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")

        val unknown = assertFailsWith<BizException> { assign(studentId = 9_000_801_999_999L, clazzId = clazzA) }
        assertEquals(ErrorCode.STUDENT_NOT_FOUND, unknown.errorCode)

        val leftId = 9_000_801_000_123L
        insertLeftStudent(tenantA, leftId, "已离校", "2020-03-01")
        val left = assertFailsWith<BizException> { assign(studentId = leftId, clazzId = clazzA) }
        assertEquals(ErrorCode.STUDENT_NOT_FOUND, left.errorCode)

        assertEquals(0L, membershipRows(tenantA))
    }

    // ── 5. 守卫：在读期（G13）与容量（G15）────────────────────────────────

    @Test
    fun `入班日期必须落在在读期内 结束学期未定时无上界 缺起始日 fail-closed`() {
        val studentId = register("小明").studentId
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")

        // 早于在读期：拒
        val tooEarly = assertFailsWith<BizException> {
            assign(studentId = studentId, clazzId = clazzA, validFrom = sessionFrom.minusDays(1))
        }
        assertEquals(ErrorCode.PARAM_INVALID, tooEarly.errorCode)

        // endTermId 为空 ⇒ effectiveToDate 为空 ⇒ 无上界（不是"没结束日就不能入班"）
        val farFuture = assign(studentId = studentId, clazzId = clazzA, validFrom = LocalDate.of(2030, 9, 1))
        assertEquals(LocalDate.of(2030, 9, 1), farFuture.validFrom)

        // 结束学期定下后，晚于结束日：拒
        clazzes.reviseSession(clazzA, sessionFrom, InMemoryClazzQueryPort.PLACEHOLDER_EFFECTIVE_TO)
        val tooLate = assertFailsWith<BizException> {
            assign(
                studentId = studentId,
                clazzId = clazzA,
                validFrom = InMemoryClazzQueryPort.PLACEHOLDER_EFFECTIVE_TO.plusDays(1),
            )
        }
        assertEquals(ErrorCode.PARAM_INVALID, tooLate.errorCode)

        // 读不出起始日 ⇒ fail-closed（无法证明合法就不放行）
        clazzes.reviseSession(clazzA, null, null)
        val undecidable = assertFailsWith<BizException> { assign(studentId = studentId, clazzId = clazzA) }
        assertEquals(ErrorCode.PARAM_INVALID, undecidable.errorCode)
        assertEquals(1L, membershipRows(tenantA), "只有那条无上界的入班应落库")
    }

    @Test
    fun `容量已满被拒 且同一班级的重复归属只算一个人头`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班", capacity = 2)
        val first = register("小明").studentId
        val second = register("小红").studentId
        val third = register("小刚").studentId

        // 直接落两条属于**同一个学生**的重叠归属（主班 + 辅助班）。契约禁止应用层造出这种状态
        // （同班不得重复重叠），但库里可能有历史/手工数据，因此容量口径必须是
        // `count(distinct studentId)` 而不是 `count(*)`。
        insertMembershipRow(tenantA, MembershipNumbering.membershipId(tenantA, 501), first, "PRIMARY")
        insertMembershipRow(tenantA, MembershipNumbering.membershipId(tenantA, 502), first, "AUXILIARY")

        // 一个人头已占 ⇒ 第二个学生进来时 1 + 1 <= 2 放行
        // （若按行数算就是 2 + 1 = 3 > 2，会把这一条误拒——这正是本用例要钉住的差别）
        assign(studentId = second, clazzId = clazzA)

        val full = assertFailsWith<BizException> { assign(studentId = third, clazzId = clazzA) }
        assertEquals(ErrorCode.PARAM_INVALID, full.errorCode)
        assertTrue("容量" in full.message.orEmpty(), "报错要说清是容量：${full.message}")
        assertEquals(3L, membershipRows(tenantA))
    }

    // ── 6. 序号 ──────────────────────────────────────────────────────────

    @Test
    fun `归属序号与学生序号计数器独立 且计数器落后时从最大 id 自愈`() {
        val studentId = register("小明").studentId
        val secondStudentId = register("小红").studentId
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")

        val first = assign(studentId = studentId, clazzId = clazzA)
        val second = assign(studentId = secondStudentId, clazzId = clazzA)
        assertEquals(1, MembershipNumbering.membershipSequenceOf(first.membershipId))
        assertEquals(2, MembershipNumbering.membershipSequenceOf(second.membershipId))

        // 两支计数器互不影响：学生序号已经发到 2，归属序号也是 2（各自计数）
        assertEquals(
            2,
            MembershipNumbering.membershipSequenceOf(second.membershipId),
            "归属序号不因学生序号推进而漂移",
        )

        // 把计数器回拨（模拟被清掉/从备份恢复）⇒ 下次发号必须接着表里的最大 id，不重号
        MySqlTestSupport.execute(
            dataSource,
            "UPDATE p_seq_counter SET next_val = 1 WHERE name = 'enrollment:membership:$tenantA'",
        )
        val third = register("小刚").studentId
        val thirdMembership = assign(studentId = third, clazzId = clazzA)

        assertEquals(
            3,
            MembershipNumbering.membershipSequenceOf(thirdMembership.membershipId),
            "计数器落后时必须从 max(id) 自愈，否则会重复发号并静默覆盖既有归属",
        )
    }

    // ── 7. EC3 调班（端点 50）────────────────────────────────────────────

    @Test
    fun `考勤主班区间保留调班和离校历史并排除同期辅助班`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "原班")
        clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "新班")
        clazzes.putClazz(clazzId = clazzC, campusId = campusId, name = "辅助班")
        val studentId = register("小雨").studentId
        val original = assign(studentId, clazzA)
        assign(studentId, clazzC, MembershipType.AUXILIARY)
        val monthStart = LocalDate.of(2026, 10, 1)
        val monthEnd = LocalDate.of(2026, 10, 31)
        val transferDate = LocalDate.of(2026, 10, 5)
        val leaveDate = LocalDate.of(2026, 10, 9)
        transfer(original.membershipId, studentId, clazzA, clazzB, transferDate)
        val otherTenantStudent = register("其他校区学生", tenantId = tenantB).studentId
        assign(otherTenantStudent, clazzA, tenantId = tenantB)

        asTenant(tenantA) {
            studentCommands.handle(
                LeaveSchoolCmd(
                    meta = metaOf(UUID.randomUUID(), tenantA),
                    studentId = studentId,
                    leftDate = leaveDate,
                    reason = "离校",
                ),
            )
            val intervals = attendanceEnrollment.primaryMembershipsForStudent(studentId, monthStart, monthEnd)
            assertEquals(listOf(clazzA, clazzB), intervals.map { it.clazzId })
            assertEquals(listOf(monthStart, transferDate), intervals.map { it.effectiveFrom })
            assertEquals(listOf(transferDate.minusDays(1), leaveDate), intervals.map { it.effectiveTo })
            assertEquals(sessionFrom, intervals.first().membershipFrom)
            assertEquals(
                listOf(studentId),
                attendanceEnrollment.primaryMembershipsForClazz(clazzA, monthStart, monthEnd).map { it.studentId },
            )
            assertTrue(attendanceEnrollment.primaryMembershipsForClazz(clazzC, monthStart, monthEnd).isEmpty())
            assertTrue(attendanceEnrollment.studentExists(studentId))
            assertFalse(attendanceEnrollment.studentExists(otherTenantStudent))
        }
    }

    @Test
    fun `考勤主班按班级在读期闭区间截断并保留已结班历史`() {
        putSessionClazz(clazzA)
        val studentId = register("小雪").studentId
        assign(studentId, clazzA)
        clazzes.putClazz(
            clazzId = clazzA,
            campusId = campusId,
            name = "已结班",
            status = ClazzStatus.CLOSED,
            endTermId = endTermId,
            effectiveFromDate = sessionFrom,
            effectiveToDate = sessionEnd,
        )
        asTenant(tenantA) {
            val only = attendanceEnrollment.primaryMembershipsForClazz(clazzA, sessionEnd, sessionEnd.plusDays(1)).single()
            assertEquals(sessionEnd, only.effectiveFrom)
            assertEquals(sessionEnd, only.effectiveTo)
            assertNull(only.membershipTo)
            val nextDay = sessionEnd.plusDays(1)
            assertTrue(attendanceEnrollment.primaryMembershipsForClazz(clazzA, nextDay, nextDay).isEmpty())
        }
    }

    @Test
    fun `学生考勤历史拒绝跨班重叠的主班区间`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "主班一")
        clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "主班二")
        val studentId = register("小羽").studentId
        assign(studentId, clazzA)
        insertMembershipRow(tenantA, MembershipNumbering.membershipId(tenantA, 99), studentId, "PRIMARY", clazzB)

        asTenant(tenantA) {
            assertFailsWith<IllegalStateException> {
                attendanceEnrollment.primaryMembershipsForStudent(studentId, sessionFrom, sessionFrom)
            }
        }
    }

    @Test
    fun `调班关闭源关系并打开目标关系 恰一条 EE4 不发 EE5`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
        clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "月亮班")
        val studentId = register("小明").studentId
        val source = assign(
            studentId = studentId,
            clazzId = clazzA,
            type = MembershipType.PRIMARY,
            validFrom = sessionFrom,
        )

        val result = transfer(
            membershipId = source.membershipId,
            studentId = studentId,
            fromClazzId = clazzA,
            toClazzId = clazzB,
            effectiveFrom = LocalDate.of(2026, 10, 1),
        )

        assertEquals(source.membershipId, result.sourceMembershipId)
        assertEquals(LocalDate.of(2026, 9, 30), result.sourceValidTo, "源结束日 = 生效日 − 1 天")
        assertEquals(LocalDate.of(2026, 10, 1), result.targetValidFrom)
        assertEquals(MembershipType.PRIMARY, result.membershipType, "类型继承源关系")
        assertEquals(0L, result.version, "目标关系是新建行 ⇒ opt_version = 0")
        assertEquals(
            listOf(EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_TRANSFERRED),
            result.eventTypes,
        )

        // 两条事实，同一事务：源闭合 + 目标开放
        assertEquals("PRIMARY|$clazzA|2026-09-01|2026-09-30", membershipRow(tenantA, source.membershipId))
        assertEquals(
            "PRIMARY|$clazzB|2026-10-01|null",
            membershipRow(tenantA, result.targetMembershipId),
            "目标关系从生效日起开放",
        )
        assertEquals(2L, membershipRows(tenantA), "只多一条关系，没有把源关系删掉")
        assertEquals(MembershipNumbering.membershipId(tenantA, 2), result.targetMembershipId)

        val transferred = assertIs<ClazzMembershipTransferredEvt>(
            outboxCodec.decode(
                EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_TRANSFERRED,
                tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_TRANSFERRED).single(),
            ),
        )
        assertEquals(source.membershipId, transferred.fromMembershipId)
        assertEquals(result.targetMembershipId, transferred.toMembershipId)
        assertEquals(studentId, transferred.studentId)
        assertEquals(tenantA, transferred.tenantId)
        assertEquals(clazzA, transferred.fromClazzId)
        assertEquals(clazzB, transferred.toClazzId)
        assertEquals(LocalDate.of(2026, 10, 1), transferred.effectiveFrom)
        assertEquals("调班", transferred.reason)
        assertEquals(result.targetMembershipId.toString(), transferred.aggregateId)

        assertTrue(
            tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_CLOSED).isEmpty(),
            "源关系的关闭不得单独发 EE5：只有一条 EE4",
        )
    }

    @Test
    fun `辅助班调班后仍是辅助班 不会变成主班`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
        clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "月亮班")
        val studentId = register("小明").studentId
        val source = assign(
            studentId = studentId,
            clazzId = clazzA,
            type = MembershipType.AUXILIARY,
            validFrom = sessionFrom,
        )

        val result = transfer(
            membershipId = source.membershipId,
            studentId = studentId,
            fromClazzId = clazzA,
            toClazzId = clazzB,
            effectiveFrom = LocalDate.of(2026, 10, 1),
        )

        assertEquals(MembershipType.AUXILIARY, result.membershipType)
        assertEquals("AUXILIARY|$clazzB|2026-10-01|null", membershipRow(tenantA, result.targetMembershipId))
    }

    @Test
    fun `同 commandId 重放调班返回首次回执 不重复发号`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
        clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "月亮班")
        val studentId = register("小明").studentId
        val source = assign(studentId = studentId, clazzId = clazzA, validFrom = sessionFrom)
        val commandId = UUID.randomUUID()

        val first = transfer(
            membershipId = source.membershipId,
            studentId = studentId,
            fromClazzId = clazzA,
            toClazzId = clazzB,
            effectiveFrom = LocalDate.of(2026, 10, 1),
            commandId = commandId,
        )
        // 重放：源关系此刻**已经闭合**，回执靠块外的普通读快照重建（类型/两个锚点不随时间变化）
        val replay = transfer(
            membershipId = source.membershipId,
            studentId = studentId,
            fromClazzId = clazzA,
            toClazzId = clazzB,
            effectiveFrom = LocalDate.of(2026, 10, 1),
            commandId = commandId,
        )

        assertEquals(first, replay, "重放必须原样返回首次回执")
        assertEquals(2L, membershipRows(tenantA), "重放不得再开第三条关系")
        val links = asTenant(tenantA) {
            attendanceTransfers.transfersForStudent(studentId, LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31))
        }
        assertEquals(listOf(source.membershipId), links.map { it.fromMembershipId })
        assertEquals(listOf(first.targetMembershipId), links.map { it.toMembershipId })
        assertTrue(asTenant(tenantB) {
            attendanceTransfers.transfersForStudent(studentId, LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31))
        }.isEmpty())
    }

    @Test
    fun `真实转班来源随事务回滚且多跳后续保存不丢失来源`() {
        listOf(clazzA, clazzB, clazzC).forEach { clazzes.putClazz(clazzId = it, campusId = campusId, name = "班$it") }
        val studentId = register("来源回归").studentId
        val source = assign(studentId, clazzA)
        val commandId = UUID.randomUUID()
        asTenant(tenantA) {
            assertFailsWith<IllegalStateException> {
                transactionTemplate.execute {
                    transfer(source.membershipId, studentId, clazzA, clazzB, LocalDate.of(2026, 10, 5), commandId = commandId)
                    error("模拟提交前失败")
                }
            }
            assertEquals(1L, membershipRows(tenantA))
            assertTrue(attendanceTransfers.transfersForStudent(studentId, LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31)).isEmpty())
            val first = transfer(source.membershipId, studentId, clazzA, clazzB, LocalDate.of(2026, 10, 5), commandId = commandId)
            val second = transfer(first.targetMembershipId, studentId, clazzB, clazzC, LocalDate.of(2026, 10, 10))
            val links = attendanceTransfers.transfersForStudent(studentId, LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31))
            assertEquals(listOf(source.membershipId, first.targetMembershipId), links.map { it.fromMembershipId })
            assertEquals(listOf(first.targetMembershipId, second.targetMembershipId), links.map { it.toMembershipId })
            assertEquals(2, tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_TRANSFERRED).size)
        }
    }

    @Test
    fun `调班守卫 源班等于目标班 目标班不存在 已结班 一律拒绝`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
        val studentId = register("小明").studentId
        val source = assign(studentId = studentId, clazzId = clazzA, validFrom = sessionFrom)
        val effectiveFrom = LocalDate.of(2026, 10, 1)

        val sameClazz = assertFailsWith<BizException> {
            transfer(source.membershipId, studentId, clazzA, clazzA, effectiveFrom)
        }
        assertEquals(ErrorCode.PARAM_INVALID, sameClazz.errorCode, "源班 = 目标班不是续期")

        val missing = assertFailsWith<BizException> {
            transfer(source.membershipId, studentId, clazzA, 7409999L, effectiveFrom)
        }
        assertEquals(ErrorCode.CLAZZ_NOT_FOUND, missing.errorCode)

        clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "月亮班")
        clazzes.closeClazz(clazzB)
        val closed = assertFailsWith<BizException> {
            transfer(source.membershipId, studentId, clazzA, clazzB, effectiveFrom)
        }
        assertEquals(ErrorCode.PARAM_INVALID, closed.errorCode)

        // 三次拒绝都不得留下痕迹
        assertEquals("PRIMARY|$clazzA|2026-09-01|null", membershipRow(tenantA, source.membershipId))
        assertEquals(1L, membershipRows(tenantA))
    }

    @Test
    fun `调班的两个锚点必须指向同一条归属 否则 50002`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
        clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "月亮班")
        val studentId = register("小明").studentId
        val source = assign(studentId = studentId, clazzId = clazzA, validFrom = sessionFrom)
        val otherStudentId = register("小红").studentId
        val effectiveFrom = LocalDate.of(2026, 10, 1)

        // studentId 不是这条归属的学生
        val wrongStudent = assertFailsWith<BizException> {
            transfer(source.membershipId, otherStudentId, clazzA, clazzB, effectiveFrom)
        }
        assertEquals(ErrorCode.CLAZZ_MEMBERSHIP_NOT_FOUND, wrongStudent.errorCode)

        // fromClazzId 不是这条归属的班级
        val wrongClazz = assertFailsWith<BizException> {
            transfer(source.membershipId, studentId, clazzB, clazzA, effectiveFrom)
        }
        assertEquals(ErrorCode.CLAZZ_MEMBERSHIP_NOT_FOUND, wrongClazz.errorCode)

        // 路径上的归属根本不存在
        val notFound = assertFailsWith<BizException> {
            transfer(9_000_801_999_999L, studentId, clazzA, clazzB, effectiveFrom)
        }
        assertEquals(ErrorCode.CLAZZ_MEMBERSHIP_NOT_FOUND, notFound.errorCode)

        assertEquals(1L, membershipRows(tenantA))
    }

    @Test
    fun `同一班级存在多条开放归属时调班被拒 90001 要求先修正事实`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
        clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "月亮班")
        val studentId = register("小明").studentId
        // 手工造出"同一学生同一班级两条开放归属"（应用层拒绝的状态，只可能来自历史数据/手工订正）
        insertMembershipRow(tenantA, membershipId = 9_000_801_000_777L, studentId = studentId, membershipType = "PRIMARY")
        insertMembershipRow(tenantA, membershipId = 9_000_801_000_778L, studentId = studentId, membershipType = "PRIMARY")

        val error = assertFailsWith<BizException> {
            transfer(9_000_801_000_777L, studentId, clazzA, clazzB, LocalDate.of(2026, 10, 1))
        }
        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode, "多条 ⇒ 数据异常，不任选一条")
        assertTrue(error.message.contains("多条开放归属"), "拒绝理由要指出是数据异常：${error.message}")

        // 两条都还是开放的（拒绝发生在任何写入之前）
        assertEquals("PRIMARY|$clazzA|2026-09-01|null", membershipRow(tenantA, 9_000_801_000_777L))
        assertEquals("PRIMARY|$clazzA|2026-09-01|null", membershipRow(tenantA, 9_000_801_000_778L))
    }

    @Test
    fun `调班不得倒签 生效日早于源生效日被拒 90001`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
        clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "月亮班")
        val studentId = register("小明").studentId
        val source = assign(studentId = studentId, clazzId = clazzA, validFrom = LocalDate.of(2026, 10, 1))

        val error = assertFailsWith<BizException> {
            transfer(source.membershipId, studentId, clazzA, clazzB, LocalDate.of(2026, 9, 30))
        }
        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
        assertEquals("PRIMARY|$clazzA|2026-10-01|null", membershipRow(tenantA, source.membershipId))
    }

    @Test
    fun `调班到已有重叠归属的班级被拒 源为主班且另有主班时 50003`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
        clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "月亮班")
        val studentId = register("小明").studentId
        val effectiveFrom = LocalDate.of(2026, 10, 1)

        // 情形一：目标班已有一条辅助班归属 ⇒ 同一学生同一班级不得重复重叠（90001）
        val auxiliarySource = assign(studentId = studentId, clazzId = clazzA, validFrom = sessionFrom)
        assign(studentId = studentId, clazzId = clazzB, type = MembershipType.AUXILIARY, validFrom = sessionFrom)
        val duplicate = assertFailsWith<BizException> {
            transfer(auxiliarySource.membershipId, studentId, clazzA, clazzB, effectiveFrom)
        }
        assertEquals(ErrorCode.PARAM_INVALID, duplicate.errorCode)
        assertEquals("PRIMARY|$clazzA|2026-09-01|null", membershipRow(tenantA, auxiliarySource.membershipId))

        // 情形二：该学生在别的班还有一条有效主班（手工造出）⇒ 50003，且排除的是源关系自己
        clazzes.putClazz(clazzId = clazzC, campusId = campusId, name = "星星班")
        insertMembershipRow(
            tenantA,
            membershipId = 9_000_801_000_777L,
            studentId = studentId,
            membershipType = "PRIMARY",
            clazzId = clazzC,
        )
        val conflict = assertFailsWith<BizException> {
            transfer(auxiliarySource.membershipId, studentId, clazzA, clazzB, effectiveFrom)
        }
        assertEquals(ErrorCode.PRIMARY_MEMBERSHIP_CONFLICT, conflict.errorCode)
    }

    // ── 8. EC4 移出（端点 51）────────────────────────────────────────────

    @Test
    fun `移出闭合关系 事件同时带业务结束日与操作日`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
        val studentId = register("小明").studentId
        val membership = assign(studentId = studentId, clazzId = clazzA, validFrom = sessionFrom)

        // 补录历史结束日：业务日（2026-09-30）早于操作日（业务今天固定 2026-10-10）
        val result = remove(membership.membershipId, validTo = LocalDate.of(2026, 9, 30))

        assertEquals(membership.membershipId, result.membershipId)
        assertEquals(LocalDate.of(2026, 9, 30), result.validTo, "业务结束日")
        assertEquals(LocalDate.of(2026, 10, 10), result.closeDate, "操作日 = 业务今天")
        assertEquals(1L, result.version, "闭合是更新既有行 ⇒ opt_version 0 → 1")
        assertEquals(
            listOf(EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_CLOSED),
            result.eventTypes,
        )
        assertEquals("PRIMARY|$clazzA|2026-09-01|2026-09-30", membershipRow(tenantA, membership.membershipId))

        val closed = assertIs<ClazzMembershipClosedEvt>(
            outboxCodec.decode(
                EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_CLOSED,
                tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_CLOSED).single(),
            ),
        )
        assertEquals(membership.membershipId, closed.membershipId)
        assertEquals(studentId, closed.studentId)
        assertEquals(tenantA, closed.tenantId)
        assertEquals(clazzA, closed.clazzId)
        assertEquals(LocalDate.of(2026, 9, 30), closed.validTo)
        assertEquals(LocalDate.of(2026, 10, 10), closed.closeDate)
        assertEquals("移出", closed.reason)
        assertEquals(membership.membershipId.toString(), closed.aggregateId)
    }

    @Test
    fun `已闭合关系重复移出一律 400 加 50004 且绝不覆盖 validTo`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
        val studentId = register("小明").studentId
        val membership = assign(studentId = studentId, clazzId = clazzA, validFrom = sessionFrom)
        val commandId = UUID.randomUUID()

        remove(membership.membershipId, validTo = LocalDate.of(2026, 12, 31), commandId = commandId)

        // ⚠️ 终态检查刻意在幂等块之外：**同一个 commandId 重放也是 50004**，
        // 不返回首次回执（Q4 派生要求；与端点 50 的"重放返回首次结果"不同）。
        val sameCommand = assertFailsWith<BizException> {
            remove(membership.membershipId, validTo = LocalDate.of(2026, 12, 31), commandId = commandId)
        }
        assertEquals(ErrorCode.MEMBERSHIP_ALREADY_CLOSED, sameCommand.errorCode)

        // 换 commandId、换一个结束日：仍然拒绝，且既有 validTo 不被覆盖
        val otherCommand = assertFailsWith<BizException> {
            remove(membership.membershipId, validTo = LocalDate.of(2026, 11, 30))
        }
        assertEquals(ErrorCode.MEMBERSHIP_ALREADY_CLOSED, otherCommand.errorCode)

        assertEquals("PRIMARY|$clazzA|2026-09-01|2026-12-31", membershipRow(tenantA, membership.membershipId))
        assertEquals(1L, membershipRows(tenantA))
        assertEquals(
            1L,
            tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_CLOSED).size.toLong(),
            "只发过一次 EE5",
        )
        assertEquals(
            1L,
            MySqlTestSupport.count(
                dataSource,
                "t_enrollment_command_$tenantA",
                "command_name = '${EnrollmentCommandNames.REMOVE_STUDENT}'",
            ),
            "块外就被拒的重复提交不占用幂等预留",
        )
    }

    @Test
    fun `移出 结束日早于生效日或晚于班级在读期 一律 90001`() {
        clazzes.putClazz(
            clazzId = clazzA,
            campusId = campusId,
            name = "太阳班",
            effectiveToDate = LocalDate.of(2027, 2, 5),
        )
        val studentId = register("小明").studentId
        val membership = assign(studentId = studentId, clazzId = clazzA, validFrom = sessionFrom)

        val tooEarly = assertFailsWith<BizException> {
            remove(membership.membershipId, validTo = LocalDate.of(2026, 8, 31))
        }
        assertEquals(ErrorCode.PARAM_INVALID, tooEarly.errorCode)

        val tooLate = assertFailsWith<BizException> {
            remove(membership.membershipId, validTo = LocalDate.of(2027, 3, 1))
        }
        assertEquals(ErrorCode.PARAM_INVALID, tooLate.errorCode, "不得超过班级生效结束日")

        // 两次失败都不得留下痕迹（结束日仍是 NULL = 开放）
        assertEquals("PRIMARY|$clazzA|2026-09-01|null", membershipRow(tenantA, membership.membershipId))
    }

    @Test
    fun `移出只关掉这一条关系 学籍状态与其它班级关系不受影响`() {
        clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
        clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "月亮班")
        val studentId = register("小明").studentId
        val primary = assign(studentId = studentId, clazzId = clazzA, type = MembershipType.PRIMARY, validFrom = sessionFrom)
        val auxiliary = assign(studentId = studentId, clazzId = clazzB, type = MembershipType.AUXILIARY, validFrom = sessionFrom)

        remove(auxiliary.membershipId, validTo = LocalDate.of(2026, 12, 31))

        assertEquals("AUXILIARY|$clazzB|2026-09-01|2026-12-31", membershipRow(tenantA, auxiliary.membershipId))
        assertEquals("PRIMARY|$clazzA|2026-09-01|null", membershipRow(tenantA, primary.membershipId))
        assertEquals("ACTIVE", studentStatus(tenantA, studentId), "移出不改学籍状态")
    }

    // ── 6. 到期收口（EC6 / 端点 55）───────────────────────────────────────

    @Test
    fun `到期收口给结束日已过的开放归属写上结束日 重复收口只发一次事件`() {
        val studentId = register("到期生").studentId
        putSessionClazz(clazzA)
        val membershipId = assign(studentId = studentId, clazzId = clazzA).membershipId
        assertEquals("PRIMARY|$clazzA|2026-09-01|null", membershipRow(tenantA, membershipId))

        val first = expire(asOfDate = LocalDate.of(2027, 3, 1))

        assertEquals(1, first.expiredCount)
        assertEquals(0, first.skippedCount)
        assertEquals(false, first.dryRun)
        assertEquals(LocalDate.of(2027, 3, 1), first.asOfDate)
        assertEquals(
            listOf(ExpiredMembership(membershipId, studentId, clazzA, sessionEnd)),
            first.expired,
        )
        assertEquals("PRIMARY|$clazzA|2026-09-01|$sessionEnd", membershipRow(tenantA, membershipId))

        // EE6 逐字段：expiredAt 是班级生效结束日（业务日），expiredAtInstant 是命令时刻
        val payloads = tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_EXPIRED)
        assertEquals(1, payloads.size)
        val expiredEvent = assertIs<ClazzMembershipExpiredEvt>(
            outboxCodec.decode(EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_EXPIRED, payloads.single()),
        )
        assertEquals(membershipId, expiredEvent.membershipId)
        assertEquals(studentId, expiredEvent.studentId)
        assertEquals(tenantA, expiredEvent.tenantId)
        assertEquals(clazzA, expiredEvent.clazzId)
        assertEquals(sessionEnd, expiredEvent.expiredAt)
        assertEquals(requestedAt, expiredEvent.expiredAtInstant)
        assertEquals(membershipId.toString(), expiredEvent.aggregateId)

        // 第二次收口（换 commandId 重跑）：没有开放关系可收，不重复写也不重复发事件
        val second = expire(asOfDate = LocalDate.of(2027, 3, 1))
        assertEquals(0, second.expiredCount)
        assertEquals(0, second.skippedCount)
        assertEquals(
            1,
            tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_EXPIRED).size,
            "同一关系只发一次 EE6",
        )
        assertEquals(1L, membershipRows(tenantA))
        // EC6 刻意**不走幂等预留**：命令表里只有 EC1 建档与 EC2 入班两条，收口天然幂等
        assertEquals(2L, MySqlTestSupport.count(dataSource, "t_enrollment_command_$tenantA"))
    }

    @Test
    fun `结束学期未设定的班级不参与收口`() {
        clazzes.putClazz(
            clazzId = clazzB,
            campusId = campusId,
            name = "长期班",
            endTermId = null,
            effectiveFromDate = sessionFrom,
            effectiveToDate = null,
        )
        val studentId = register("长期生").studentId
        val membershipId = assign(studentId = studentId, clazzId = clazzB).membershipId

        val result = expire(asOfDate = LocalDate.of(2030, 1, 1))

        assertEquals(0, result.expiredCount)
        assertEquals(0, result.skippedCount, "长期班不是候选，不算「跳过异常」")
        assertEquals("PRIMARY|$clazzB|2026-09-01|null", membershipRow(tenantA, membershipId))
    }

    @Test
    fun `dryRun 只回候选不写库也不发事件`() {
        val studentId = register("预演生").studentId
        putSessionClazz(clazzA)
        val membershipId = assign(studentId = studentId, clazzId = clazzA).membershipId

        val preview = expire(asOfDate = LocalDate.of(2027, 3, 1), dryRun = true)

        assertEquals(1, preview.expiredCount)
        assertEquals(true, preview.dryRun)
        assertEquals(listOf(ExpiredMembership(membershipId, studentId, clazzA, sessionEnd)), preview.expired)
        assertEquals("PRIMARY|$clazzA|2026-09-01|null", membershipRow(tenantA, membershipId))
        assertEquals(
            0,
            tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_EXPIRED).size,
        )
    }

    @Test
    fun `候选里生效日晚于结束日的异常数据跳过并计数 不写出非法区间`() {
        val studentId = register("异常生").studentId
        putSessionClazz(clazzA)
        val membershipId = assign(studentId = studentId, clazzId = clazzA).membershipId
        // 手工订正遗留：生效日落在班级结束日之后（应用层守卫挡得住新数据，挡不住历史数据）
        MySqlTestSupport.execute(
            dataSource,
            "UPDATE t_clazz_membership_$tenantA SET valid_from = '2027-06-01' WHERE id = $membershipId",
        )

        val result = expire(asOfDate = LocalDate.of(2027, 3, 1))

        assertEquals(0, result.expiredCount)
        assertEquals(1, result.skippedCount)
        assertEquals(listOf(SkippedMembership(membershipId, "validFrom 晚于收口日")), result.skipped)
        assertEquals(
            "PRIMARY|$clazzA|2027-06-01|null",
            membershipRow(tenantA, membershipId),
            "跳过就什么都不写，绝不压出 validFrom > validTo 的非法区间",
        )
    }

    @Test
    fun `limit 用满即停 剩余候选留给下次收口`() {
        val studentId = register("两名下").studentId
        putSessionClazz(clazzA)
        putSessionClazz(clazzB)
        val firstId = assign(studentId = studentId, clazzId = clazzA).membershipId
        val secondId = assign(studentId = studentId, clazzId = clazzB, type = MembershipType.AUXILIARY).membershipId

        val one = expire(asOfDate = LocalDate.of(2027, 3, 1), limit = 1)
        val another = expire(asOfDate = LocalDate.of(2027, 3, 1), limit = 1)

        assertEquals(1, one.expiredCount)
        assertEquals(1, another.expiredCount)
        assertEquals(
            setOf(firstId, secondId),
            setOf(one.expired.single().membershipId, another.expired.single().membershipId),
            "两轮各收一条，不重不漏",
        )
        assertEquals(0, expire(asOfDate = LocalDate.of(2027, 3, 1)).expiredCount, "收完就没有候选了")

        val error = assertFailsWith<BizException> { expire(asOfDate = LocalDate.of(2027, 3, 1), limit = 0) }
        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
    }

    @Test
    fun `并发收口同一批候选时 恰一个写库 另一个不得双写`() {
        val studentId = register("并发到期").studentId
        putSessionClazz(clazzA)
        val membershipId = assign(studentId = studentId, clazzId = clazzA).membershipId

        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val finished: List<ExpireMembershipsResult>
        try {
            val futures = (1..2).map {
                pool.submit<Any> {
                    start.await()
                    asTenant(tenantA) {
                        commands.handle(
                            ExpireMembershipsCmd(
                                meta = metaOf(UUID.randomUUID(), tenantA),
                                asOfDate = LocalDate.of(2027, 3, 1),
                            ),
                        )
                    }
                }
            }
            start.countDown()
            finished = futures.map { it.get(60, TimeUnit.SECONDS) as ExpireMembershipsResult }
        } finally {
            pool.shutdownNow()
        }

        assertEquals(1, finished.count { it.expiredCount == 1 }, "恰一个把关系收口")
        assertEquals(1, finished.count { it.expiredCount == 0 }, "另一个不得双写")
        assertTrue(
            finished.single { it.expiredCount == 0 }.skipped.all { it.reason == "已被并发闭合，本次未写" },
        )

        assertEquals("PRIMARY|$clazzA|2026-09-01|$sessionEnd", membershipRow(tenantA, membershipId))
        assertEquals(1L, membershipRows(tenantA))
        assertEquals(
            1,
            tenantOutboxPayloads(tenantA, EnrollmentEventTypeRegistrar.NAME_CLAZZ_MEMBERSHIP_EXPIRED).size,
        )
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
        studentCommands.handle(
            RegisterStudentCmd(
                meta = metaOf(commandId, tenantId),
                name = name,
                gender = gender,
                birthDate = birthDate,
                guardians = testGuardians,
            ),
        )
    }

    private fun assign(
        studentId: Long,
        clazzId: Long,
        type: MembershipType = MembershipType.PRIMARY,
        validFrom: LocalDate = sessionFrom,
        gradeOverride: String? = null,
        tenantId: Long = tenantA,
        commandId: UUID = UUID.randomUUID(),
    ): AssignStudentResult = asTenant(tenantId) {
        commands.handle(
            AssignStudentCmd(
                meta = metaOf(commandId, tenantId),
                studentId = studentId,
                clazzId = clazzId,
                membershipType = type,
                validFrom = validFrom,
                gradeOverride = gradeOverride,
            ),
        )
    }

    private fun transfer(
        membershipId: Long,
        studentId: Long,
        fromClazzId: Long,
        toClazzId: Long,
        effectiveFrom: LocalDate,
        reason: String = "调班",
        tenantId: Long = tenantA,
        commandId: UUID = UUID.randomUUID(),
    ): TransferStudentResult = asTenant(tenantId) {
        commands.handle(
            TransferStudentCmd(
                meta = metaOf(commandId, tenantId),
                membershipId = membershipId,
                studentId = studentId,
                fromClazzId = fromClazzId,
                toClazzId = toClazzId,
                effectiveFrom = effectiveFrom,
                reason = reason,
            ),
        )
    }

    private fun remove(
        membershipId: Long,
        validTo: LocalDate,
        reason: String = "移出",
        tenantId: Long = tenantA,
        commandId: UUID = UUID.randomUUID(),
    ): RemoveStudentResult = asTenant(tenantId) {
        commands.handle(
            RemoveStudentCmd(
                meta = metaOf(commandId, tenantId),
                membershipId = membershipId,
                validTo = validTo,
                reason = reason,
            ),
        )
    }

    /**
     * 登记一个"结束学期已定"的班级：`endTermId` 非空 ⇒ 在读期有上界（`effectiveToDate` 派生有值）
     * ⇒ 该班的开放归属会成为到期收口的候选。
     */
    private fun putSessionClazz(clazzId: Long) {
        clazzes.putClazz(
            clazzId = clazzId,
            campusId = campusId,
            name = "结束学期已定",
            endTermId = endTermId,
            effectiveFromDate = sessionFrom,
            effectiveToDate = sessionEnd,
        )
    }

    private fun expire(
        asOfDate: LocalDate,
        limit: Int = DEFAULT_EXPIRE_LIMIT,
        dryRun: Boolean = false,
        tenantId: Long = tenantA,
        commandId: UUID = UUID.randomUUID(),
    ): ExpireMembershipsResult = asTenant(tenantId) {
        commands.handle(
            ExpireMembershipsCmd(
                meta = metaOf(commandId, tenantId),
                asOfDate = asOfDate,
                limit = limit,
                dryRun = dryRun,
            ),
        )
    }

    private fun membershipRows(tenantId: Long): Long =
        MySqlTestSupport.count(dataSource, "t_clazz_membership_$tenantId")

    /**
     * 一条归属的**全行要点**拼成字符串：`类型|班级|生效日|结束日(null = 开放)`。
     *
     * 一次断言覆盖"类型有没有被继承、班级有没有被原地改、两个日期各是多少"。
     */
    private fun membershipRow(tenantId: Long, membershipId: Long): String? =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT CONCAT_WS('|', membership_type, clazz_id, valid_from, COALESCE(valid_to, 'null')) " +
                "FROM t_clazz_membership_$tenantId WHERE id = $membershipId",
        ).firstOrNull()

    private fun studentStatus(tenantId: Long, studentId: Long): String? =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT status FROM t_student_$tenantId WHERE id = $studentId",
        ).firstOrNull()

    /** 一行归属的**关键列**拼成字符串：`类型|结束日|来源命令`，便于一条断言覆盖整行。 */
    private fun membershipBriefRow(tenantId: Long, membershipId: Long): String? =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT CONCAT_WS('|', membership_type, COALESCE(valid_to, 'null'), source_command_id) " +
                "FROM t_clazz_membership_$tenantId WHERE id = $membershipId",
        ).firstOrNull()

    /** 直接读回计数器，断言"只推进一次"这类性质。 */
    private fun nextMembershipSequenceFromCounter(tenantId: Long): Int =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT next_val FROM p_seq_counter WHERE name = 'enrollment:membership:$tenantId'",
        ).single().toInt()

    /**
     * 直接落一条**已离校**学籍行（理由与 `StudentIntegrationTest.insertLeftStudent` 相同：
     * 本类不加 `@Transactional`，无事务线程上走仓储 `persist` 会抛 `TransactionRequiredException`）。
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
     * 直接落一条归属行（用于构造**应用层拒绝**但库里可能存在的状态：历史数据、手工订正）。
     *
     * 日期用字符串字面量，理由同 [insertLeftStudent]。
     */
    private fun insertMembershipRow(
        tenantId: Long,
        membershipId: Long,
        studentId: Long,
        membershipType: String,
        clazzId: Long = clazzA,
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
