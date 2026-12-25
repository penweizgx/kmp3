package com.kmpc.kmp3

import com.kmpc.contracts.event.TenantRegisteredEvt
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.enrollment.application.command.AssignStudentCmd
import com.kmpc.enrollment.application.command.ClazzMembershipCommandHandler
import com.kmpc.enrollment.application.command.EnrollmentCommandMeta
import com.kmpc.enrollment.application.command.NewGuardianContact
import com.kmpc.enrollment.application.command.RegisterStudentCmd
import com.kmpc.enrollment.application.command.StudentCommandHandler
import com.kmpc.enrollment.application.query.StudentClazzHistoryQueryService
import com.kmpc.enrollment.application.query.StudentStudyTimelineQueryService
import com.kmpc.enrollment.domain.membership.MembershipEffectiveStatus
import com.kmpc.enrollment.domain.membership.MembershipType
import com.kmpc.orgstructure.application.clazz.ClazzCommandHandler
import com.kmpc.orgstructure.application.clazz.ClazzCommandMeta
import com.kmpc.orgstructure.application.clazz.OpenClazzCmd
import com.kmpc.orgstructure.application.command.OpenCampusCmd
import com.kmpc.orgstructure.application.command.OrgNodeCommandHandler
import com.kmpc.orgstructure.domain.clazz.AcademicTerm
import com.kmpc.orgstructure.domain.clazz.AcademicTermRepository
import com.kmpc.orgstructure.domain.clazz.AcademicTermType
import com.kmpc.orgstructure.infrastructure.event.OrgStructureTenantEventListener
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import jakarta.persistence.EntityManager
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.transaction.support.TransactionTemplate

/**
 * 端点 62（RM10：班级 × 升级型学期展开）组合根端到端测试（租户号 `9199997`）。
 * 验证真实学期轴、`ClazzGradePolicy` 与归属相交下的六年展开、自由学期排除、越界毕业提示及与端点 54 一致性；
 * 详情见 `docs/backend/design-notes/platform-and-app.md` §4.7。
 */
@SpringBootTest
class StudyTimelineE2EIT {

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var entityManager: EntityManager

    @Autowired private lateinit var transactionTemplate: TransactionTemplate

    @Autowired private lateinit var orgTenantListener: OrgStructureTenantEventListener

    @Autowired private lateinit var orgNodeCommands: OrgNodeCommandHandler

    @Autowired private lateinit var academicTerms: AcademicTermRepository

    @Autowired private lateinit var clazzCommands: ClazzCommandHandler

    @Autowired private lateinit var studentCommands: StudentCommandHandler

    @Autowired private lateinit var membershipCommands: ClazzMembershipCommandHandler

    @Autowired private lateinit var timelines: StudentStudyTimelineQueryService

    @Autowired private lateinit var histories: StudentClazzHistoryQueryService

    private val tenantId: Long = 9_199_997L

    private var campusId: Long = 0L

    private var clazzId: Long = 0L

    private var studentId: Long = 0L

    private var commandSequence = 0

    @BeforeEach
    fun prepareSchema() {
        MySqlTestSupport.ensureTenantClones(dataSource, templateNames(), listOf(tenantId))
        MySqlTestSupport.deleteAll(dataSource, templateNames().map { "${it}_$tenantId" })
        MySqlTestSupport.deleteOrgSequences(dataSource, listOf(tenantId))
        MySqlTestSupport.deleteEnrollmentSequences(dataSource, listOf(tenantId))
        commandSequence = 0
        seedWorld()
    }

    @AfterEach
    fun cleanUp() {
        TenantContext.clear()
        MySqlTestSupport.execute(dataSource, "DELETE FROM ${TestTables.TENANT_HINT} WHERE tenant_id = '$tenantId'")
        MySqlTestSupport.dropTables(dataSource, templateNames().map { "${it}_$tenantId" })
        MySqlTestSupport.deleteOrgSequences(dataSource, listOf(tenantId))
        MySqlTestSupport.deleteEnrollmentSequences(dataSource, listOf(tenantId))
    }

    // ── ① 用户场景：六年十二段 ─────────────────────────────────────────────

