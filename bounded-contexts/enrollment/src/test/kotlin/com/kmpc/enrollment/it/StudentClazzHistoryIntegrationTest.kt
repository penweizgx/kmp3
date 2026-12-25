package com.kmpc.enrollment.it

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.ClazzTermDerivation
import com.kmpc.enrollment.application.command.AssignStudentCmd
import com.kmpc.enrollment.application.command.ClazzMembershipCommandHandler
import com.kmpc.enrollment.application.command.EnrollmentCommandMeta
import com.kmpc.enrollment.application.command.RegisterStudentCmd
import com.kmpc.enrollment.application.command.StudentCommandHandler
import com.kmpc.enrollment.application.command.TransferStudentCmd
import com.kmpc.enrollment.application.query.StudentClazzHistoryQueryService
import com.kmpc.enrollment.domain.membership.MembershipEffectiveStatus
import com.kmpc.enrollment.domain.membership.MembershipType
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
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * enrollment S5c（学生班级历史 / 端点 54 / RM4）的真实 MySQL 集成测试。
 *
 * 只覆盖"非真库证伪不了"的性质（对应 DEV-PLAN §5 的 S5c 验收 8 条）：
 *
 * 1. 单一有效时间轴：按 `validFrom` 升序，`from`/`to`/`membershipType` 过滤的都是 `validFrom`；
 * 2. 调班在库里就是两行——源那行带自己的 `validTo`、目标那行带自己的 `validFrom`（无空档、无重叠）；
 * 3. `derivedGrade` / `derivedDisplayName` **原样来自 org 供应方**（本上下文不推算年级）；
 * 4. 越界班：`derivedGrade = null` + 展示名回退班名 + `graduationWarning` 带文案；
 * 5. **未来班**的行级 `resolvedTermId` 解析到它自己的 `startTermId`，与根级不同；
 * 6. `gradeOverride` 只透传，不改变派生值（契约 D4）；
 * 7. 错误码：学生不存在 ⇒ `50001`、班级缺失（逻辑删除）⇒ `20002`、显式 `termId` 不存在 ⇒ `20004`。
 *
 * ## 为什么用替身而不是真实 org
 *
 * 与 `RosterIntegrationTest` 同一取舍：`InMemoryClazzQueryPort` 只回答事实（班级、学期起止、
 * 显式登记的派生值），`ClazzGradePolicy` 的真实推导由 org 自己的用例与组合根端到端 IT 证明。
 * 替换身复刻年级推导就是"用实现验证实现"。
 *
 * 本类**不加 `@Transactional`**（清场走 `@BeforeEach` 的 DELETE，与同目录其他 IT 一致）。
 */
@SpringBootTest(classes = [StudentClazzHistoryIntegrationTest.TestApplication::class])
class StudentClazzHistoryIntegrationTest {

    @SpringBootApplication
    @EntityScan("com.kmpc")
    @org.springframework.context.annotation.Import(AttendanceTransferTestConfiguration::class)
    class TestApplication {

        /** 固定时钟：业务今天恒为 2026-10-10（`asOfDate` 缺省与 `ENDED` 判定都依赖它）。 */
        @Bean
        fun itClock(): Clock = Clock.fixed(Instant.parse("2026-10-10T00:00:00Z"), ZoneOffset.UTC)

        /** 班级/学期事实的替身（`ClazzQueryPort` 是必需外部依赖）。 */
        @Bean
        fun itClazzQueryPort(): InMemoryClazzQueryPort = InMemoryClazzQueryPort()
    }

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var studentCommands: StudentCommandHandler

    @Autowired private lateinit var membershipCommands: ClazzMembershipCommandHandler

    @Autowired private lateinit var history: StudentClazzHistoryQueryService

    @Autowired private lateinit var clazzes: InMemoryClazzQueryPort

    private val tenantA: Long = TestTenants.ENROLLMENT_A

    private val campusId: Long = 9_000_501L

    private val clazzA: Long = 9_000_501L
    private val clazzB: Long = 9_000_502L

    /** 越界班（`derivedGrade` 为空、展示名回退班名、带结班告警）。 */
    private val clazzGrown: Long = 9_000_503L

    /** 未来班：2027 秋才开班，`startTermId` 就是它的解释学期。 */
    private val clazzFuture: Long = 9_000_504L

