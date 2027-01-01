package com.kmpc.orgstructure.it

import com.kmpc.contracts.event.TenantRegisteredEvt
import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.port.EnrollmentPort
import com.kmpc.contracts.port.OnboardingStepReportingPort
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.ClazzStatus
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.orgstructure.application.clazz.ClazzCommandHandler
import com.kmpc.orgstructure.application.clazz.ClazzReadPort
import com.kmpc.orgstructure.application.clazz.CloseClazzCmd
import com.kmpc.orgstructure.application.clazz.OpenClazzCmd
import com.kmpc.orgstructure.application.clazz.ReopenClazzCmd
import com.kmpc.orgstructure.application.clazz.ReviseClazzCmd
import com.kmpc.orgstructure.application.clazz.ClazzCommandMeta
import com.kmpc.orgstructure.application.clazz.ClazzPageRequest
import com.kmpc.orgstructure.application.command.OpenCampusCmd
import com.kmpc.orgstructure.application.command.OrgNodeCommandHandler
import com.kmpc.orgstructure.domain.clazz.ClazzRepository
import com.kmpc.orgstructure.domain.clazz.ClazzRuleQueryPort
import com.kmpc.orgstructure.domain.clazz.ClazzTimeStatus
import com.kmpc.orgstructure.domain.clazz.CampusQueryPort
import com.kmpc.orgstructure.domain.clazz.AcademicTerm
import com.kmpc.orgstructure.domain.clazz.AcademicTermRepository
import com.kmpc.orgstructure.domain.clazz.AcademicTermType
import com.kmpc.orgstructure.domain.orgnode.OrgNodeNumbering
import com.kmpc.orgstructure.infrastructure.event.OrgStructureTenantEventListener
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
import org.springframework.context.annotation.Primary
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 单层班级模型的**真实 MySQL** 集成测试（P2-3b 的持久化层与读侧证据）。
 *
 * 覆盖的只有真库能证伪的东西：
 *
 * 1. **聚合快照可完整往返**（含 `closed_date` 逐字段回读、无在读期起止日期列）；
 * 2. **租户分表路由**：逻辑表名 `t_clazz` 在不同租户上下文落到不同物理表（ADR-0001）；
 * 3. **读侧派生字段与降级口径**在真数据上成立（展示名 / 派生年级 / `resolvedTermId` /
 *    列表不带有效期而详情带）；
 * 4. **规则查询的派生查重**（同一校区 + 同一目标学期 + 派生展示名）；
 * 5. **`ClazzQueryPort` 的真实实现**（OHS 适配器读的是库里的行，含 `displayName` 由供应方合成）；
 * 6. 写侧端到端：OC5→OC6→OC7→OC8 走真库（编号、状态迁移、读回一致）。
 *
 * 类放在 `com.kmpc.orgstructure.it`（**不是**四层包内）：这样被测的就是生产接线路径
 * （`META-INF/spring/...AutoConfiguration.imports` 装配出来的 Bean），与
 * `OrgStructureIntegrationTest` 同一条理由。
 */
@SpringBootTest(classes = [ClazzIntegrationTest.TestApplication::class])
@Transactional
class ClazzIntegrationTest {

    @SpringBootApplication
    @EntityScan("com.kmpc")
    class TestApplication {

        /**
         * 日期感知的假 `EnrollmentPort`（S0 的 D8 验收用，见 [ItEnrollmentPort]）。
         *
         * `@Primary` 是必要的：测试的 `application.properties` 开着
         * `kmpc.org.suppliers.permissive-enrollment=true`，因此 permissive 实现也在容器里；
         * 用户 Bean 先于 auto-config 注册，`@Primary` 让注入点选中这一个。
         */
        @Bean
        @Primary
        fun itEnrollmentPort(): ItEnrollmentPort = ItEnrollmentPort()

        @Bean
        fun itOnboardingStepReportingPort(): OnboardingStepReportingPort =
            object : OnboardingStepReportingPort {
                override fun reportSuccess(tenantId: Long, step: com.kmpc.contracts.event.OnboardingStep, message: String?) = Unit
                override fun reportFailure(tenantId: Long, step: com.kmpc.contracts.event.OnboardingStep, reason: String?) = Unit
            }

        @Bean
        fun itIdGenerator(): com.kmpc.platform.domain.id.IdGenerator =
            object : com.kmpc.platform.domain.id.IdGenerator {
                private val counter = java.util.concurrent.atomic.AtomicLong(7_400_000_000L)
                override fun nextId(): Long = counter.getAndIncrement()
            }
    }

    @Autowired private lateinit var clazzCommands: ClazzCommandHandler

    @Autowired private lateinit var clazzes: ClazzRepository

    @Autowired private lateinit var clazzQueries: ClazzReadPort

    @Autowired private lateinit var clazzRules: ClazzRuleQueryPort

    @Autowired private lateinit var campuses: CampusQueryPort

