package com.kmpc.orgstructure.it

import com.kmpc.contracts.event.OnboardingStep
import com.kmpc.contracts.event.TenantRegisteredEvt
import com.kmpc.contracts.port.OnboardingStepReportingPort
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.orgstructure.application.clazz.ClazzCommandHandler
import com.kmpc.orgstructure.application.clazz.ClazzCommandMeta
import com.kmpc.orgstructure.application.clazz.ClazzReadPort
import com.kmpc.orgstructure.application.clazz.ClazzTermSpanView
import com.kmpc.orgstructure.application.clazz.OpenClazzCmd
import com.kmpc.orgstructure.application.clazz.ReviseClazzCmd
import com.kmpc.orgstructure.application.command.OpenCampusCmd
import com.kmpc.orgstructure.application.command.OrgNodeCommandHandler
import com.kmpc.orgstructure.domain.clazz.AcademicTerm
import com.kmpc.orgstructure.domain.clazz.AcademicTermRepository
import com.kmpc.orgstructure.domain.clazz.AcademicTermType
import com.kmpc.orgstructure.domain.clazz.ClazzTermQueryPort
import com.kmpc.orgstructure.domain.clazz.ClazzTermSnapshot
import com.kmpc.orgstructure.infrastructure.event.OrgStructureTenantEventListener
import com.kmpc.orgstructure.infrastructure.persistence.JpaClazzTermQueryService
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import com.kmpc.platform.testing.TestTenants
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * RM10 供应侧（`ClazzReadPort.findClazzTermSpans` / `ClazzQueryPort.clazzTermSpans`）的
 * **真实 MySQL** 集成测试：逐 (班 × 升级型学期) 展开的四条出行规则，只有真库能证伪。
 *
 * 被测的是生产接线（`META-INF/spring/...AutoConfiguration.imports` 装配出来的 Bean），
 * 派生走的是唯一那份 `ClazzGradePolicy`——所以本类同时是"年级派生在真数据上逐学期成立"的证据：
 *
 * 1. **只展开升级型学期**（自由型不占号、不在升级轴上，窗口内也不出行）；
 * 2. **只展开落在班级在读期内的学期**（`endTermId` 之后的学期一行不出）；
 * 3. **窗口是相交不是包含**，且 `to == null` ⇒ 右界 = 业务今天（不铺未来学期），
 *    显式 `to` 就照它，哪怕在未来；
 * 4. **越出年级域的行照样出行**，只是年级为 `null`、带告警、展示名回退班名；
 * 5. **加载次数是常数**：一个 `ReadContext` 内学期全量只取一次，逐班逐学期不再回查库
 *    （[CountingClazzTermQueryPort] 数出来，不是靠"结果看起来对"）；
 * 6. 校区名随段带出（消费侧不需要、也拿不到 `CampusQueryPort`）。
 *
 * 业务今天固定为 **2026-10-10**（[TestApplication.orgClock]）：第 3 条里"未来学期不铺"的断言
 * 若不钉住时钟，就会随真实日期漂移。
 *
 * 与 enrollment 侧的分工：相交与截断（归属 × 学期 × 在读期三重）归 enrollment，
 * 由 `StudentStudyTimelineIntegrationTest` 证；本类只管"学期轴该出哪些行"。
 */
@SpringBootTest(classes = [ClazzTermSpanIntegrationTest.TestApplication::class])
@Transactional
class ClazzTermSpanIntegrationTest {

    @SpringBootApplication
    @EntityScan("com.kmpc")
    class TestApplication {

        /** 固定业务时钟：业务今天恒为 2026-10-10。 */
        @Bean
        fun orgClock(): Clock = Clock.fixed(Instant.parse("2026-10-10T00:00:00Z"), ZoneOffset.UTC)

