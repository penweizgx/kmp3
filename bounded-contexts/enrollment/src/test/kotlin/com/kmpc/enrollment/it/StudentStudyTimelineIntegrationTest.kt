package com.kmpc.enrollment.it

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.ClazzStatus
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.enrollment.application.command.AssignStudentCmd
import com.kmpc.enrollment.application.command.ClazzMembershipCommandHandler
import com.kmpc.enrollment.application.command.EnrollmentCommandMeta
import com.kmpc.enrollment.application.command.LeaveSchoolCmd
import com.kmpc.enrollment.application.command.RegisterStudentCmd
import com.kmpc.enrollment.application.command.RemoveStudentCmd
import com.kmpc.enrollment.application.command.StudentCommandHandler
import com.kmpc.enrollment.application.query.StudentStudyTimelineQueryService
import com.kmpc.enrollment.domain.membership.MembershipEffectiveStatus
import com.kmpc.enrollment.domain.membership.MembershipType
import com.kmpc.enrollment.domain.student.StudentStatus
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
 * enrollment **学生就读轨迹**（端点 62 / RM10：班级 × 升级型学期展开）的真实 MySQL 集成测试。
 *
 * ## 它证的是"展开与相交"，不证年级怎么算
 *
 * 年级/展示名/越界告警都由 org 的 `ClazzGradePolicy` 产出，本模块只把它们**搬到段上**
 * （`query-readmodels.md` §2.4 的分工）。所以替身 [InMemoryClazzQueryPort.putTermSpan] 逐段
 * 给定派生值，本类断言的是 enrollment 这一层的六件事：**相交、截断、上界、排序、透传、加载次数**。
 * 真实链路（`P1` 起 + 2021~2026 十二个学期 ⇒ 一年级…六年级）由组合根端到端
 * `StudentStudyTimelineWiringE2EIT` 证明。
 *
 * 固定业务今天 = **2026-10-10**（`itClock`），与 `StudentClazzHistoryIntegrationTest` 同一刻度；
 * 用例的"未来学期不铺"断言全部落在**显式 `asOfDate`** 上，因此不受真实时钟漂移影响。
 *
 * 真库、不并发跑（`docs/TESTING.md`）：租户走保留号段 `TestTenants.ENROLLMENT_A`。
 */
@SpringBootTest(classes = [StudentStudyTimelineIntegrationTest.TestApplication::class])
class StudentStudyTimelineIntegrationTest {

    @SpringBootApplication
    @EntityScan("com.kmpc")
    @org.springframework.context.annotation.Import(AttendanceTransferTestConfiguration::class)
    class TestApplication {

        /** 固定时钟：业务今天恒为 2026-10-10。 */
        @Bean
        fun itClock(): Clock = Clock.fixed(Instant.parse("2026-10-10T00:00:00Z"), ZoneOffset.UTC)

        /** 班级/学期/逐学期段的替身。 */
        @Bean
        fun itClazzQueryPort(): InMemoryClazzQueryPort = InMemoryClazzQueryPort()
    }

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var studentCommands: StudentCommandHandler

    @Autowired private lateinit var membershipCommands: ClazzMembershipCommandHandler

    @Autowired private lateinit var timeline: StudentStudyTimelineQueryService

    @Autowired private lateinit var clazzes: InMemoryClazzQueryPort

    private val tenantA: Long = TestTenants.ENROLLMENT_A

    private val campusId: Long = 9_000_501L

    private val clazzPrimary: Long = 9_000_521L
    private val clazzTruncated: Long = 9_000_522L
    private val clazzAux: Long = 9_000_523L
    private val clazzGap: Long = 9_000_524L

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

    // ── 完整展开：六年 12 段 ────────────────────────────────────────────────