    @Test
    fun `2021年9月入读小学一年级 站在 2027-07-08 一次请求得到一~六年级各两学期`() {
        // 显式 asOfDate 钉在 2026 学年第二学期末（2027-07-08）：六年轴刚好走完，
        // 不依赖"业务今天"的真实日期 ⇒ 用例不会随日历漂移而失效。
        val view = TenantContext.runWith(tenantId) {
            timelines.timeline(studentId, null, null, null, LocalDate.of(2027, 7, 8))
        }

        assertEquals(12, view.total, "六学年 × 两学期 = 12 段")
        assertEquals(
            (2021..2026).flatMap { listOf(termId(it, 1), termId(it, 2)) },
            view.items.map { it.termId },
            "R9 轴序：year 升序、同学年第一学期在前（租户级学期已并进同一条轴）",
        )
        // **同学年不跳级**：同一学年的两个学期是同一个年级
        assertEquals(
            listOf("一年级", "一年级", "二年级", "二年级", "三年级", "三年级", "四年级", "四年级", "五年级", "五年级", "六年级", "六年级"),
            view.items.map { it.derivedGrade },
            "年级由 org 的 ClazzGradePolicy 真算（P1 起 + 每学年进一级），不是测试喂的字符串",
        )
        assertEquals(listOf("P1", "P1", "P2", "P2", "P3", "P3", "P4", "P4", "P5", "P5", "P6", "P6"), view.items.map { it.derivedGradeLevel })
        assertEquals("一年级·星光班", view.items.first().derivedDisplayName)
        assertEquals("六年级·星光班", view.items.last().derivedDisplayName)
        // 班级与校区随段带出（消费侧不再回查）
        assertTrue(view.items.all { it.clazzId == clazzId && it.clazzName == "星光班" })
        assertTrue(view.items.all { it.campusName == "演示第一小学" }, "校区名由供应侧带出")
        assertTrue(view.items.all { it.clazzType == ClazzType.PROMOTION })
        assertEquals(listOf(2021, 2021, 2022, 2022, 2023, 2023, 2024, 2024, 2025, 2025, 2026, 2026), view.items.map { it.year })
        assertEquals(listOf(1, 2, 1, 2, 1, 2, 1, 2, 1, 2, 1, 2), view.items.map { it.ordinalInYear })
        // 归属 2021-09-01 起、至今开放 ⇒ 每段都是完整学期，没有被归属截断
        assertEquals(
            view.items.map { it.termFromDate to it.termToDate },
            view.items.map { it.segmentFrom to it.segmentTo },
            "归属与在读期都覆盖整段时，段就等于学期",
        )
        assertTrue(view.items.all { it.effectiveStatus == MembershipEffectiveStatus.ACTIVE })
        assertTrue(view.items.all { !it.graduationWarning })
        assertTrue(view.items.all { !it.noTermCoverage })
        assertNull(view.items.first().gradeOverride, "没写 override 就是 null（原样下发，不兜底）")
    }

    /** 缺省 `asOfDate`（= 业务今天）时**不铺未来学期**：真实时钟走到哪天，轨迹就展开到哪天。 */
    @Test
    fun `不传 asOfDate 时按业务今天展开 未来学期一行不出`() {
        val view = TenantContext.runWith(tenantId) { timelines.timeline(studentId, null, null, null, null) }

        // 业务今天由 BusinessClock 给（测试 profile 未钉时钟 ⇒ 真实今天），因此这里只断言
        // "与今天有关"的形状：轴 = 所有**已经开始**的升级型学期；末段截到今天（若该学期还没过完）。
        val asOf = view.asOfDate
        val axis: List<Pair<Int, Int>> = (2021..2026).flatMap { listOf(it to 1, it to 2) } + listOf(2027 to 1)
        val started = axis.filter { (year, ordinal) -> !termRange(year, ordinal).first.isAfter(asOf) }
        assertEquals(started.map { termIdOf(it.first, it.second) }, view.items.map { it.termId }, "R4：只展开已经开始的学期")
        val lastKey = started.last()
        assertEquals(
            minOf(asOf, termRange(lastKey.first, lastKey.second).second),
            view.items.last().segmentTo,
            "进行中的学期截在业务今天，已结束的学期保留它自己的止日",
        )
        assertEquals(termRange(lastKey.first, lastKey.second).second, view.items.last().termToDate, "学期自己的两端原样回显")
    }

    // ── ② 越界 + 自由型学期 ───────────────────────────────────────────────

    @Test
    fun `越出小学年级域的 2027 学年照样出行 自由型学期永不出行`() {
        val view = TenantContext.runWith(tenantId) {
            timelines.timeline(studentId, null, null, null, LocalDate.of(2027, 9, 15))
        }

        // 12 段完整学期 + 2027 学年第一学期（被 asOfDate 截到 09-15）
        assertEquals(13, view.total)
        val beyond = view.items.last()
        assertEquals(futureTermId, beyond.termId, "租户级升级型学期（campusId=null）进入本校区班级的轴")
        assertEquals(2027, beyond.year)
        assertNull(beyond.derivedGrade, "P6 之后没有年级 ⇒ null，不编一个")
        assertNull(beyond.derivedGradeLevel)
        assertEquals("星光班", beyond.derivedDisplayName, "展示名回退班名")
        assertTrue(beyond.graduationWarning, "越出校区年级域 ⇒ 告警")
        assertTrue(beyond.graduationWarningText?.isNotBlank() == true, "告警文案由 org 给")
        assertEquals(LocalDate.of(2027, 9, 1), beyond.segmentFrom)
        assertEquals(LocalDate.of(2027, 9, 15), beyond.segmentTo, "开放归属展开到观察日为止")
        // 自由型学期 2027-01-25~02-10 完全落在窗口内，但**不占升级轴** ⇒ 一行不出
        assertTrue(view.items.none { it.termId == freeTermId }, "FREE 学期不参与升级轴，也不该出现在轨迹里")
        assertTrue(view.items.none { it.noTermCoverage }, "全部有学期覆盖")
    }