    @Autowired private lateinit var clazzPort: ClazzQueryPort

    @Autowired private lateinit var orgNodeCommands: OrgNodeCommandHandler

    @Autowired private lateinit var tenantEventListener: OrgStructureTenantEventListener

    @Autowired private lateinit var academicTerms: AcademicTermRepository

    @Autowired private lateinit var entityManager: EntityManager

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var enrollmentPort: ItEnrollmentPort

    private val tenantA: Long = TestTenants.ORG_A
    private val tenantB: Long = TestTenants.ORG_B

    private val autumn2026From = LocalDate.of(2026, 9, 1)
    private val autumn2026To = LocalDate.of(2027, 2, 24)
    private val autumn2027From = LocalDate.of(2027, 9, 1)

    @BeforeEach
    fun prepareSchema() {
        MySqlTestSupport.ensureTenantClones(dataSource, TestTables.ORG_TEMPLATES, TestTables.orgTenantIds())
        // 班级命令会**同事务写发件箱**（`t_outbox_event` 是租户分表，不在 ORG_TEMPLATES 里），
        // 漏了这一步的表现是 `Table 'kmp5.t_outbox_event_9000501' doesn't exist`。
        // 与 `OrgStructureIntegrationTest` / `OrgStructureApiTest` 保持同一套准备动作。
        MySqlTestSupport.ensureTenantClones(
            dataSource,
            TestTables.OUTBOX_TENANT_TEMPLATES,
            TestTables.orgTenantIds(),
        )
        MySqlTestSupport.deleteAll(dataSource, TestTables.orgAllTables())
        MySqlTestSupport.deleteAll(dataSource, outboxTables())
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))
        // 假 EnrollmentPort 的默认答案 = "这个班没有有效归属"（与 P3 之前的 permissive 行为一致，
        // 于是既有用例的语义不变）；D8 用例会把它改成随日期变化。
        enrollmentPort.counts = { _, _ -> 0L }
        enrollmentPort.queries.clear()
    }

    @AfterEach
    fun assertTemplatesEmpty() {
        TenantContext.clear()
        // 本类被 `@Transactional` 管理，用例写下的行由**事务回滚**清掉，不需要在这里 DELETE：
        // `MySqlTestSupport.deleteAll` 是另开连接执行的，会去等本测试事务尚未提交的行锁，
        // 表现就是 `Lock wait timeout exceeded`（10 分钟才跑完一轮）。清场统一放在 @BeforeEach。
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TestTables.ORG_TEMPLATES)
    }

    /** org 租户的发件箱分表（不在 `ORG_TEMPLATES` 里，单独克隆与清理）。 */
    private fun outboxTables(): List<String> =
        TestTables.templatesWithClones(TestTables.OUTBOX_TENANT_TEMPLATES, TestTables.orgTenantIds())

    // ── 夹具：一个幼儿园校区 + 三个学期（升级型 ×2、自由型 ×1） ───────────────

    private fun openKindergartenCampus(name: String = "总园"): Long {
        // 校区必须挂在总部下（组织树不变量）：先走一遍入驻订阅建总部，再建校区。
        tenantEventListener.on(
            TenantRegisteredEvt(
                tenantId = tenantA,
                name = "集成测试机构",
                creatorAccountId = CREATOR_ACCOUNT_ID,
                registeredAt = Instant.parse("2026-03-01T00:00:00Z"),
            ),
        )
        return TenantContext.runWith(tenantA) {
            orgNodeCommands.handle(OpenCampusCmd(name = name, stage = SchoolStage.KINDERGARTEN.name)).aggregateId.toLong()
        }
    }

    private fun defineTerms(campusId: Long) {
        TenantContext.runWith(tenantA) {
            academicTerms.save(
                AcademicTerm.define(
                    termId = TERM_AUTUMN_2026,
                    tenantId = tenantA,
                    campusId = campusId,
                    termType = AcademicTermType.PROMOTION,
                    name = "2026 秋季学期",
                    fromDate = autumn2026From,
                    toDate = autumn2026To,
                    year = 2026,
                    ordinalInYear = 1,
                    schemeVersion = 1,
                    definedAt = Instant.parse("2026-08-01T00:00:00Z"),
                ),
            )
            academicTerms.save(
                AcademicTerm.define(
                    termId = TERM_AUTUMN_2027,
                    tenantId = tenantA,
                    campusId = campusId,
                    termType = AcademicTermType.PROMOTION,
                    name = "2027 秋季学期",
                    fromDate = autumn2027From,
                    toDate = LocalDate.of(2028, 2, 24),
                    year = 2027,
                    ordinalInYear = 1,
                    schemeVersion = 1,
                    definedAt = Instant.parse("2027-08-01T00:00:00Z"),
                ),
            )
            academicTerms.save(
                AcademicTerm.define(
                    termId = TERM_WINTER_CAMP,
                    tenantId = tenantA,
                    campusId = campusId,
                    termType = AcademicTermType.FREE,
                    name = "2027 寒假集训",
                    fromDate = LocalDate.of(2027, 1, 20),
                    toDate = LocalDate.of(2027, 2, 5),
                    year = null,
                    ordinalInYear = null,
                    schemeVersion = 1,
                    definedAt = Instant.parse("2027-01-01T00:00:00Z"),
                ),
            )
            entityManager.flush()
        }
    }

    private fun meta(): ClazzCommandMeta = ClazzCommandMeta(
        commandId = UUID.randomUUID(),
        tenantId = tenantA,
        actorId = 1L,
        requestedAt = Instant.parse("2026-08-20T00:00:00Z"),
    )

    /** 走命令处理器建一个升级制班级，返回 clazzId。 */
    private fun openClazz(campusId: Long, name: String = "太阳班"): Long =
        TenantContext.runWith(tenantA) {
            clazzCommands.handle(
                OpenClazzCmd(
                    meta = meta(),
                    campusId = campusId,
                    clazzType = ClazzType.PROMOTION,
                    name = name,
                    startTermId = TERM_AUTUMN_2026,
                    startGradeLevel = "K2",
                    capacity = 30,
                ),
            ).aggregateId.toLong()
        }

    // ── 1/2 持久化往返与租户隔离 ─────────────────────────────────────────────

    @Test
    fun `班级保存后完整读回且编号沿用校区下的序号空间`() {
        val campusId = openKindergartenCampus()
        defineTerms(campusId)
        val clazzId = openClazz(campusId)

        // 编号 = 校区 id × 100000 + 下级序号（与部门共用序号空间）：本校区第一个下级单位。
        assertEquals(OrgNodeNumbering.subUnitId(campusId, 1), clazzId)

        TenantContext.runWith(tenantA) {
            entityManager.flush()
            entityManager.clear()
            val loaded = assertNotNull(clazzes.findById(clazzId))
            assertEquals(campusId, loaded.campusId)
            assertEquals(ClazzType.PROMOTION, loaded.clazzType)
            assertEquals("太阳班", loaded.name)
            assertEquals("K2", loaded.startGradeLevel)
            assertNull(loaded.gradeLevel)
            assertEquals(TERM_AUTUMN_2026, loaded.startTermId)
            assertNull(loaded.endTermId)
            assertEquals(ClazzStatus.ACTIVE, loaded.status)
            assertEquals(30, loaded.capacity)
            // 插入行的 `opt_version` 是 0（`@Version` 只在 UPDATE 推进）：回执版本与它一致，
            // 客户端才能把它当 `expectedVersion` 交回来。
            assertEquals(0L, loaded.version)
        }
    }

    @Test
    fun `A租户的班级在B租户分表不可见`() {
        val campusId = openKindergartenCampus()
        defineTerms(campusId)
        val clazzId = openClazz(campusId)

        TenantContext.runWith(tenantA) {
            assertNotNull(clazzes.findById(clazzId))
            // 清一级缓存：否则"B 租户读不到"会被会话缓存掩盖（SQL 根本没发出去），
            // 那样这条用例就退化成"缓存里没有"，而不是"物理分表隔离生效"。
            // flush 必须在租户上下文**内**：它可能触发幂等表的 UPDATE，需要按租户路由。
            entityManager.flush()
            entityManager.clear()
        }
        TenantContext.runWith(tenantB) {
            assertNull(clazzes.findById(clazzId))
            assertNull(clazzQueries.findClazz(clazzId))
            assertFalse(clazzPort.exists(clazzId))
        }
    }

    // ── 3 读侧派生与降级 ─────────────────────────────────────────────────────

    @Test
    fun `详情下发有效期与派生年级且结束学期为空时为 null`() {
        val campusId = openKindergartenCampus()
        defineTerms(campusId)
        val clazzId = openClazz(campusId)

        TenantContext.runWith(tenantA) {
            entityManager.flush()
            entityManager.clear()

            // 显式指定目标学期 ⇒ 派生完全确定（不受"今天"影响）。
            val autumn = assertNotNull(clazzQueries.findClazz(clazzId, termId = TERM_AUTUMN_2026))
            assertEquals("K2", autumn.currentGradeLevel)
            assertEquals("小班", autumn.currentGradeName)
            assertEquals("小班·太阳班", autumn.displayName)
            assertEquals(TERM_AUTUMN_2026, autumn.resolvedTermId)
            assertEquals("2026 秋季学期", autumn.resolvedTermName)
            assertEquals(SchoolStage.KINDERGARTEN, autumn.campusStage)
            assertEquals(autumn2026From, autumn.effectiveFromDate)
            assertNull(autumn.effectiveToDate, "结束学期未定 ⇒ 必须原样 null，不许填哨兵日期")
            assertFalse(autumn.graduationWarning)
            assertNull(autumn.graduationWarningText)

            // 目标学期推进到下一学年 ⇒ 升一级（二年级口径由年级域 ordinal 决定）。
            val next = assertNotNull(clazzQueries.findClazz(clazzId, termId = TERM_AUTUMN_2027))
            assertEquals("K3", next.currentGradeLevel)
            assertEquals("中班·太阳班", next.displayName)
            assertEquals(TERM_AUTUMN_2027, next.resolvedTermId)
        }
    }

    @Test
    fun `列表默认按 id 升序且不带有效期并可按时间状态筛选`() {
        val campusId = openKindergartenCampus()
        defineTerms(campusId)
        val first = openClazz(campusId, name = "太阳班")
        val second = openClazz(campusId, name = "月亮班")

        TenantContext.runWith(tenantA) {
            entityManager.flush()
            entityManager.clear()

            val page = clazzQueries.searchClazzes(
                campusId = campusId,
                asOfDate = LocalDate.of(2026, 10, 1),
            )
            assertEquals(listOf(first, second), page.items.map { it.clazzId }, "默认排序 id asc")
            assertEquals(2L, page.total)
            assertTrue(page.items.all { it.effectiveFromDate == null && it.effectiveToDate == null }, "列表不下发有效期")
            assertEquals("小班·太阳班", page.items.first().displayName)

            // 时间状态筛选（读侧派生）：2026-10-01 落在起始学期内 ⇒ ACTIVE。
            assertEquals(
                2,
                clazzQueries.searchClazzes(campusId = campusId, timeStatus = ClazzTimeStatus.ACTIVE, asOfDate = LocalDate.of(2026, 10, 1)).items.size,
            )
            assertEquals(
                0,
                clazzQueries.searchClazzes(campusId = campusId, timeStatus = ClazzTimeStatus.PLANNED, asOfDate = LocalDate.of(2026, 10, 1)).items.size,
            )
            // 起始学期开始之前 ⇒ 未开始。
            assertEquals(
                2,
                clazzQueries.searchClazzes(campusId = campusId, timeStatus = ClazzTimeStatus.PLANNED, asOfDate = LocalDate.of(2026, 8, 1)).items.size,
            )

            // 关键词模糊匹配（`keyword` 属"派生后才能判"的筛选 ⇒ 走内存路径，不在 SQL 里）
            assertEquals(
                listOf(second),
                clazzQueries.searchClazzes(campusId = campusId, keyword = "月亮").items.map { it.clazzId },
            )
        }
    }

    @Test
    fun `筛选的派生语义：关键字命中派生年级名、gradeLevel 取决于是否传 termId、列表带校区名`() {
        val campusId = openKindergartenCampus()
        defineTerms(campusId)
        // 两个升级制班级：起始年级都是 K2 ⇒ 展示名分别是「小班·太阳班」「小班·月亮班」。
        // 它们的静态 `gradeLevel` 恒为 `null`（升级制的年级是派生出来的，不是填出来的）。
        val sun = openClazz(campusId, name = "太阳班")
        val moon = openClazz(campusId, name = "月亮班")

        TenantContext.runWith(tenantA) {
            entityManager.flush()
            entityManager.clear()
            val asOf = LocalDate.of(2026, 10, 1)

            // ① 关键字必须能命中**派生展示名里的年级部分**：搜「小班」要找得到这两个班
            //    （它们的 `name` 里一个"小班"字都没有）——只匹配 `name` 列会让"按年级找班"整个失效。
            assertEquals(
                listOf(sun, moon),
                clazzQueries.searchClazzes(campusId = campusId, keyword = "小班", asOfDate = asOf).items.map { it.clazzId },
            )
            // 名字本身仍然要能搜到（两套匹配是"或"的关系，不是替换）。
            assertEquals(
                listOf(sun),
                clazzQueries.searchClazzes(campusId = campusId, keyword = "太阳", asOfDate = asOf).items.map { it.clazzId },
            )

            // ② **传了 `termId`** ⇒ 升级制按"该解释学期下的派生年级 code"匹配（`clazz/api.md` §3.8 第 1 条）
            assertEquals(
                listOf(sun, moon),
                clazzQueries.searchClazzes(
                    campusId = campusId,
                    termId = TERM_AUTUMN_2026,
                    gradeLevel = "K2",
                    asOfDate = asOf,
                ).items.map { it.clazzId },
            )

            // ③ **未传 `termId`** ⇒ 只匹配静态 `gradeLevel`，**升级制班级不参与**（同节第 2 条）。
            //    这一条是有意的：不传学期时"当前年级"取决于"今天是哪天"，让它参与会让同一个筛选条件
            //    在不同日期返回不同结果，而用户并没有指定解释学期。下面这个断言就是钉住这个坑。
            assertTrue(
                clazzQueries.searchClazzes(campusId = campusId, gradeLevel = "K2", asOfDate = asOf).items.isEmpty(),
                "升级制班级的静态 gradeLevel 恒为空，未传 termId 时不该被年级筛选命中",
            )

            // ④ 列表下发校区名（前端表格/下拉直接用，不必自己再拼一次）
            assertTrue(
                clazzQueries.searchClazzes(campusId = campusId, asOfDate = asOf).items.all { it.campusName == "总园" },
                "列表必须带校区名",
            )
        }
    }

    @Test
    fun `排序白名单之外的字段被拒 90001`() {
        val campusId = openKindergartenCampus()
        defineTerms(campusId)
        openClazz(campusId)
        TenantContext.runWith(tenantA) {
            entityManager.flush()
            entityManager.clear()
            val exception = kotlin.test.assertFailsWith<BizException> {
                clazzQueries.searchClazzes(
                    campusId = campusId,
                    page = ClazzPageRequest(page = 1, size = 20, sort = listOf("capacity,asc")),
                )
            }
            assertEquals(ErrorCode.PARAM_INVALID, exception.errorCode)
        }
    }

    // ── 4 规则查询（派生展示名查重） ─────────────────────────────────────────

    @Test
    fun `展示名查重按目标学期下的派生名判定并可排除自身`() {
        val campusId = openKindergartenCampus()
        defineTerms(campusId)
        val clazzId = openClazz(campusId, name = "太阳班")

        TenantContext.runWith(tenantA) {
            entityManager.flush()
            entityManager.clear()

            // 目标学期 = 该班起始学期 ⇒ 派生名 = 小班·太阳班 ⇒ 撞名。
            assertTrue(clazzRules.existsDisplayNameConflict(campusId, "小班·太阳班", TERM_AUTUMN_2026))
            // 排除自己之后就不撞了（改名的查重口径）。
            assertFalse(clazzRules.existsDisplayNameConflict(campusId, "小班·太阳班", TERM_AUTUMN_2026, clazzId))
            // 另一个目标学期下的派生名不同 ⇒ 不撞。
            assertFalse(clazzRules.existsDisplayNameConflict(campusId, "小班·太阳班", TERM_AUTUMN_2027))
            assertTrue(clazzRules.existsDisplayNameConflict(campusId, "中班·太阳班", TERM_AUTUMN_2027))
            // 大小写与首尾空白宽容。
            assertTrue(clazzRules.existsDisplayNameConflict(campusId, "  小班·太阳班 ", TERM_AUTUMN_2026))
            // 别的校区不受影响。
            val other = openKindergartenCampus("分园")
            assertFalse(clazzRules.existsDisplayNameConflict(other, "小班·太阳班", TERM_AUTUMN_2026))

            assertTrue(clazzRules.hasAnyClazz(campusId))
            assertEquals(SchoolStage.KINDERGARTEN, campuses.stageOf(campusId))
            // P3 之前 enrollment 侧是宽松实现 ⇒ 保守地"无人"（少拦一次，而不是凭空拦住结班）。
            // S0 起口径必须**显式给日期**（不能再用隐含的"今天"），这里问学期内的某一天。
            assertFalse(clazzRules.hasActiveMembers(clazzId, LocalDate.of(2026, 10, 15)))
        }
    }

    // ── 5 OHS 端口（跨上下文只读契约） ───────────────────────────────────────

    @Test
    fun `班级查询端口读的是库里的行`() {
        val campusId = openKindergartenCampus()
        defineTerms(campusId)
        val clazzId = openClazz(campusId, name = "太阳班")

        TenantContext.runWith(tenantA) {
            entityManager.flush()
            entityManager.clear()

            assertTrue(clazzPort.exists(clazzId))
            assertEquals("太阳班", clazzPort.clazzName(clazzId))
            assertEquals(campusId, clazzPort.campusOf(clazzId))
            assertEquals(ClazzType.PROMOTION, clazzPort.clazzType(clazzId))
            assertTrue(clazzPort.existsOpen(clazzId))
            assertEquals(listOf(clazzId), clazzPort.activeClazzIds(campusId))

            // 不存在的 id：返回 null / false / 空集合，**不抛异常**（跨边界失败是业务分支）。
            assertFalse(clazzPort.exists(MISSING_CLAZZ_ID))
            assertNull(clazzPort.clazzName(MISSING_CLAZZ_ID))
            assertNull(clazzPort.campusOf(MISSING_CLAZZ_ID))
            assertFalse(clazzPort.existsOpen(MISSING_CLAZZ_ID))

            val briefs = clazzPort.clazzBriefs(listOf(clazzId, MISSING_CLAZZ_ID))
            assertEquals(1, briefs.size, "不存在的 id 不出现，调用方按 id 映射")
            val brief = briefs.single()
            assertEquals(clazzId, brief.clazzId)
            assertEquals(campusId, brief.campusId)
            assertEquals("太阳班", brief.name)
            // displayName 由供应方按**业务今天**解析目标学期后合成（不是消费方拼的）：
            // 升级制的展示名必然带年级前缀，且年级取自该班起始年级起算的派生结果。
            assertTrue(brief.displayName.endsWith("·太阳班"), brief.displayName)
            assertNotNull(brief.resolvedTermId)
            assertEquals(TERM_AUTUMN_2026, brief.startTermId)
            assertEquals(ClazzType.PROMOTION, brief.clazzType)
            assertEquals(ClazzStatus.ACTIVE, brief.status)
            assertFalse(brief.isClosed)
            assertEquals(30, brief.capacity)
        }
    }

    @Test
    fun `结班后端口报告未开班且不在在校班级集合里`() {
        val campusId = openKindergartenCampus()
        defineTerms(campusId)
        val clazzId = openClazz(campusId)

        TenantContext.runWith(tenantA) {
            clazzCommands.handle(
                CloseClazzCmd(
                    meta = meta(),
                    clazzId = clazzId,
                    closeDate = LocalDate.of(2027, 2, 25),
                    reason = "升入小学，结班",
                ),
            )
            entityManager.flush()
            entityManager.clear()

            assertTrue(clazzPort.exists(clazzId), "已结班的班级仍然存在（结班不是删除）")
            assertFalse(clazzPort.existsOpen(clazzId), "已结班 ⇒ 不得再绑人（R3/C4）")
            assertTrue(clazzPort.activeClazzIds(campusId).isEmpty())
            assertTrue(clazzPort.clazzBriefs(listOf(clazzId)).single().isClosed)
        }
    }

    // ── 6 写侧端到端（OC5~OC8 走真库） ───────────────────────────────────────

    @Test
    fun `建班改班结班重开走真库且状态与事件可读回`() {
        val campusId = openKindergartenCampus()
        defineTerms(campusId)
        val clazzId = openClazz(campusId, name = "太阳班")

        TenantContext.runWith(tenantA) {
            // OC6：改名 + 落结束学期。
            val revised = clazzCommands.handle(
                ReviseClazzCmd(
                    meta = meta(),
                    clazzId = clazzId,
                    name = "月亮班",
                    endTermId = TERM_WINTER_CAMP,
                    reason = "重名，改名并排到集训结束",
                    // 版本号取自建班回执：插入后就是 0（与库里的 opt_version 一致）。
                    expectedVersion = 0L,
                ),
            )
            assertEquals(listOf("ClazzRevisedEvt"), revised.eventTypes)
            entityManager.flush()
            entityManager.clear()

            val afterRevise = assertNotNull(clazzes.findById(clazzId))
            assertEquals("月亮班", afterRevise.name)
            assertEquals(TERM_WINTER_CAMP, afterRevise.endTermId)
            assertEquals(1L, afterRevise.version)

            // OC7：结班。
            clazzCommands.handle(
                CloseClazzCmd(
                    meta = meta(),
                    clazzId = clazzId,
                    closeDate = LocalDate.of(2027, 2, 6),
                    reason = "集训结束",
                    expectedVersion = 1L,
                ),
            )
            entityManager.flush()
            entityManager.clear()
            assertEquals(ClazzStatus.CLOSED, assertNotNull(clazzes.findById(clazzId)).status)

            // OC8：重开（误结班的唯一更正入口，无补偿写入：结束学期保持）。
            val reopened = clazzCommands.handle(
                ReopenClazzCmd(
                    meta = meta(),
                    clazzId = clazzId,
                    reason = "误结班，恢复",
                    expectedVersion = 2L,
                ),
            )
            assertEquals(listOf("ClazzReopenedEvt"), reopened.eventTypes)
            entityManager.flush()
            entityManager.clear()

            val afterReopen = assertNotNull(clazzes.findById(clazzId))
            assertEquals(ClazzStatus.ACTIVE, afterReopen.status)
            assertEquals(TERM_WINTER_CAMP, afterReopen.endTermId, "重开不改结束学期")

            // 事件真的进了发件箱（同事务写）。用原生 SQL 打**本租户物理表**：
            // 平台 JDBC 连接看不到本事务未提交的行，而 `tenant-table` 改写器对已带后缀的表名是幂等的。
            // 四个类型都必须登记在 `OrgStructureEventTypeRegistrar` 里，否则写侧会快速失败——
            // 能跑到这里本身已经证明登记齐全，这条断言把"发到哪儿"也钉住。
            entityManager.flush()
            @Suppress("UNCHECKED_CAST")
            val eventTypes = entityManager
                .createNativeQuery("SELECT DISTINCT event_type FROM t_outbox_event_$tenantA")
                .resultList
                .map { it as String }
            assertTrue(
                eventTypes.containsAll(listOf("ClazzOpenedEvt", "ClazzRevisedEvt", "ClazzClosedEvt", "ClazzReopenedEvt")),
                "四个 v4 班级事件都应在发件箱里：$eventTypes",
            )
        }
    }

    // ── 6 快照契约的在读期投影与 D8 结班守卫（S0，2026-10-10 增补）─────────────

    /**
     * S0 验收①：`ClazzBrief` 的在读期投影三字段由**真库用例**断言取值正确。
     *
     * 两个方向都要钉住：`endTermId == null` ⇒ `effectiveToDate == null`（无上界，不是"没算"，
     * 更不能是 `9999-12-31` 之类的哨兵）；设了结束学期 ⇒ `effectiveToDate == 该学期 toDate`。
     */
    @Test
    fun `班级快照带在读期与校区学段 结束学期未定时在读期无上界`() {
        val campusId = openKindergartenCampus()
        defineTerms(campusId)
        val clazzId = openClazz(campusId, name = "太阳班")

        TenantContext.runWith(tenantA) {
            entityManager.flush()
            entityManager.clear()

            val brief = clazzPort.clazzBriefs(listOf(clazzId)).single()
            assertEquals(TERM_AUTUMN_2026, brief.startTermId)
            assertEquals(autumn2026From, brief.effectiveFromDate, "在读期起点 = 起始学期 fromDate")
            assertNull(brief.endTermId, "本例刻意不设结束学期")
            assertNull(brief.effectiveToDate, "结束学期为空 ⇒ 在读期无上界，必须原样下发 null")
            assertEquals(SchoolStage.KINDERGARTEN, brief.campusStage)

            // 设结束学期 = 寒假集训（2027-01-20..2027-02-05，自由型）⇒ 终点变成该学期 toDate。
            clazzCommands.handle(
                ReviseClazzCmd(
                    meta = meta(),
                    clazzId = clazzId,
                    endTermId = TERM_WINTER_CAMP,
                    reason = "寒假集训结束后结班",
                ),
            )
            entityManager.flush()
            entityManager.clear()

            val revised = clazzPort.clazzBriefs(listOf(clazzId)).single()
            assertEquals(TERM_WINTER_CAMP, revised.endTermId)
            assertEquals(LocalDate.of(2027, 2, 5), revised.effectiveToDate, "在读期终点 = 结束学期 toDate")
            assertEquals(autumn2026From, revised.effectiveFromDate, "改结束学期不动在读期起点")
        }
    }

    /**
     * S0 验收③：**D8 死锁不回退**。
     *
     * 场景：班级设了 `endTermId`（在读期有上界）、学期已经结束，但归属关系仍然开放
     * （`validTo = null`，enrollment 侧的正常状态）。若守卫按"今天还有没有开放关系"来问，
     * 这个班**永远结不掉**——这就是 D8 死锁。
     *
     * 正确口径：守卫按**命令自带的 `closeDate`** 提问，`closeDate` 已越过班级生效结束日
     * ⇒ 那天没有有效归属 ⇒ 结班放行。三条断言分别钉住：守卫在学期内拦得住、
     * 学期结束后放行、且它问的确实是 `closeDate` 那一天（不是"今天"）。
     */
    @Test
    fun `结班守卫按 closeDate 提问 学期结束后即使归属仍开放也能结班`() {
        val campusId = openKindergartenCampus()
        defineTerms(campusId)
        val clazzId = openClazz(campusId, name = "集训班")

        TenantContext.runWith(tenantA) {
            // 在读期 = 2026 秋季学期（2026-09-01..2027-02-24），有上界。
            clazzCommands.handle(
                ReviseClazzCmd(
                    meta = meta(),
                    clazzId = clazzId,
                    endTermId = TERM_AUTUMN_2026,
                    reason = "本期结束后结班",
                ),
            )
            entityManager.flush()
            entityManager.clear()

            val duringTerm = LocalDate.of(2026, 10, 15)
            val afterTerm = LocalDate.of(2027, 6, 30)
            // enrollment 的事实：学期内确有有效归属；学期结束日之后（已越过班级生效结束日）没有。
            // 关键：归属关系本身**仍然开放**（validTo = null），所以"按今天问"会永远为真。
            enrollmentPort.counts = { _, day -> if (day.isAfter(autumn2026To)) 0L else 1L }

            assertTrue(clazzRules.hasActiveMembers(clazzId, duringTerm))
            assertFalse(clazzRules.hasActiveMembers(clazzId, afterTerm))

            // ① 学期内结班被拒（守卫真的在拦）
            val rejected = assertFailsWith<BizException> {
                clazzCommands.handle(
                    CloseClazzCmd(meta = meta(), clazzId = clazzId, closeDate = duringTerm, reason = "提前结班"),
                )
            }
            assertEquals(ErrorCode.PARAM_INVALID, rejected.errorCode)
            assertEquals(ClazzStatus.ACTIVE, assertNotNull(clazzes.findById(clazzId)).status, "被拒后班级必须仍是 ACTIVE")

            // ② 学期结束之后结班成功 —— D8 死锁不回退
            clazzCommands.handle(
                CloseClazzCmd(meta = meta(), clazzId = clazzId, closeDate = afterTerm, reason = "学期结束后结班"),
            )
            entityManager.flush()
            entityManager.clear()
            assertEquals(ClazzStatus.CLOSED, assertNotNull(clazzes.findById(clazzId)).status)

            // ③ 守卫问的确实是 closeDate 那一天（不是"今天"，也不是别的什么日期）
            assertEquals(afterTerm, enrollmentPort.queries.last().second)
            assertEquals(clazzId, enrollmentPort.queries.last().first)
        }
    }

    @Test
    fun `结班持久化 closedDate 支持倒序排序并在重开后清空`() {
        val campusId = openKindergartenCampus()
        defineTerms(campusId)
        val clazzA = openClazz(campusId, name = "A班")
        val clazzB = openClazz(campusId, name = "B班")
        val clazzC = openClazz(campusId, name = "C班")
        val clazzD = openClazz(campusId, name = "D班")

        TenantContext.runWith(tenantA) {
            clazzCommands.handle(CloseClazzCmd(meta = meta(), clazzId = clazzA, closeDate = LocalDate.of(2026, 1, 15), reason = "结班"))
            clazzCommands.handle(CloseClazzCmd(meta = meta(), clazzId = clazzB, closeDate = LocalDate.of(2026, 7, 15), reason = "结班"))
            clazzCommands.handle(CloseClazzCmd(meta = meta(), clazzId = clazzC, closeDate = LocalDate.of(2026, 7, 15), reason = "结班"))
            clazzCommands.handle(CloseClazzCmd(meta = meta(), clazzId = clazzD, closeDate = LocalDate.of(2026, 9, 1), reason = "误结班"))
            entityManager.flush()
            entityManager.clear()

            val detailA = assertNotNull(clazzQueries.findClazz(clazzA, null, null))
            assertEquals(LocalDate.of(2026, 1, 15), detailA.closedDate)

            val closedPage = clazzQueries.searchClazzes(
                campusId = campusId,
                clazzType = null,
                status = ClazzStatus.CLOSED,
                timeStatus = null,
                gradeLevel = null,
                keyword = null,
                termId = null,
                asOfDate = null,
                page = ClazzPageRequest(page = 1, size = 20, sort = listOf("closedDate,desc", "id,desc")),
            )
            assertEquals(listOf(clazzD, clazzC, clazzB, clazzA), closedPage.items.map { it.clazzId })
            assertEquals(LocalDate.of(2026, 9, 1), closedPage.items.first().closedDate)

            clazzCommands.handle(ReopenClazzCmd(meta = meta(), clazzId = clazzD, reason = "误结班恢复"))
            entityManager.flush()
            entityManager.clear()

            val reopened = assertNotNull(clazzQueries.findClazz(clazzD, null, null))
            assertEquals(ClazzStatus.ACTIVE, reopened.status)
            assertNull(reopened.closedDate)
        }
    }

    private companion object {
        /** 入驻事件的创建者账号 id（本模块不消费，取雪花量级字面量以免与编号规则混淆）。 */
        const val CREATOR_ACCOUNT_ID = 7_400_000_000_001L

        const val TERM_AUTUMN_2026 = 7_401_001L
        const val TERM_AUTUMN_2027 = 7_401_002L
        const val TERM_WINTER_CAMP = 7_401_003L

        /** 形状合法但一定不存在的班级 id（单位序号 99999 不会被发放）。 */
        val MISSING_CLAZZ_ID: Long = OrgNodeNumbering.unitId(TestTenants.ORG_A, OrgNodeNumbering.MAX_SEQUENCE)
    }
}