        /**
         * 数学期加载次数的端口。
         *
         * 生产实现是 `@ConditionalOnMissingBean(ClazzTermQueryPort::class)` 注册的，用户 Bean
         * 先于 auto-config ⇒ 这里注册后生产 Bean 不再创建，容器里**只有这一个**端口实现，
         * 于是注入点必然拿到计数器（不存在"@Primary 与被包装实现互相引用"那类坑）。
         */
        @Bean
        fun countingClazzTermQueryPort(entityManager: EntityManager): CountingClazzTermQueryPort =
            CountingClazzTermQueryPort(JpaClazzTermQueryService(entityManager))

        /** 入驻回执端口：本类不发入驻事件之外的回执，空实现即可（缺了它上下文起不来）。 */
        @Bean
        fun itOnboardingStepReportingPort(): OnboardingStepReportingPort =
            object : OnboardingStepReportingPort {
                override fun reportSuccess(tenantId: Long, step: OnboardingStep, message: String?) = Unit
                override fun reportFailure(tenantId: Long, step: OnboardingStep, reason: String?) = Unit
            }
    }

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var tenantEventListener: OrgStructureTenantEventListener

    @Autowired private lateinit var orgNodeCommands: OrgNodeCommandHandler

    @Autowired private lateinit var academicTerms: AcademicTermRepository

    @Autowired private lateinit var clazzCommands: ClazzCommandHandler

    @Autowired private lateinit var clazzQueries: ClazzReadPort

    @Autowired private lateinit var entityManager: EntityManager

    @Autowired private lateinit var termPort: CountingClazzTermQueryPort

    private val tenantA: Long = TestTenants.ORG_A

