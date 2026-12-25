package com.kmpc.enrollment.it

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.enrollment.application.command.AssignStudentCmd
import com.kmpc.enrollment.application.command.ClazzMembershipCommandHandler
import com.kmpc.enrollment.application.command.EnrollmentCommandMeta
import com.kmpc.enrollment.application.command.RegisterStudentCmd
import com.kmpc.enrollment.application.command.StudentCommandHandler
import com.kmpc.enrollment.application.query.ClazzRosterQueryService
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * enrollment S5b（班级名册 / 端点 53 / RM5）的真实 MySQL 集成测试。
 *
 * 只覆盖"非真库证伪不了"的性质：
 *
 * 1. **时间上下文**：`asOfDate` 缺省 = 业务今天并被**原样回显**；显式 `termId` 时横截面
 *    固定为该学期**最后一天**（`query-readmodels.md` §2.1 H5），于是"学期末才入班"的行
 *    在按学期查时出现、在按今天查时消失——这正是 H5 要挡住的那类歧义；
 * 2. **两个计数永不合并**且只数 `ACTIVE`；
 * 3. **班级已到期但关系仍未收口**的行留在明细里、标记 `ENDED`、不占人数（提醒运维去收口）；
 * 4. **学籍行缺失**时该行仍返回、`studentName` 为 `null`（名册不得比事实更少）；
 * 5. **错误码**：班级不存在 ⇒ `20002`；显式 `termId` 不存在 ⇒ `20004`。
 *
 * ## 为什么用替身而不是真实 org
 *
 * 与 S2 的 `MembershipIntegrationTest` 同一取舍：真实组合（`OhsPortAdapters` 供给
 * `ClazzQueryPort`、真学期表）由组合根端到端 IT 证明；这里要能一眼分辨"名册读侧错了"
 * 与"org 的适配器接错了"。替身只回答事实（班级、学期起止），四级降级里的"优先升级型"
 * 刻意不实现（见 `InMemoryClazzQueryPort` 的 KDoc）。
 *
 * 本类**不加 `@Transactional`**（清场走 `@BeforeEach` 的 DELETE，与同目录其他 IT 一致）。
 */
@SpringBootTest(classes = [RosterIntegrationTest.TestApplication::class])
class RosterIntegrationTest {

    @SpringBootApplication
    @EntityScan("com.kmpc")
    @org.springframework.context.annotation.Import(AttendanceTransferTestConfiguration::class)
    class TestApplication {

        /** 固定时钟：业务今天恒为 2026-10-10，让"缺省 asOfDate"的断言不依赖运行日期。 */
        @Bean
        fun itClock(): Clock = Clock.fixed(Instant.parse("2026-10-10T00:00:00Z"), ZoneOffset.UTC)

        /** 班级/学期事实的替身（`ClazzQueryPort` 是必需外部依赖）。 */
        @Bean
        fun itClazzQueryPort(): InMemoryClazzQueryPort = InMemoryClazzQueryPort()
    }

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var studentCommands: StudentCommandHandler

    @Autowired private lateinit var membershipCommands: ClazzMembershipCommandHandler

    @Autowired private lateinit var roster: ClazzRosterQueryService

    @Autowired private lateinit var clazzes: InMemoryClazzQueryPort

    private val tenantA: Long = TestTenants.ENROLLMENT_A

    private val campusId: Long = 9_000_501L

    private val clazzA: Long = 9_000_501L

    private val clazzEnded: Long = 9_000_504L

    /** 解释学期：覆盖业务今天（2026-10-10），因此缺省查询也能解析出它。 */
    private val termAutumn: Long = 9_000_000_100L

    private val termAutumnFrom: LocalDate = LocalDate.of(2026, 9, 1)
    private val termAutumnTo: LocalDate = LocalDate.of(2027, 2, 5)

    /** 班级在"今天"已经读完了（结束学期已定、最后一天早于今天），但关系还开着。 */
    private val endedSessionTo: LocalDate = LocalDate.of(2026, 10, 5)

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

    // ── 时间上下文 ─────────────────────────────────────────────────────────