/**
 * 日期感知的假 [EnrollmentPort]（S0 的 D8 验收用）。
 *
 * 为什么需要一个假的：**org-structure 自己的测试里没有 enrollment 的真实现**（它属 Phase 3.1），
 * 生产路径上注入的是恒返回 0 的 `PermissiveEnrollmentPort`。要证明"结班守卫按 `closeDate`
 * 提问、且学期结束后那一天不再有有效归属"就必须让这个答案**随 `asOfDate` 变化**、并且能被断言。
 *
 * 它同时把调用过的 `(clazzId, asOfDate)` 记下来：`hasActiveMembers` 是委派，
 * 单看"结班成功/失败"无法区分"守卫问了 closeDate"与"守卫问错了日期但答案恰好正确"——
 * 记录调用参数才能把这条口径钉死。
 */
class ItEnrollmentPort : EnrollmentPort {

    /** 给定班级在给定日期的有效归属数；默认 0（= 与 P3 之前的 permissive 行为一致）。 */
    var counts: (clazzId: Long, asOfDate: LocalDate) -> Long = { _, _ -> 0L }

    /** 全部被问过的 `(clazzId, asOfDate)`，按调用顺序。 */
    val queries: MutableList<Pair<Long, LocalDate>> = mutableListOf()

    override fun countActiveStudents(clazzId: Long, asOfDate: LocalDate): Long {
        queries += clazzId to asOfDate
        return counts(clazzId, asOfDate)
    }
}