    @BeforeEach
    fun prepareSchema() {
        MySqlTestSupport.ensureTenantClones(dataSource, TestTables.ORG_TEMPLATES, TestTables.orgTenantIds())
        MySqlTestSupport.ensureTenantClones(dataSource, TestTables.OUTBOX_TENANT_TEMPLATES, TestTables.orgTenantIds())
        MySqlTestSupport.deleteAll(dataSource, TestTables.orgAllTables())
        MySqlTestSupport.deleteAll(dataSource, outboxTables())
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))
    }

    @AfterEach
    fun assertTemplatesEmpty() {
        TenantContext.clear()
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TestTables.ORG_TEMPLATES)
    }

    private fun outboxTables(): List<String> =
        TestTables.templatesWithClones(TestTables.OUTBOX_TENANT_TEMPLATES, TestTables.orgTenantIds())

    // ── 1 只展开升级型学期 ──────────────────────────────────────────────────

    @Test
    fun `自由型学期即使落在窗口内也不出行 租户级升级型学期照常出行`() {
        val campusId = givenCampusWithAxis()
        val clazzId = openClazz(campusId, "太阳班")

        val spans = findSpans(listOf(clazzId), from = null, to = LocalDate.of(2030, 1, 21))

        assertEquals(
            listOf(T_2026_1, T_2026_2, T_2027_1, T_2028_1, T_2029_1_TENANT),
            spans.map { it.termId },
            "轴上 5 个升级型学期按 year/ordinal 升序出行；自由型（寒假集训）不占号、不在轴上",
        )
        assertTrue(spans.none { it.termId == T_FREE_CAMP }, "自由型不参与逐学期展开")
        // 租户级学期（campusId 为空）对本校区班级同样可用：这正是 availableTermsOf 的口径
        assertEquals(T_2029_1_TENANT, spans.last().termId)
        assertEquals("太阳班", spans.first().clazzName)
        assertEquals("总园", spans.first().campusName, "校区名随段带出，消费侧不必再回查")
        assertEquals(campusId, spans.first().campusId)
        assertEquals(ClazzType.PROMOTION, spans.first().clazzType)
    }

    // ── 2 右界：缺省收敛到业务今天 ───────────────────────────────────────────

    @Test
    fun `to 缺省时右界是业务今天 未来学期一行不出`() {
        val campusId = givenCampusWithAxis()
        val clazzId = openClazz(campusId, "太阳班")

        val spans = findSpans(listOf(clazzId), from = null, to = null)

        assertEquals(
            listOf(T_2026_1),
            spans.map { it.termId },
            "业务今天 2026-10-10 在 2026 第一学期之内：只出这一段，后面的都不算读过",
        )
        assertEquals(LocalDate.of(2026, 9, 1), spans.first().termFromDate)
        assertEquals(LocalDate.of(2027, 1, 21), spans.first().termToDate, "段带的是**学期自己**的两端，不是被今天裁过的两端")
    }

    @Test
    fun `显式给了 to 就照它 哪怕在未来`() {
        val campusId = givenCampusWithAxis()
        val clazzId = openClazz(campusId, "太阳班")

        // 右界取 2029-01-21：够到 2028 学年第一学期（2028-09-01 起），但够不到 2029 学年的（2029-09-01 起）
        val spans = findSpans(listOf(clazzId), from = null, to = LocalDate.of(2029, 1, 21))

        assertEquals(listOf(T_2026_1, T_2026_2, T_2027_1, T_2028_1), spans.map { it.termId })
        assertTrue(spans.any { it.termFromDate.isAfter(LocalDate.of(2026, 10, 10)) }, "供应方不替调用方决定未来的学期算不算")
    }

    // ── 3 左界：相交，不是包含 ──────────────────────────────────────────────

    @Test
    fun `from 与学期部分重叠也算相交 被相交掉的那个学期出行`() {
        val campusId = givenCampusWithAxis()
        val clazzId = openClazz(campusId, "太阳班")

        // 2027-03-01 落在 2026 学年第二学期（2027-02-14~2027-07-08）中段
        val spans = findSpans(listOf(clazzId), from = LocalDate.of(2027, 3, 1), to = LocalDate.of(2030, 1, 21))

        assertEquals(listOf(T_2026_2, T_2027_1, T_2028_1, T_2029_1_TENANT), spans.map { it.termId })
        assertEquals(
            LocalDate.of(2027, 2, 14),
            spans.first().termFromDate,
            "截断归消费侧（那里才有归属的 validFrom）：供应侧只负责「这个学期在不在窗口里」",
        )
    }

    // ── 4 班级在读期 ────────────────────────────────────────────────────────

    @Test
    fun `班级 endTermId 之后的学期不出行`() {
        val campusId = givenCampusWithAxis()
        val clazzId = openClazz(campusId, "太阳班")
        TenantContext.runWith(tenantA) {
            clazzCommands.handle(
                ReviseClazzCmd(
                    meta = meta(),
                    clazzId = clazzId,
                    endTermId = T_2026_2,
                    reason = "该班只开到 2026 学年第二学期",
                ),
            )
        }

        val spans = findSpans(listOf(clazzId), from = null, to = LocalDate.of(2030, 1, 21))

        assertEquals(listOf(T_2026_1, T_2026_2), spans.map { it.termId }, "在读期止 = endTermId，之后的学期与这个班无关")
        assertEquals(LocalDate.of(2027, 7, 8), spans.last().effectiveToDate)
        assertEquals(
            LocalDate.of(2027, 7, 8),
            spans.first().effectiveToDate,
            "在读期止是**班级级**事实，逐段都一样（消费侧据此裁最后一段）",
        )
        assertEquals(LocalDate.of(2026, 9, 1), spans.first().effectiveFromDate)
    }

    // ── 5 越出年级域照行输出 ────────────────────────────────────────────────

    @Test
    fun `越出校区年级域的那几段照样出行 年级为空且带告警`() {
        val campusId = givenCampusWithAxis()
        // 幼儿园学段的年级域是 K1~K4（`SchoolStage.KINDERGARTEN.grades`）；本班 2026 学年起于 K2
        // ⇒ K2、K2、K3、K4，到 2029 学年越出年级域（年级为 null、带告警）
        val clazzId = openClazz(campusId, "太阳班", startGradeLevel = "K2")

        val spans = findSpans(listOf(clazzId), from = null, to = LocalDate.of(2030, 1, 21))

        assertEquals(listOf("K2", "K2", "K3", "K4", null), spans.map { it.derivedGradeLevel }, "同学年两学期同年级（不跳级）")
        assertEquals(listOf(false, false, false, false, true), spans.map { it.graduationWarning })
        val beyond = spans.filter { it.graduationWarning }
        assertEquals(1, beyond.size)
        assertTrue(beyond.all { it.derivedGrade == null }, "越界 ⇒ 不编一个年级")
        assertTrue(beyond.all { it.derivedDisplayName == "太阳班" }, "展示名回退班名")
        assertTrue(beyond.all { it.graduationWarningText != null })
        assertEquals(listOf(2026, 2026, 2027, 2028, 2029), spans.map { it.year })
        assertEquals(listOf(1, 2, 1, 1, 1), spans.map { it.ordinalInYear })
    }

    // ── 6 加载次数是常数 ────────────────────────────────────────────────────

    @Test
    fun `两个班十四个段 学期全量只取一次 全程不再逐行回查库`() {
        val campusId = givenCampusWithAxis()
        val first = openClazz(campusId, "太阳班")
        val second = openClazz(campusId, "月亮班")

        termPort.reset()
        val spans = findSpans(listOf(first, second), from = null, to = LocalDate.of(2030, 1, 21))
        assertEquals(10, spans.size, "两个班各 5 个升级型学期")
        assertEquals(1, termPort.allTermsCalls, "一个读上下文只取一次全量学期（逐行取就是 C15 反对的 N+1）")
        assertEquals(0, termPort.availableTermsCalls, "可用集合由全量学期在内存里分组，不再查库")
        assertEquals(0, termPort.findByIdCalls, "逐学期派生用的是学期索引，不是逐个 findById")
    }

    // ── 7 空输入与不存在的 id ───────────────────────────────────────────────

    @Test
    fun `不存在的班级 id 不出现在结果里 空集合不查库`() {
        val campusId = givenCampusWithAxis()
        val clazzId = openClazz(campusId, "太阳班")

        val spans = findSpans(listOf(clazzId, 7_999_999L), from = null, to = LocalDate.of(2030, 1, 21))
        assertEquals(5, spans.size)
        assertTrue(spans.all { it.clazzId == clazzId }, "未知 id 静默缺席，不返回半行也不报错")

        termPort.reset()
        assertEquals(emptyList(), clazzQueries.findClazzTermSpans(emptyList(), null, null), "空集合直接返回，连学期都不必取")
        assertEquals(0, termPort.allTermsCalls)
    }

    // ── 夹具 ────────────────────────────────────────────────────────────────

    /** 入驻总部 → 开一个幼儿园校区（学段决定年级域 K1~K3，越界用例要靠它）。 */
    private fun givenCampusWithAxis(): Long {
        tenantEventListener.on(
            TenantRegisteredEvt(
                tenantId = tenantA,
                name = "逐学期展开测试机构",
                creatorAccountId = CREATOR_ACCOUNT_ID,
                registeredAt = Instant.parse("2026-03-01T00:00:00Z"),
            ),
        )
        val campusId = TenantContext.runWith(tenantA) {
            orgNodeCommands.handle(OpenCampusCmd(name = "总园", stage = SchoolStage.KINDERGARTEN.name)).aggregateId.toLong()
        }
        defineAxis(campusId)
        return campusId
    }

    /**
     * 一条跨 2026~2029 的升级型学期轴 + 一个**自由型**学期（寒假集训，与 2026 第二学期重叠）
     * + 一个**租户级**升级型学期（2029 学年第一学期，校区字段为空）。
     *
     * 刻度与本机演示数据一致：第一学期 09-01~次年 01-21、第二学期 02-14~07-08。
     */
    private fun defineAxis(campusId: Long) {
        TenantContext.runWith(tenantA) {
            academicTerms.save(term(T_2026_1, campusId, "2026学年第一学期", AcademicTermType.PROMOTION, 2026, 1, d(2026, 9, 1), d(2027, 1, 21)))
            academicTerms.save(term(T_2026_2, campusId, "2026学年第二学期", AcademicTermType.PROMOTION, 2026, 2, d(2027, 2, 14), d(2027, 7, 8)))
            academicTerms.save(term(T_2027_1, campusId, "2027学年第一学期", AcademicTermType.PROMOTION, 2027, 1, d(2027, 9, 1), d(2028, 1, 21)))
            academicTerms.save(term(T_2028_1, campusId, "2028学年第一学期", AcademicTermType.PROMOTION, 2028, 1, d(2028, 9, 1), d(2029, 1, 21)))
            academicTerms.save(term(T_2029_1_TENANT, null, "2029学年第一学期（租户级）", AcademicTermType.PROMOTION, 2029, 1, d(2029, 9, 1), d(2030, 1, 21)))
            academicTerms.save(term(T_FREE_CAMP, campusId, "2027 寒假集训", AcademicTermType.FREE, null, null, d(2027, 1, 25), d(2027, 2, 10)))
            entityManager.flush()
        }
    }

    private fun term(
        termId: Long,
        campusId: Long?,
        name: String,
        termType: AcademicTermType,
        year: Int?,
        ordinalInYear: Int?,
        fromDate: LocalDate,
        toDate: LocalDate,
    ): AcademicTerm = AcademicTerm.define(
        termId = termId,
        tenantId = tenantA,
        campusId = campusId,
        termType = termType,
        name = name,
        fromDate = fromDate,
        toDate = toDate,
        year = year,
        ordinalInYear = ordinalInYear,
        schemeVersion = 1,
        definedAt = Instant.parse("2026-08-01T00:00:00Z"),
    )

    private fun openClazz(
        campusId: Long,
        name: String,
        startGradeLevel: String = "K2",
    ): Long = TenantContext.runWith(tenantA) {
        clazzCommands.handle(
            OpenClazzCmd(
                meta = meta(),
                campusId = campusId,
                clazzType = ClazzType.PROMOTION,
                name = name,
                startTermId = T_2026_1,
                startGradeLevel = startGradeLevel,
                capacity = 30,
            ),
        ).aggregateId.toLong()
    }

    private fun findSpans(clazzIds: List<Long>, from: LocalDate?, to: LocalDate?): List<ClazzTermSpanView> =
        TenantContext.runWith(tenantA) { clazzQueries.findClazzTermSpans(clazzIds, from, to) }

    private fun meta(): ClazzCommandMeta = ClazzCommandMeta(
        commandId = UUID.randomUUID(),
        tenantId = tenantA,
        actorId = 1L,
        requestedAt = Instant.parse("2026-08-20T00:00:00Z"),
    )

    private fun d(year: Int, month: Int, day: Int): LocalDate = LocalDate.of(year, month, day)

    companion object {
        private const val CREATOR_ACCOUNT_ID = 7_450_000_000_001L
        private const val T_2026_1 = 7_450_101L
        private const val T_2026_2 = 7_450_102L
        private const val T_2027_1 = 7_450_103L
        private const val T_2028_1 = 7_450_104L
        private const val T_2029_1_TENANT = 7_450_105L
        private const val T_FREE_CAMP = 7_450_106L
    }
}

/**
 * 数 [ClazzTermQueryPort] 被调用了几次的包装（[ClazzTermSpanIntegrationTest] 的性能口径靠它，
 * 不是靠"结果看起来对"）。委托给真实的 JPA 实现，因此数据仍然来自真库。
 */
class CountingClazzTermQueryPort(
    private val delegate: ClazzTermQueryPort,
) : ClazzTermQueryPort {

    var allTermsCalls: Int = 0
        private set
    var availableTermsCalls: Int = 0
        private set
    var findByIdCalls: Int = 0
        private set

    override fun findById(termId: Long): ClazzTermSnapshot? {
        findByIdCalls++
        return delegate.findById(termId)
    }

    override fun availableTerms(campusId: Long?): List<ClazzTermSnapshot> {
        availableTermsCalls++
        return delegate.availableTerms(campusId)
    }

    override fun allTerms(): List<ClazzTermSnapshot> {
        allTermsCalls++
        return delegate.allTerms()
    }

    fun reset() {
        allTermsCalls = 0
        availableTermsCalls = 0
        findByIdCalls = 0
    }
}