    @Test
    fun `缺省 asOfDate 是业务今天 原样回显 并解析出覆盖它的学期`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzA, "太阳班")

            val view = roster.roster(clazzId = clazzA, termId = null, asOfDate = null)

            assertEquals(LocalDate.of(2026, 10, 10), view.asOfDate, "未传 asOfDate 时必须回显业务今天")
            assertEquals(termAutumn, view.resolvedTermId, "解释学期必须由供应方按缺省时点解析")
            assertEquals("太阳班", view.clazzName, "班级名是原始班名，不是展示名")
            assertTrue(view.items.isEmpty(), "没有归属时名册为空，且不得编造行")
        }
    }

    @Test
    fun `显式 termId 时横截面是该学期最后一天 学期末才入班的行因此出现`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzA, "太阳班")
            val s1 = registerStudent("小明")
            assign(s1, clazzA, MembershipType.PRIMARY, termAutumnFrom)
            val s2 = registerStudent("小红")
            // 学期末（2026-12-01）才入班：今天查不到，按学期查必须在
            val lateMembershipId = assign(s2, clazzA, MembershipType.AUXILIARY, LocalDate.of(2026, 12, 1))

            val today = roster.roster(clazzId = clazzA, termId = null, asOfDate = null)
            assertEquals(LocalDate.of(2026, 10, 10), today.asOfDate)
            assertEquals(1, today.primaryCount)
            assertEquals(0, today.auxiliaryCount, "尚未生效的归属今天不算在读")
            assertTrue(today.items.none { it.membershipId == lateMembershipId })

            val byTerm = roster.roster(clazzId = clazzA, termId = termAutumn, asOfDate = null)
            assertEquals(termAutumnTo, byTerm.asOfDate, "H5：按 termId 查时横截面 = 学期最后一天")
            assertEquals(termAutumn, byTerm.resolvedTermId)
            assertEquals(1, byTerm.primaryCount)
            assertEquals(1, byTerm.auxiliaryCount)
            assertTrue(byTerm.items.any { it.membershipId == lateMembershipId }, "学期末的横截面必须包含该行")
        }
    }

    @Test
    fun `主班与辅助班分开计数 明细带派生结束日与学籍姓名`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzA, "太阳班")
            val s1 = registerStudent("小明")
            val s2 = registerStudent("小红")
            val primaryId = assign(s1, clazzA, MembershipType.PRIMARY, termAutumnFrom, gradeOverride = "中班")
            val auxiliaryId = assign(s2, clazzA, MembershipType.AUXILIARY, termAutumnFrom)

            val view = roster.roster(clazzId = clazzA, termId = null, asOfDate = null)

            assertEquals(1, view.primaryCount, "主班与辅助班永不合并")
            assertEquals(1, view.auxiliaryCount)
            assertEquals(listOf(primaryId, auxiliaryId), view.items.map { it.membershipId }, "按归属 id 升序")

            val primary = view.items.first()
            assertEquals(MembershipType.PRIMARY, primary.membershipType)
            assertEquals("小明", primary.studentName)
            assertNull(primary.validTo, "未闭合的关系 validTo 为空，不得用哨兵")
            assertEquals(termAutumnTo, primary.effectiveEndDate, "有效结束日 = min(validTo=空, 班级生效结束日)")
            assertEquals(MembershipEffectiveStatus.ACTIVE, primary.effectiveStatus)
            assertEquals("中班", primary.gradeOverride, "gradeOverride 原样透传（名册不做年级推导）")
            assertEquals(clazzA, primary.clazzId)
        }
    }

    // ── 到期但未收口 ───────────────────────────────────────────────────────

    @Test
    fun `班级已到期但关系仍未收口时 明细保留该行并标记 ENDED 且不计入人数`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzA, "太阳班")
            givenClazz(clazzEnded, "已读完的班", effectiveTo = endedSessionTo)
            val s1 = registerStudent("小明")
            val openRowId = assign(s1, clazzEnded, MembershipType.PRIMARY, termAutumnFrom)

            val view = roster.roster(clazzId = clazzEnded, termId = null, asOfDate = null)

            assertEquals(1, view.items.size, "关系还开着，行必须留在名册里提醒收口")
            val row = view.items.single()
            assertEquals(openRowId, row.membershipId)
            assertNull(row.validTo, "读侧不替运维收口：valid_to 仍为空")
            assertEquals(endedSessionTo, row.effectiveEndDate)
            assertEquals(MembershipEffectiveStatus.ENDED, row.effectiveStatus)
            assertEquals(0, view.primaryCount, "已到期的行不占人数")
            assertEquals(0, view.auxiliaryCount)
        }
    }

    // ── 学籍缺失 ───────────────────────────────────────────────────────────

    @Test
    fun `学籍行缺失时该行仍返回且 studentName 为空`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzA, "太阳班")
            val s1 = registerStudent("小明")
            val membershipId = assign(s1, clazzA, MembershipType.PRIMARY, termAutumnFrom)

            // 模拟数据破损：直接抹掉学籍行（归属行仍指向它）。名册的价值是如实反映
            // "这个班里有什么"，因此该行必须继续返回、姓名留空，而不是静默丢掉证据。
            MySqlTestSupport.execute(dataSource, "DELETE FROM t_student_$tenantA WHERE id = $s1")

            val view = roster.roster(clazzId = clazzA, termId = null, asOfDate = null)

            assertEquals(1, view.items.size, "学籍缺失不得让归属行消失")
            assertEquals(membershipId, view.items.single().membershipId)
            assertNull(view.items.single().studentName)
            assertEquals(1, view.primaryCount, "计数看的是归属行，不是学籍行")
        }
    }

    // ── 错误码 ─────────────────────────────────────────────────────────────

    @Test
    fun `班级不存在时 400 加 20002`() {
        TenantContext.runWith(tenantA) {
            val error = assertFailsWith<BizException> {
                roster.roster(clazzId = 9_999_999L, termId = null, asOfDate = null)
            }
            assertEquals(ErrorCode.CLAZZ_NOT_FOUND, error.errorCode)
        }
    }

    @Test
    fun `显式 termId 不存在时 400 加 20004`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzA, "太阳班")

            val error = assertFailsWith<BizException> {
                roster.roster(clazzId = clazzA, termId = 9_999_999L, asOfDate = null)
            }
            assertEquals(ErrorCode.ACADEMIC_TERM_NOT_FOUND, error.errorCode)
        }
    }

    // ── 夹具 ───────────────────────────────────────────────────────────────

    private fun givenClazz(
        clazzId: Long,
        name: String,
        effectiveTo: LocalDate? = termAutumnTo,
    ) {
        clazzes.putTerm(termAutumn, termAutumnFrom, termAutumnTo)
        clazzes.putClazz(
            clazzId = clazzId,
            campusId = campusId,
            name = name,
            startTermId = termAutumn,
            endTermId = if (effectiveTo == null) null else TEAM_END_TERM_ID,
            effectiveFromDate = termAutumnFrom,
            effectiveToDate = effectiveTo,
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