    private val termAutumn: Long = 9_000_000_100L
    private val termAutumnFrom: LocalDate = LocalDate.of(2026, 9, 1)
    private val termAutumnTo: LocalDate = LocalDate.of(2027, 2, 5)

    private val termFuture: Long = 9_000_000_300L
    private val termFutureFrom: LocalDate = LocalDate.of(2027, 9, 1)
    private val termFutureTo: LocalDate = LocalDate.of(2028, 2, 5)

    /** 两个学期之间（2027-02-05 ~ 2027-09-01）的日期：任何学期都不覆盖它。 */
    private val gapDay: LocalDate = LocalDate.of(2027, 6, 1)

    private val requestedAt: Instant = Instant.parse("2026-10-10T02:00:00Z")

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

    // ── 时间轴、排序与过滤 ─────────────────────────────────────────────────

    @Test
    fun `按 validFrom 升序返回 并只按 validFrom 过滤 from to 与类型`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzA, "太阳班")
            givenClazz(clazzB, "月亮班")
            val studentId = registerStudent("张小满")
            assign(studentId, clazzA, MembershipType.PRIMARY, LocalDate.of(2026, 9, 1))
            assign(studentId, clazzB, MembershipType.AUXILIARY, LocalDate.of(2026, 10, 1))

            val all = history.history(studentId, null, null, null, null, null)
            assertEquals(listOf(clazzA, clazzB), all.items.map { it.clazzId }, "必须按 validFrom 升序")
            assertEquals(LocalDate.of(2026, 10, 10), all.asOfDate, "缺省 asOfDate = 业务今天并回显")

            // from 是闭区间下界，过滤的是 validFrom——第二行从 10-01 起才存在。
            val from = history.history(studentId, LocalDate.of(2026, 10, 1), null, null, null, null)
            assertEquals(listOf(clazzB), from.items.map { it.clazzId })

            // to 是闭区间上界。
            val to = history.history(studentId, null, LocalDate.of(2026, 9, 30), null, null, null)
            assertEquals(listOf(clazzA), to.items.map { it.clazzId })

            // 类型过滤。
            val auxOnly = history.history(studentId, null, null, MembershipType.AUXILIARY, null, null)
            assertEquals(listOf(clazzB), auxOnly.items.map { it.clazzId })
            assertTrue(auxOnly.items.all { it.membershipType == MembershipType.AUXILIARY })
        }
    }

    @Test
    fun `调班的两行各自带自己的结束日与生效日`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzA, "太阳班")
            givenClazz(clazzB, "月亮班")
            val studentId = registerStudent("李调班")
            val sourceId = assign(studentId, clazzA, MembershipType.PRIMARY, LocalDate.of(2026, 9, 1))

            membershipCommands.handle(
                TransferStudentCmd(
                    meta = meta(),
                    membershipId = sourceId,
                    studentId = studentId,
                    fromClazzId = clazzA,
                    toClazzId = clazzB,
                    effectiveFrom = LocalDate.of(2026, 10, 1),
                    reason = "转班",
                ),
            )

            val view = history.history(studentId, null, null, null, null, null)
            assertEquals(2, view.items.size, "调班在历史里就是两行（单一有效时间轴）")
            val source = view.items[0]
            val target = view.items[1]
            assertEquals(clazzA, source.clazzId)
            assertEquals(LocalDate.of(2026, 9, 1), source.validFrom)
            assertEquals(LocalDate.of(2026, 9, 30), source.validTo, "源 = effectiveFrom − 1 天，闭区间相邻")
            assertEquals(clazzB, target.clazzId)
            assertEquals(LocalDate.of(2026, 10, 1), target.validFrom)
            assertNull(target.validTo, "目标关系仍开放")
            // 已闭合的行按 asOfDate（业务今天）派生为 ENDED——历史里"已结束"是常态，
            // 它只表示这段关系已经走完，不代表数据异常（`ENDED` 也不代表已收口）。
            assertEquals(MembershipEffectiveStatus.ENDED, source.effectiveStatus)
        }
    }

    @Test
    fun `asOfDate 决定 effectiveStatus 与派生无关`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzA, "太阳班")
            val studentId = registerStudent("王未来")
            assign(studentId, clazzA, MembershipType.PRIMARY, LocalDate.of(2026, 10, 1))

            // 站在生效日之前看：这一行还没生效（ENDED），但历史**照样返回**它。
            val early = history.history(studentId, null, null, null, null, LocalDate.of(2026, 9, 5))
            assertEquals(1, early.items.size)
            assertEquals(LocalDate.of(2026, 9, 5), early.asOfDate)
            assertEquals(MembershipEffectiveStatus.ENDED, early.items.single().effectiveStatus)

            val onDay = history.history(studentId, null, null, null, null, LocalDate.of(2026, 10, 1))
            assertEquals(MembershipEffectiveStatus.ACTIVE, onDay.items.single().effectiveStatus)
        }
    }

    // ── 派生值（来自供应方，本上下文不推算） ────────────────────────────────

    @Test
    fun `派生年级与展示名原样来自供应方`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzA, "太阳班")
            clazzes.putDerivation(
                ClazzTermDerivation(
                    clazzId = clazzA,
                    resolvedTermId = termAutumn,
                    derivedGrade = "中班",
                    derivedDisplayName = "中班·太阳班",
                    graduationWarning = false,
                    graduationWarningText = null,
                ),
            )
            val studentId = registerStudent("赵中班")
            assign(studentId, clazzA, MembershipType.PRIMARY, LocalDate.of(2026, 9, 1))

            val item = history.history(studentId, null, null, null, null, null).items.single()
            assertEquals("中班", item.derivedGrade)
            assertEquals("中班·太阳班", item.derivedDisplayName)
            assertEquals(termAutumn, item.resolvedTermId)
            assertFalse(item.graduationWarning)
            assertNull(item.graduationWarningText)
        }
    }

    @Test
    fun `越界班给告警且派生年级为空 展示名回退班名`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzGrown, "毕业班")
            clazzes.putDerivation(
                ClazzTermDerivation(
                    clazzId = clazzGrown,
                    resolvedTermId = termAutumn,
                    derivedGrade = null,
                    derivedDisplayName = "毕业班",
                    graduationWarning = true,
                    graduationWarningText = "该班已超出年级域，应结班",
                ),
            )
            val studentId = registerStudent("孙越界")
            assign(studentId, clazzGrown, MembershipType.PRIMARY, LocalDate.of(2026, 9, 1))

            val item = history.history(studentId, null, null, null, null, null).items.single()
            assertNull(item.derivedGrade, "越界 ⇒ 派生年级为空，不得编一个年级出来")
            assertEquals("毕业班", item.derivedDisplayName, "展示名回退班名")
            assertTrue(item.graduationWarning)
            assertEquals(
                "该班已超出年级域，应结班",
                item.graduationWarningText,
                "告警文案必须原样透传（前端不解析 msg，但会显示它）",
            )
        }
    }

    @Test
    fun `未来班行的行级学期与根级不同`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzA, "太阳班")
            clazzes.putTerm(termFuture, termFutureFrom, termFutureTo)
            clazzes.putClazz(
                clazzId = clazzFuture,
                campusId = campusId,
                name = "未来班",
                startTermId = termFuture,
                endTermId = null,
                effectiveFromDate = termFutureFrom,
                effectiveToDate = termFutureTo,
            )
            val studentId = registerStudent("周未来")
            assign(studentId, clazzA, MembershipType.PRIMARY, LocalDate.of(2026, 9, 1))
            assign(studentId, clazzFuture, MembershipType.AUXILIARY, termFutureFrom)

            // 站在两个学期之间的空档里：没有学期覆盖这一天 ⇒ 每个班各自回退到自己的 startTermId。
            val view = history.history(studentId, null, null, null, null, gapDay)
            assertEquals(gapDay, view.asOfDate)
            assertEquals(termAutumn, view.resolvedTermId, "根级 = 首条关系所属班级的解释学期")
            assertEquals(termAutumn, view.items[0].resolvedTermId)
            assertEquals(
                termFuture,
                view.items[1].resolvedTermId,
                "未来班的行级学期是它自己的 startTermId，可以与根级不同",
            )
        }
    }

    @Test
    fun `gradeOverride 只透传 不改变派生值`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzA, "太阳班")
            clazzes.putDerivation(
                ClazzTermDerivation(
                    clazzId = clazzA,
                    resolvedTermId = termAutumn,
                    derivedGrade = "中班",
                    derivedDisplayName = "中班·太阳班",
                    graduationWarning = false,
                    graduationWarningText = null,
                ),
            )
            val studentId = registerStudent("吴覆盖")
            assign(studentId, clazzA, MembershipType.PRIMARY, LocalDate.of(2026, 9, 1), gradeOverride = "大班")

            val item = history.history(studentId, null, null, null, null, null).items.single()
            assertEquals("大班", item.gradeOverride, "覆盖值原样透传（D4：只展示）")
            assertEquals("中班", item.derivedGrade, "派生值不受 gradeOverride 影响")
        }
    }

    @Test
    fun `没有任何归属时返回空时间轴且根级学期为空`() {
        TenantContext.runWith(tenantA) {
            val studentId = registerStudent("郑新同学")

            val view = history.history(studentId, null, null, null, null, null)
            assertEquals(studentId, view.studentId)
            assertEquals("郑新同学", view.studentName)
            assertTrue(view.items.isEmpty())
            assertNull(view.resolvedTermId, "没有关系就没有可解释的班级上下文 ⇒ 根级为 null（不编一个学期）")
        }
    }

    // ── 错误码 ─────────────────────────────────────────────────────────────

    @Test
    fun `学生不存在 50001`() {
        TenantContext.runWith(tenantA) {
            val error = assertFailsWith<BizException> {
                history.history(9_999_999_999L, null, null, null, null, null)
            }
            assertEquals(ErrorCode.STUDENT_NOT_FOUND, error.errorCode)
        }
    }

    @Test
    fun `班级缺失时 20002 不静默编展示名`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzA, "太阳班")
            val studentId = registerStudent("钱破损")
            assign(studentId, clazzA, MembershipType.PRIMARY, LocalDate.of(2026, 9, 1))
            // 班级被逻辑删除：归属行还在引用它 ⇒ 数据异常，必须响亮失败。
            clazzes.removeClazz(clazzA)

            val error = assertFailsWith<BizException> {
                history.history(studentId, null, null, null, null, null)
            }
            assertEquals(ErrorCode.CLAZZ_NOT_FOUND, error.errorCode)
        }
    }

    @Test
    fun `显式 termId 不存在时 20004`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzA, "太阳班")
            val studentId = registerStudent("冯学期")
            assign(studentId, clazzA, MembershipType.PRIMARY, LocalDate.of(2026, 9, 1))

            val error = assertFailsWith<BizException> {
                history.history(studentId, null, null, null, 9_999_999L, null)
            }
            assertEquals(ErrorCode.ACADEMIC_TERM_NOT_FOUND, error.errorCode)
        }
    }

    // ── 夹具 ───────────────────────────────────────────────────────────────

    private fun givenClazz(clazzId: Long, name: String) {
        clazzes.putTerm(termAutumn, termAutumnFrom, termAutumnTo)
        clazzes.putClazz(
            clazzId = clazzId,
            campusId = campusId,
            name = name,
            startTermId = termAutumn,
            endTermId = TEAM_END_TERM_ID,
            effectiveFromDate = termAutumnFrom,
            effectiveToDate = termAutumnTo,
        )
    }

    private fun registerStudent(name: String): Long =
        studentCommands.handle(
            RegisterStudentCmd(meta = meta(), name = name, birthDate = LocalDate.of(2020, 3, 1), guardians = testGuardians),
        ).studentId

    private fun assign(
        studentId: Long,
        clazzId: Long,
        membershipType: MembershipType,
        validFrom: LocalDate,
        gradeOverride: String? = null,
    ): Long = membershipCommands.handle(
        AssignStudentCmd(
            meta = meta(),
            studentId = studentId,
            clazzId = clazzId,
            membershipType = membershipType,
            validFrom = validFrom,
            gradeOverride = gradeOverride,
        ),
    ).membershipId

    private fun meta(): EnrollmentCommandMeta = EnrollmentCommandMeta(
        commandId = UUID.randomUUID(),
        tenantId = tenantA,
        actorId = 0L,
        requestedAt = requestedAt,
    )

    private fun outboxTables(): List<String> =
        TestTables.templatesWithClones(TestTables.OUTBOX_TENANT_TEMPLATES, TestTables.enrollmentTenantIds())

    private companion object {

        /** `endTermId` 只要非空即"结束学期已定"；具体值与本用例无关（在读期由投影给定）。 */
        const val TEAM_END_TERM_ID = 9_000_000_200L
    }
}