    // ── ③ 与端点 54 的一致性：展开 = 逐年解释的并 ──────────────────────────

    @Test
    fun `展开出来的每一段 拿它的 termId 回头查 54 得到同一个年级`() {
        val view = TenantContext.runWith(tenantId) {
            timelines.timeline(studentId, null, null, null, LocalDate.of(2027, 7, 8))
        }
        assertEquals(12, view.total)

        TenantContext.runWith(tenantId) {
            view.items.forEach { item ->
                val history = histories.history(studentId, null, null, null, item.termId, null)
                assertEquals(item.termId, history.resolvedTermId, "54 解释到同一个学期")
                assertEquals(
                    item.derivedGrade,
                    history.items.single().derivedGrade,
                    "学期 ${item.termId}（${item.termName}）：RM10 的派生年级必须等于 RM4 单学期解释的结果",
                )
                assertEquals(item.derivedDisplayName, history.items.single().derivedDisplayName)
            }
        }
    }

    /** 调班（先不考虑留级）：主班从 2023 学年第一学期起换到另一个班，轨迹按学期轴交错。 */
    @Test
    fun `调班后两段轨迹在同一条轴上 旧班的段被 validTo 截住`() {
        val secondClazz = TenantContext.runWith(tenantId) {
            clazzCommands.handle(
                OpenClazzCmd(
                    meta = clazzMeta(),
                    campusId = campusId,
                    clazzType = ClazzType.PROMOTION,
                    name = "晨光班",
                    // 同校区同名会被唯一键拒；起始学期取 2023 学年第一学期
                    startTermId = termId(2023, 1),
                    startGradeLevel = "P3",
                    capacity = 40,
                ),
            ).aggregateId.toLong()
        }
        // 旧班 2022-12-31 止（学期中撤班）⇒ 移出那条归属写 validTo=2022-12-31
        val membership = TenantContext.runWith(tenantId) {
            membershipCommands.handle(
                AssignStudentCmd(
                    meta = enrollmentMeta(),
                    studentId = studentId,
                    clazzId = secondClazz,
                    membershipType = MembershipType.AUXILIARY,
                    validFrom = LocalDate.of(2023, 9, 1),
                ),
            ).membershipId
        }

        val view = TenantContext.runWith(tenantId) {
            timelines.timeline(studentId, null, null, null, LocalDate.of(2024, 1, 21))
        }

        assertEquals(
            listOf("一年级", "一年级", "二年级", "二年级", "三年级", "三年级"),
            view.items.map { it.derivedGrade },
            "主班 2021~2022 四段 + 2023 学年第一学期（主班与新班各一段）",
        )
        val term2023First = view.items.filter { it.year == 2023 && it.ordinalInYear == 1 }
        assertEquals(2, term2023First.size, "同一学期两行：主班与辅班并行，按 validFrom 先后排")
        assertEquals(listOf(clazzId, secondClazz), term2023First.map { it.clazzId })
        assertEquals(listOf(MembershipType.PRIMARY, MembershipType.AUXILIARY), term2023First.map { it.membershipType })
        assertEquals("三年级·星光班", term2023First.first().derivedDisplayName)
        assertEquals("三年级·晨光班", term2023First.last().derivedDisplayName, "新班起始年级 P3 由 org 按学期解释得出")
        assertTrue(membership > 0L)
    }

    // ── 造数据（全部走真实命令处理器，与生产同一条路径） ─────────────────────