    @Test
    fun `六年十二段完整展开 同学年两学期同年级 逐段带学期坐标`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzPrimary, "星光班", effectiveFrom = y(2021, 9, 1), effectiveTo = null)
            givenSixYearAxis(clazzPrimary, "星光班")
            val studentId = registerStudent("林一鸣")
            assign(studentId, clazzPrimary, MembershipType.PRIMARY, y(2021, 9, 1))

            // 显式站在 2026 学年第二学期末（2027-07-08）看：六年整十年轴 12 段全部出行。
            // 计数器只圈住这一次查询——入班命令自己也会批量取班级快照（回执里的 clazzName）。
            val briefsBefore = clazzes.briefsCalls
            val spansBefore = clazzes.termSpanCalls
            val view = timeline.timeline(studentId, null, null, null, y(2027, 7, 8))

            assertEquals(12, view.total, "六学年 × 两学期 = 12 段")
            assertEquals(12, view.items.size)
            assertEquals(y(2027, 7, 8), view.asOfDate, "显式 asOfDate 必须回显")
            // R9 轴序：year 升序、同年第一学期在前
            assertEquals(
                listOf(2021, 2021, 2022, 2022, 2023, 2023, 2024, 2024, 2025, 2025, 2026, 2026),
                view.items.map { it.year },
            )
            assertEquals(listOf(1, 2, 1, 2, 1, 2, 1, 2, 1, 2, 1, 2), view.items.map { it.ordinalInYear })
            // **同学年不跳级**：第二学期与第一学期同年级（这就是"逐年查 54"要 N 次请求才能确认的事）
            assertEquals(
                listOf(
                    "一年级", "一年级", "二年级", "二年级", "三年级", "三年级",
                    "四年级", "四年级", "五年级", "五年级", "六年级", "六年级",
                ),
                view.items.map { it.derivedGrade },
            )
            assertEquals(listOf("P1", "P1", "P2", "P2", "P3", "P3", "P4", "P4", "P5", "P5", "P6", "P6"), view.items.map { it.derivedGradeLevel })
            assertEquals("一年级·星光班", view.items.first().derivedDisplayName)
            assertEquals("六年级·星光班", view.items.last().derivedDisplayName)
            // 段 = 学期区间（归属与在读期都没有截它）；termFromDate/ToDate 恒是**学期自己**的两端
            assertEquals(y(2021, 9, 1), view.items.first().segmentFrom)
            assertEquals(y(2022, 1, 21), view.items.first().segmentTo)
            assertEquals(y(2027, 2, 14), view.items.last().termFromDate)
            assertEquals(y(2027, 7, 8), view.items.last().termToDate)
            assertEquals(listOf("2021学年第一学期", "2026学年第二学期"), listOf(view.items.first().termName, view.items.last().termName))
            assertEquals("星光班", view.items.first().clazzName)
            assertEquals("演示第一小学", view.items.first().campusName, "校区名由供应侧随段带出")
            assertEquals(MembershipEffectiveStatus.ACTIVE, view.items.first().effectiveStatus)
            assertFalse(view.items.any { it.noTermCoverage }, "全部落在学期轴上")
            assertEquals(1, clazzes.briefsCalls - briefsBefore, "班级快照一次批量（R8 性能口径）")
            assertEquals(1, clazzes.termSpanCalls - spansBefore, "学期段一次批量，严禁逐行/逐学期回查")
        }
    }

    // ── R4：上界与"未来学期不铺" ───────────────────────────────────────────

    @Test
    fun `开放归属只展开到今天 未来学期不铺 末段截在 asOfDate`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzPrimary, "星光班", effectiveFrom = y(2021, 9, 1), effectiveTo = null)
            givenSixYearAxis(clazzPrimary, "星光班")
            val studentId = registerStudent("苏晚晴")
            assign(studentId, clazzPrimary, MembershipType.PRIMARY, y(2021, 9, 1))

            // 缺省 asOfDate = 业务今天 2026-10-10，落在 2026 学年第一学期（09-01~次年 01-21）中段。
            val view = timeline.timeline(studentId, null, null, null, null)

            assertEquals(y(2026, 10, 10), view.asOfDate, "缺省 asOfDate = 业务今天并回显")
            assertEquals(11, view.total, "已走过的 10 段 + 当前学期这一段；未来学期（2026 第二学期）不得出现")
            val last = view.items.last()
            assertEquals(2026, last.year)
            assertEquals(1, last.ordinalInYear)
            assertEquals(y(2026, 9, 1), last.segmentFrom)
            assertEquals(
                y(2026, 10, 10),
                last.segmentTo,
                "R4：末段截到今天，不宣称已经读完整个当前学期（termToDate 仍是学期自己的 2027-01-21）",
            )
            assertEquals(y(2027, 1, 21), last.termToDate)
            assertEquals("六年级", last.derivedGrade)
            assertFalse(view.items.any { it.year == 2026 && it.ordinalInYear == 2 })
        }
    }

    @Test
    fun `已闭合归属只展开到 validTo 之后学期一行不出`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzPrimary, "星光班", effectiveFrom = y(2021, 9, 1), effectiveTo = null)
            givenSixYearAxis(clazzPrimary, "星光班")
            val studentId = registerStudent("何知遥")
            val membershipId = assign(studentId, clazzPrimary, MembershipType.PRIMARY, y(2021, 9, 1))
            // 2023-04-30 闭合：正落在 2022 学年第二学期（2023-02-14~2023-07-08）中段
            membershipCommands.handle(
                RemoveStudentCmd(meta = meta(), membershipId = membershipId, validTo = y(2023, 4, 30), reason = "转学"),
            )

            val view = timeline.timeline(studentId, null, null, null, y(2026, 10, 10))

            assertEquals(
                listOf("一年级", "一年级", "二年级", "二年级"),
                view.items.map { it.derivedGrade },
                "闭合归属只展开到 validTo，后面的学期不出行",
            )
            assertEquals(y(2023, 4, 30), view.items.last().segmentTo)
            assertEquals(y(2023, 7, 8), view.items.last().termToDate, "学期自己的两端仍原样回显")
            assertTrue(
                view.items.all { it.effectiveStatus == MembershipEffectiveStatus.ENDED },
                "归属已闭合 ⇒ 每一行都是 ENDED（与 54 同一归属级口径）",
            )
        }
    }

    // ── 班级在读期截断（R2 第三重相交） ────────────────────────────────────

    @Test
    fun `班级 endTermId 已定 段被在读期截断 超出的一行不出`() {
        TenantContext.runWith(tenantA) {
            // 在读期 2021-09-01 ~ 2023-01-21（= 2022 学年第一学期的止日）
            givenClazz(clazzTruncated, "晨光班", effectiveFrom = y(2021, 9, 1), effectiveTo = y(2023, 1, 21))
            // 替身**刻意登记四段**（含在读期之外的 2022 第二学期、2023 第一学期）：
            // 证明截断是 enrollment 的相交结果，不是替身预先筛掉的。
            givenAxisRange(
                clazzId = clazzTruncated,
                clazzName = "晨光班",
                years = listOf(2021, 2022, 2023),
                level0 = "P1",
                grade0 = "一年级",
                stopAfterYears = 2023,
            )
            val studentId = registerStudent("叶知秋")
            assign(studentId, clazzTruncated, MembershipType.PRIMARY, y(2021, 9, 1))

            val view = timeline.timeline(studentId, null, null, null, y(2026, 10, 10))

            assertEquals(listOf("一年级", "一年级", "二年级"), view.items.map { it.derivedGrade })
            assertEquals(y(2023, 1, 21), view.items.last().segmentTo, "末段被班级在读期终点截断")
            assertEquals(3, view.total)
            assertFalse(view.items.any { it.year == 2022 && it.ordinalInYear == 2 }, "2023-02-14 起的学期已在读期之外")
        }
    }

    // ── R6：越出年级域 ─────────────────────────────────────────────────────

    @Test
    fun `越出年级域不报错 告警与空年级原样透传 展示名回退班名`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzPrimary, "星光班", effectiveFrom = y(2021, 9, 1), effectiveTo = null)
            givenSixYearAxis(clazzPrimary, "星光班")
            // 2027 学年：越过 P6 的年级域 ⇒ 供应方给 graduationWarning、年级为空、展示名回退班名
            givenAxisRange(
                clazzId = clazzPrimary,
                clazzName = "星光班",
                years = listOf(2027),
                level0 = "P1",
                grade0 = "一年级",
                stopAfterYears = 2027,
                beyondGradeDomain = true,
            )
            val studentId = registerStudent("郑亦航")
            assign(studentId, clazzPrimary, MembershipType.PRIMARY, y(2021, 9, 1))

            val view = timeline.timeline(studentId, null, null, null, y(2027, 9, 5))

            val last = view.items.last()
            assertEquals(2027, last.year)
            assertTrue(last.graduationWarning, "越出年级域 ⇒ 告警")
            assertNull(last.derivedGrade, "越界 ⇒ 年级为 null（不编一个年级）")
            assertNull(last.derivedGradeLevel)
            assertEquals("星光班", last.derivedDisplayName, "展示名回退班名")
            assertEquals("已超出该校区年级域", last.graduationWarningText)
            assertEquals(y(2027, 9, 1), last.segmentFrom)
            assertEquals(y(2027, 9, 5), last.segmentTo)
            assertEquals(13, view.total, "越界行也是轨迹的一部分，不报错、不丢行")
        }
    }

    // ── §3.4：无学期覆盖行 ─────────────────────────────────────────────────

    @Test
    fun `归属整条落在学期轴之外 保留一行 noTermCoverage 且追加在末尾`() {
        TenantContext.runWith(tenantA) {
            // 主班：临时班，六年轴 2021~2026，开放归属
            givenClazz(clazzGap, "临时班", effectiveFrom = y(2021, 9, 1), effectiveTo = null)
            givenSixYearAxis(clazzGap, "临时班")
            // 辅班所在班的轴只登记到 2026 学年（最晚 2027-07-08 结束）：
            // 供应方**确实把这些段发回来了**（它们落在请求窗口内），是 enrollment 的相交把它们裁掉的
            // ⇒ 这一行证明的是"不相交 ⇒ 无覆盖行"，不是"替身没登记"。
            givenClazz(clazzAux, "月亮班", effectiveFrom = y(2021, 9, 1), effectiveTo = null)
            givenAxisRange(clazzAux, "月亮班", years = listOf(2026), level0 = "P6", grade0 = "六年级", stopAfterYears = 2026)
            val studentId = registerStudent("秦时月")
            assign(studentId, clazzGap, MembershipType.PRIMARY, y(2021, 9, 1))
            // 暑假辅班：2027-08-01 ~ 2027-08-20，整个落在学期轴的暑假缝隙里
            val gapMembership = assign(studentId, clazzAux, MembershipType.AUXILIARY, y(2027, 8, 1))
            membershipCommands.handle(
                RemoveStudentCmd(meta = meta(), membershipId = gapMembership, validTo = y(2027, 8, 20), reason = "暑托"),
            )

            val view = timeline.timeline(studentId, null, null, null, y(2027, 8, 20))

            val uncovered = view.items.filter { it.noTermCoverage }
            assertEquals(1, uncovered.size, "与任何学期都不相交的归属保留一行，不静默丢弃")
            val row = uncovered.first()
            assertEquals(clazzAux, row.clazzId)
            assertNull(row.termId)
            assertNull(row.termName)
            assertNull(row.year)
            assertNull(row.ordinalInYear)
            assertNull(row.termFromDate)
            assertNull(row.termToDate)
            assertEquals(y(2027, 8, 1), row.segmentFrom)
            assertEquals(y(2027, 8, 20), row.segmentTo)
            assertEquals(y(2027, 8, 20), row.validTo, "归属自己的 validTo 原样回显，与段一致")
            assertNull(row.derivedGrade, "没有解释学期就没有年级")
            assertEquals("月亮班", row.derivedDisplayName, "展示名回退班名")
            assertFalse(row.graduationWarning, "没有学期坐标就没有越界判定，不编一个告警")
            assertNull(row.campusName, "不为无学期行单独回查校区（那会破坏常数加载口径）")
            assertEquals(12, view.items.count { !it.noTermCoverage }, "主班六年 12 段照常展开，不受辅班影响")
            assertEquals(view.items.size, view.items.indexOf(row) + 1, "无学期覆盖行追加在末尾")
            assertTrue(view.items.first().noTermCoverage.not())
        }
    }

    // ── R7：gradeOverride 只透传 ───────────────────────────────────────────

    @Test
    fun `gradeOverride 原样透传 不参与派生`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzPrimary, "星光班", effectiveFrom = y(2021, 9, 1), effectiveTo = null)
            givenSixYearAxis(clazzPrimary, "星光班")
            val studentId = registerStudent("许若涵")
            membershipCommands.handle(
                AssignStudentCmd(
                    meta = meta(),
                    studentId = studentId,
                    clazzId = clazzPrimary,
                    membershipType = MembershipType.PRIMARY,
                    validFrom = y(2021, 9, 1),
                    gradeOverride = "跳级到三年级",
                ),
            )

            val view = timeline.timeline(studentId, null, null, null, y(2022, 1, 21))

            assertEquals(1, view.total)
            val item = view.items.first()
            assertEquals("跳级到三年级", item.gradeOverride, "D4：override 原样下发")
            assertEquals("一年级", item.derivedGrade, "派生值不受 override 影响")
            assertEquals("P1", item.derivedGradeLevel)
            assertEquals("一年级·星光班", item.derivedDisplayName)
        }
    }

    // ── 多班：轴交错 + 归属级并列序 ────────────────────────────────────────

    @Test
    fun `两条归属并行时按学期轴交错 同学期内按 validFrom 再按归属号`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzPrimary, "星光班", effectiveFrom = y(2021, 9, 1), effectiveTo = null)
            givenSixYearAxis(clazzPrimary, "星光班")
            givenClazz(clazzAux, "月亮班", effectiveFrom = y(2021, 9, 1), effectiveTo = null)
            givenAxisRange(clazzAux, "月亮班", years = listOf(2022, 2023), level0 = "P2", grade0 = "二年级", stopAfterYears = 2023)
            val studentId = registerStudent("罗司晨")
            val auxMembership = assign(studentId, clazzAux, MembershipType.AUXILIARY, y(2022, 9, 5))
            val primaryMembership = assign(studentId, clazzPrimary, MembershipType.PRIMARY, y(2021, 9, 1))

            // 站在 2022 学年第一学期末看：该学期同时挂着主班与辅班
            val view = timeline.timeline(studentId, null, null, null, y(2022, 10, 1))
            val firstTerm2022 = view.items.filter { it.year == 2022 && it.ordinalInYear == 1 }

            assertEquals(2, firstTerm2022.size, "同一学期两行，按轴交错而不是先铺完一条归属")
            assertEquals(
                listOf(primaryMembership to clazzPrimary, auxMembership to clazzAux),
                firstTerm2022.map { it.membershipId to it.clazzId },
                "同学期内 validFrom 早的在前（主班 2021-09-01 早于辅班 2022-09-05）；辅班故意后登记，证明排序不靠登记先后",
            )
            assertEquals(listOf("二年级·星光班", "二年级·月亮班"), firstTerm2022.map { it.derivedDisplayName })
            assertEquals(1, clazzes.termSpanCalls, "两个班仍然只批量取一次段")
        }
    }

    // ── R5：from/to 与 membershipType 过滤的是归属 ──────────────────────────

    @Test
    fun `from to 与 membershipType 过滤的是归属的 validFrom 与 54 同口径`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzPrimary, "星光班", effectiveFrom = y(2021, 9, 1), effectiveTo = null)
            givenSixYearAxis(clazzPrimary, "星光班")
            givenClazz(clazzAux, "月亮班", effectiveFrom = y(2021, 9, 1), effectiveTo = null)
            givenAxisRange(clazzAux, "月亮班", years = listOf(2024), level0 = "P4", grade0 = "四年级", stopAfterYears = 2024)
            val studentId = registerStudent("温言")
            assign(studentId, clazzPrimary, MembershipType.PRIMARY, y(2021, 9, 1))
            assign(studentId, clazzAux, MembershipType.AUXILIARY, y(2024, 9, 1))

            val all = timeline.timeline(studentId, null, null, null, y(2025, 1, 1))
            // asOfDate 2025-01-01 落在 2024 学年第一学期中段：主班 7 段（2021 上…2024 上），辅班 1 段
            assertEquals(8, all.total, "主班 7 段 + 辅班 2024 第一学期 1 段")

            // from=2024-01-01：主班 validFrom=2021-09-01 被整条过滤掉，尽管它在 2024 之后还有段
            val fromFiltered = timeline.timeline(studentId, y(2024, 1, 1), null, null, y(2025, 1, 1))
            assertEquals(1, fromFiltered.total, "R5：过滤的是事实（validFrom），不是段")
            assertEquals(clazzAux, fromFiltered.items.single().clazzId)

            val toFiltered = timeline.timeline(studentId, null, y(2023, 12, 31), null, y(2025, 1, 1))
            assertEquals(7, toFiltered.total, "辅班 validFrom 在 to 之后 ⇒ 整条不出现（主班自己的段不受 to 影响）")
            assertTrue(toFiltered.items.all { it.clazzId == clazzPrimary })

            val primaryOnly = timeline.timeline(studentId, null, null, MembershipType.PRIMARY, y(2025, 1, 1))
            assertEquals(7, primaryOnly.total)
            assertTrue(primaryOnly.items.all { it.membershipType == MembershipType.PRIMARY })
        }
    }

    // ── 空轨迹与错误码 ─────────────────────────────────────────────────────

    @Test
    fun `没有任何归属时返回空轨迹 asOfDate 仍然回显`() {
        TenantContext.runWith(tenantA) {
            val studentId = registerStudent("尚无一")

            val view = timeline.timeline(studentId, null, null, null, null)

            assertEquals(studentId, view.studentId)
            assertEquals("尚无一", view.studentName)
            assertEquals(0, view.total)
            assertTrue(view.items.isEmpty())
            assertEquals(y(2026, 10, 10), view.asOfDate)
            assertEquals(0, clazzes.termSpanCalls, "没有关系就不必去问学期轴")
        }
    }

    @Test
    fun `学生不存在 50001`() {
        TenantContext.runWith(tenantA) {
            val error = assertFailsWith<BizException> {
                timeline.timeline(9_999_999_999L, null, null, null, null)
            }
            assertEquals(ErrorCode.STUDENT_NOT_FOUND, error.errorCode)
        }
    }

    @Test
    fun `班级缺失时 20002 不静默编展示名`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzPrimary, "星光班", effectiveFrom = y(2021, 9, 1), effectiveTo = null)
            givenSixYearAxis(clazzPrimary, "星光班")
            val studentId = registerStudent("陈破窗")
            assign(studentId, clazzPrimary, MembershipType.PRIMARY, y(2021, 9, 1))
            clazzes.removeClazz(clazzPrimary)

            val error = assertFailsWith<BizException> {
                timeline.timeline(studentId, null, null, null, y(2026, 10, 10))
            }
            assertEquals(ErrorCode.CLAZZ_NOT_FOUND, error.errorCode)
        }
    }

    @Test
    fun `学生已离校 轨迹只展开到离校闭合日 状态原样回显`() {
        TenantContext.runWith(tenantA) {
            givenClazz(clazzPrimary, "星光班", effectiveFrom = y(2021, 9, 1), effectiveTo = null)
            givenSixYearAxis(clazzPrimary, "星光班")
            val studentId = registerStudent("既往不咎")
            assign(studentId, clazzPrimary, MembershipType.PRIMARY, y(2021, 9, 1))
            // 离校（EC5）把开放归属闭合在 min(leftDate, 班级在读期终点)
            studentCommands.handle(
                LeaveSchoolCmd(meta = meta(), studentId = studentId, leftDate = y(2025, 6, 30), reason = "随迁"),
            )

            val view = timeline.timeline(studentId, null, null, null, y(2026, 10, 10))

            assertEquals(StudentStatus.LEFT, view.studentStatus, "学籍状态原样回显，不因为轨迹是历史就改写它")
            assertEquals(8, view.total, "2021~2024 四学年：7 个整段 + 2024 学年第二学期截到 2025-06-30")
            assertEquals(y(2025, 6, 30), view.items.last().segmentTo)
            assertEquals("四年级", view.items.last().derivedGrade)
            assertTrue(
                view.items.all { it.effectiveStatus == MembershipEffectiveStatus.ENDED },
                "离校学生的历史是档案的本分：一行不裁，但每行都是 ENDED",
            )
        }
    }

    @Test
    fun `调班前后年级连续 展开不需要为调班留级做任何特例`() {
        TenantContext.runWith(tenantA) {
            // 原班：星光班，2021-09-01 入班，2023-01-21（2022 学年第一学期末）转出
            givenClazz(clazzPrimary, "星光班", effectiveFrom = y(2021, 9, 1), effectiveTo = null)
            givenSixYearAxis(clazzPrimary, "星光班")
            // 新班：月亮班，2023-02-14（2022 学年第二学期开始）接上
            givenClazz(clazzAux, "月亮班", effectiveFrom = y(2021, 9, 1), effectiveTo = null)
            givenAxisRange(clazzAux, "月亮班", years = listOf(2022, 2023), level0 = "P2", grade0 = "二年级", stopAfterYears = 2023)
            val studentId = registerStudent("周续学")
            val old = assign(studentId, clazzPrimary, MembershipType.PRIMARY, y(2021, 9, 1))
            membershipCommands.handle(
                RemoveStudentCmd(meta = meta(), membershipId = old, validTo = y(2023, 1, 21), reason = "调班"),
            )
            assign(studentId, clazzAux, MembershipType.PRIMARY, y(2023, 2, 14))

            val view = timeline.timeline(studentId, null, null, null, y(2024, 1, 21))

            // 两条 PRIMARY 归属、两个班，但在学期轴上首尾相接：年级连续、无空洞、无重复
            assertEquals(
                listOf("一年级", "一年级", "二年级", "二年级", "三年级"),
                view.items.map { it.derivedGrade },
                "换班那一年两学期分属两个班，年级照样一学期一级",
            )
            assertEquals(
                listOf(clazzPrimary, clazzPrimary, clazzPrimary, clazzAux, clazzAux),
                view.items.map { it.clazzId },
                "换班发生在学期边界上：轴序自己就把两个班排成连续轨迹",
            )
            assertEquals("二年级·星光班", view.items[2].derivedDisplayName)
            assertEquals("二年级·月亮班", view.items[3].derivedDisplayName)
            assertEquals(y(2023, 1, 21), view.items[2].segmentTo, "转出截在学期末")
            assertEquals(y(2023, 2, 14), view.items[3].segmentFrom, "接续从下一学期开始")
            assertEquals(y(2024, 1, 21), view.items[4].segmentTo)
            assertEquals(2, view.items.map { it.membershipId }.distinct().size)
        }
    }

    // ── 夹具 ───────────────────────────────────────────────────────────────

    private fun givenClazz(
        clazzId: Long,
        name: String,
        effectiveFrom: LocalDate?,
        effectiveTo: LocalDate?,
    ) {
        clazzes.putClazz(
            clazzId = clazzId,
            campusId = campusId,
            name = name,
            clazzType = ClazzType.PROMOTION,
            status = ClazzStatus.ACTIVE,
            startTermId = termId(2021, 1),
            endTermId = if (effectiveTo == null) null else termId(2023, 1),
            capacity = 45,
            effectiveFromDate = effectiveFrom,
            effectiveToDate = effectiveTo,
        )
    }

    /**
     * 六年 × 两学期 = 12 段升级型学期轴（与本机演示数据同刻度）：
     * 第一学期 `year-09-01 ~ (year+1)-01-21`、第二学期 `(year+1)-02-14 ~ (year+1)-07-08`，
     * 同学年两学期**同年级**（不跳级）。
     */
    private fun givenSixYearAxis(clazzId: Long, clazzName: String) {
        givenAxisRange(
            clazzId = clazzId,
            clazzName = clazzName,
            years = (2021..2026).toList(),
            level0 = "P1",
            grade0 = "一年级",
            stopAfterYears = 2026,
        )
    }

    /**
     * 登记 `[years]` 这些学年的两学期段，年级按"每学年进一级"从 [level0]/[grade0] 推。
     *
     * [beyondGradeDomain] = true 时整段按越界形状登记（年级 null、展示名回退班名、带告警），
     * 那是替身**照抄供应方的输出形状**，不是重实现年级策略。
     */
    private fun givenAxisRange(
        clazzId: Long,
        clazzName: String,
        years: List<Int>,
        level0: String,
        grade0: String,
        stopAfterYears: Int,
        beyondGradeDomain: Boolean = false,
    ) {
        val baseLevel = level0.substring(1).toInt()
        val gradeNames = listOf("一年级", "二年级", "三年级", "四年级", "五年级", "六年级")
        years.forEachIndexed { index, year ->
            val step = index
            val level = "P${baseLevel + step}"
            val grade = gradeNames.getOrElse(baseLevel + step - 1) { null }
            listOf(
                Triple(1, LocalDate.of(year, 9, 1), LocalDate.of(year + 1, 1, 21)),
                Triple(2, LocalDate.of(year + 1, 2, 14), LocalDate.of(year + 1, 7, 8)),
            ).forEach { (ordinal, from, to) ->
                clazzes.putTermSpan(
                    clazzId = clazzId,
                    termId = termId(year, ordinal),
                    termName = "${year}学年第${if (ordinal == 1) "一" else "二"}学期",
                    year = year,
                    ordinalInYear = ordinal,
                    termFromDate = from,
                    termToDate = to,
                    derivedGradeLevel = if (beyondGradeDomain) null else level,
                    derivedGrade = if (beyondGradeDomain) null else grade,
                    derivedDisplayName = if (beyondGradeDomain) clazzName else "$grade·$clazzName",
                    campusName = "演示第一小学",
                    graduationWarning = beyondGradeDomain,
                    graduationWarningText = if (beyondGradeDomain) "已超出该校区年级域" else null,
                )
            }
        }
        // 轴之外的未来学期不出行：断言"不铺未来"要能区分"没登记"与"登记了但被裁掉"。
        // 因此 [stopAfterYears] 之后的年份**不登记**，由 R4 的断言改用已有轴段验证。
        check(years.last() <= stopAfterYears)
    }

    /** 学期号：`9_000_000_5YYO`（YY = 年份后两位，O = 学年内序号）。 */
    private fun termId(year: Int, ordinal: Int): Long = 9_000_000_500L + (year - 2000) * 10L + ordinal

    private fun y(year: Int, month: Int, day: Int): LocalDate = LocalDate.of(year, month, day)

    private fun registerStudent(name: String): Long =
        studentCommands.handle(
            RegisterStudentCmd(meta = meta(), name = name, birthDate = LocalDate.of(2015, 4, 12), guardians = testGuardians),
        ).studentId

    private fun assign(
        studentId: Long,
        clazzId: Long,
        membershipType: MembershipType,
        validFrom: LocalDate,
    ): Long = membershipCommands.handle(
        AssignStudentCmd(
            meta = meta(),
            studentId = studentId,
            clazzId = clazzId,
            membershipType = membershipType,
            validFrom = validFrom,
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
}