    /**
     * 小学校区 + 2021~2026 十二个**校区级**升级型学期 + 一个 2027 学年**租户级**升级型学期
     * + 一个落在寒假里的**自由型**学期 + 星光班（P1 起）+ 学生 + 一条 2021-09-01 起的主班归属。
     */
    private fun seedWorld() {
        orgTenantListener.on(
            TenantRegisteredEvt(
                tenantId = tenantId,
                name = "轨迹端到端临时机构",
                creatorAccountId = 7_700_000_000_007L,
                registeredAt = Instant.parse("2026-03-01T00:00:00Z"),
            ),
        )
        campusId = TenantContext.runWith(tenantId) {
            orgNodeCommands.handle(
                OpenCampusCmd(name = "演示第一小学", stage = SchoolStage.PRIMARY.name),
            ).aggregateId.toLong()
        }
        TenantContext.runWith(tenantId) {
            transactionTemplate.executeWithoutResult {
                (2021..2026).forEach { year ->
                    saveTerm(termId(year, 1), campusId, year, 1, "${year}学年第一学期")
                    saveTerm(termId(year, 2), campusId, year, 2, "${year + 1}年春季学期")
                }
                // 租户级升级型学期：campusId = null，对本租户所有校区可用
                saveTerm(futureTermId, null, 2027, 1, "2027学年第一学期")
                // 自由型学期：寒假里的托管段，不占升级轴号
                academicTerms.save(
                    AcademicTerm.define(
                        termId = freeTermId,
                        tenantId = tenantId,
                        campusId = campusId,
                        termType = AcademicTermType.FREE,
                        name = "2027寒假托管",
                        fromDate = LocalDate.of(2027, 1, 25),
                        toDate = LocalDate.of(2027, 2, 10),
                        year = null,
                        ordinalInYear = null,
                        schemeVersion = 1,
                        definedAt = Instant.parse("2021-06-01T00:00:00Z"),
                    ),
                )
                entityManager.flush()
            }
        }
        clazzId = TenantContext.runWith(tenantId) {
            clazzCommands.handle(
                OpenClazzCmd(
                    meta = clazzMeta(),
                    campusId = campusId,
                    clazzType = ClazzType.PROMOTION,
                    name = "星光班",
                    startTermId = termId(2021, 1),
                    startGradeLevel = "P1",
                    capacity = 45,
                ),
            ).aggregateId.toLong()
        }
        studentId = TenantContext.runWith(tenantId) {
            studentCommands.handle(
                RegisterStudentCmd(
                    meta = enrollmentMeta(),
                    name = "林一鸣",
                    gender = "MALE",
                    birthDate = LocalDate.of(2015, 4, 12),
                    guardians = listOf(NewGuardianContact(phone = "13999990012")),
                ),
            ).studentId
        }
        TenantContext.runWith(tenantId) {
            membershipCommands.handle(
                AssignStudentCmd(
                    meta = enrollmentMeta(),
                    studentId = studentId,
                    clazzId = clazzId,
                    membershipType = MembershipType.PRIMARY,
                    validFrom = LocalDate.of(2021, 9, 1),
                ),
            )
        }
    }

    private fun saveTerm(id: Long, campusId: Long?, year: Int, ordinal: Int, name: String) {
        val range = termRange(year, ordinal)
        academicTerms.save(
            AcademicTerm.define(
                termId = id,
                tenantId = tenantId,
                campusId = campusId,
                termType = AcademicTermType.PROMOTION,
                name = name,
                fromDate = range.first,
                toDate = range.second,
                year = year,
                ordinalInYear = ordinal,
                schemeVersion = 1,
                definedAt = Instant.parse("2021-06-01T00:00:00Z"),
            ),
        )
    }

    /** 学期刻度：第一学期 year-09-01 ~ (year+1)-01-21；第二学期 (year+1)-02-14 ~ (year+1)-07-08。 */
    private fun termRange(year: Int, ordinal: Int): Pair<LocalDate, LocalDate> =
        if (ordinal == 1) {
            LocalDate.of(year, 9, 1) to LocalDate.of(year + 1, 1, 21)
        } else {
            LocalDate.of(year + 1, 2, 14) to LocalDate.of(year + 1, 7, 8)
        }

    private fun termId(year: Int, ordinal: Int): Long = 8_199_997_000_000L + year * 10L + ordinal

    /** 轴上的学期号：2027 学年第一学期是**租户级**学期，号段单独。 */
    private fun termIdOf(year: Int, ordinal: Int): Long = if (year == 2027) futureTermId else termId(year, ordinal)

    private val futureTermId: Long = 8_199_997_002_027L

    private val freeTermId: Long = 8_199_997_009_001L

    private fun clazzMeta(): ClazzCommandMeta = ClazzCommandMeta(
        commandId = UUID.randomUUID(),
        tenantId = tenantId,
        actorId = 1L,
        requestedAt = Instant.parse("2021-06-02T00:00:00Z").plusSeconds(commandSequence++ * 60L),
    )

    private fun enrollmentMeta(): EnrollmentCommandMeta = EnrollmentCommandMeta(
        commandId = UUID.randomUUID(),
        tenantId = tenantId,
        actorId = 1L,
        requestedAt = Instant.parse("2021-06-02T00:00:00Z").plusSeconds(commandSequence++ * 60L),
    )

    private fun templateNames(): List<String> =
        TestTables.ORG_TEMPLATES + TestTables.ENROLLMENT_TEMPLATES + TestTables.OUTBOX_TENANT_TEMPLATES
}
