package com.kmpc.orgstructure.it

import com.kmpc.contracts.event.OnboardingStep
import com.kmpc.contracts.event.TenantRegisteredEvt
import com.kmpc.contracts.port.CalendarQueryPort
import com.kmpc.contracts.port.StructureQueryPort
import com.kmpc.contracts.port.TenantCampusCountPort
import com.kmpc.contracts.security.AccountPrincipal
import com.kmpc.contracts.vo.DayType
import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.orgstructure.application.command.CampusCalendarChangeService
import com.kmpc.orgstructure.application.command.CampusCalendarConfirmation
import com.kmpc.orgstructure.application.command.CampusCalendarPreviewCommand
import com.kmpc.orgstructure.application.command.CreateDepartmentCmd
import com.kmpc.orgstructure.application.command.ModifyOrgNodeCmd
import com.kmpc.orgstructure.application.command.NationalCalendarPublicationService
import com.kmpc.orgstructure.application.command.NationalCalendarYearService
import com.kmpc.orgstructure.application.command.OpenCampusCmd
import com.kmpc.orgstructure.application.command.OrgNodeCommandHandler
import com.kmpc.orgstructure.application.query.CALENDAR_DELETE
import com.kmpc.orgstructure.application.query.CALENDAR_LOGS
import com.kmpc.orgstructure.application.query.CALENDAR_READ
import com.kmpc.orgstructure.application.query.CALENDAR_SET
import com.kmpc.orgstructure.application.query.CALENDAR_TENANT_SCOPE
import com.kmpc.orgstructure.domain.calendar.CalendarDateType
import com.kmpc.orgstructure.domain.calendar.CampusCalendarAction
import com.kmpc.orgstructure.domain.calendar.CampusCalendarDefinition
import com.kmpc.orgstructure.domain.calendar.CampusCalendarSelection
import com.kmpc.orgstructure.domain.calendar.NationalCalendarDraftRow
import com.kmpc.orgstructure.domain.orgnode.OrgNodeNumbering
import com.kmpc.orgstructure.domain.port.OrgNodeRepository
import com.kmpc.orgstructure.infrastructure.event.OrgStructureTenantEventListener
import com.kmpc.orgstructure.infrastructure.outbox.OrgStructureEventTypeRegistrar
import com.kmpc.platform.domain.InvariantViolationException
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import com.kmpc.platform.testing.TestTenants
import jakarta.persistence.EntityManagerFactory
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * org-structure 的真实 MySQL 集成测试（Phase 0.7.3 的验收证据）。
 *
 * 覆盖的不是"方法能被调用"，而是**只有真库 + 真接线才能证伪的四条性质**：
 *
 * 1. **租户分表路由**：同一个逻辑表 `t_org_node` 在不同租户上下文里落到不同物理表，
 *    且 A 租户读不到 B 租户的数据（表级隔离 ADR-0001 的核心保证）；
 * 2. **发件箱落库**：E1/E2/E7/E8/E9 真的进了 `t_outbox_event_<tenantId>`
 *    （通道正确、类型已登记、与聚合状态同事务）；
 *    ⚠️ v2 班级的 E4/E5/E6 断言随 v2 模型（P2-3a）删除，v4 班级落地后由新的用例补回。
 * 3. **两个 OHS 端口的真实查询结果**：`StructureQueryPort` / `CalendarQueryPort`
 *    返回的是**库里的数据**，不是内存里的期望值（它们替换 Phase 2 attendance 的 mock，
 *    因此必须证明它们读得到真东西）；
 * 4. **总部订阅的幂等性**：`TenantRegisteredEvt` 重复投递只产生一个总部（`type=HQ`）。
 *
 * 测试类放在 `com.kmpc.orgstructure.it`（**不是**四层包内）是刻意的：组合根的包决定了
 * Spring 的默认扫描范围，把测试类放在四层包之下会让"测试自己扫到了什么"掩盖
 * "AutoConfiguration 是否真的接上了"。放在独立包里，被测的就是**生产接线路径**
 * （`META-INF/spring/...AutoConfiguration.imports`）。
 */
@SpringBootTest(
    classes = [OrgStructureIntegrationTest.TestApplication::class],
    // SQL 统计只在本类打开：批量取节点快照的"恒 1 条 SQL"必须用**真库计数**证明，
    // 而不是靠"我看代码里只查了一次"（探针不该悄悄改掉同模块其它测试类的运行条件）。
    properties = ["spring.jpa.properties.hibernate.generate_statistics=true"],
)
class OrgStructureIntegrationTest {

    /**
     * 测试用组合根。
     *
     * `@EntityScan("com.kmpc")`：本模块的三个实体 + `platform-outbox` 的四个实体
     * （后者证明发件箱表也在租户表清单里，会被一起克隆）。
     */
    @SpringBootApplication
    @EntityScan("com.kmpc")
    class TestApplication {

        /**
         * 固定起始号的雪花 id 替身：让测试数据的 id 可预测、可断言。
         *
         * 刻意不用真的 `SnowflakeIdGenerator`（那是生产默认）：它依赖系统时钟，
         * 断言里出现时间相关的 id 会让用例变得不可复现。`@ConditionalOnMissingBean`
         * 让这个 Bean 覆盖掉自动装配的默认实现——这正是那个条件注解存在的意义。
         */
        /**
         * 入驻步骤回报替身（生产里由 platform-tenant 供应）。
         *
         * 它让"总部建好后必须回报 `DEFAULT_DIVISION`"这条职责在本模块内可断言，
         * 而不必引入 platform-tenant 模块（理由见 `InMemoryOnboardingStepReportingPort`）。
         */
        @Bean
        fun itOnboardingStepReportingPort(): InMemoryOnboardingStepReportingPort =
            InMemoryOnboardingStepReportingPort()

        @Bean
        fun itIdGenerator(): IdGenerator = object : IdGenerator {
            private val counter = java.util.concurrent.atomic.AtomicLong(7_000_000_000L)
            override fun nextId(): Long = counter.getAndIncrement()
        }
    }

    @Autowired private lateinit var orgNodeCommands: OrgNodeCommandHandler

    @Autowired private lateinit var campusCalendarChanges: CampusCalendarChangeService

    @Autowired private lateinit var nationalYears: NationalCalendarYearService

    @Autowired private lateinit var nationalPublications: NationalCalendarPublicationService

    @Autowired private lateinit var jdbc: org.springframework.jdbc.core.JdbcTemplate

    @Autowired private lateinit var stepReporting: InMemoryOnboardingStepReportingPort

    @Autowired private lateinit var tenantEventListener: OrgStructureTenantEventListener

    @Autowired private lateinit var nodeRepository: OrgNodeRepository

    @Autowired private lateinit var structurePort: StructureQueryPort

    @Autowired private lateinit var calendarPort: CalendarQueryPort

    @Autowired private lateinit var campusCountPort: TenantCampusCountPort

    @Autowired private lateinit var dataSource: DataSource

    /** SQL 统计用（`generate_statistics=true` 在本类的 `@SpringBootTest` 上显式打开）。 */
    @Autowired private lateinit var entityManagerFactory: EntityManagerFactory

    private val tenantA: Long = TestTenants.ORG_A

    private val tenantB: Long = TestTenants.ORG_B

    /**
     * 一个**形状合法但一定不存在**的节点 id（用于"不存在"的分支）。
     *
     * 原来是 `"does-not-exist"` 这样的字符串：id 变 `bigint` 后，非数字 id 在协议层
     * （`@PathVariable Long`）与端口签名上就被排除了，于是"不存在"只能用数字表达。
     * 取合法单位 id 形状、但测试租户从未创建过的号（单位序号 99999 不会被发放）。
     */
    private val missingNodeId: Long = OrgNodeNumbering.unitId(TestTenants.ORG_A, OrgNodeNumbering.MAX_SEQUENCE)

    /**
     * 创建者账号 id（`TenantRegisteredEvt.creatorAccountId` 现在是 `bigint`）。
     *
     * 本模块**不消费**它（总部的创建者落位由 staffing 的入驻订阅方负责，不在本模块类路径上），
     * 因此只要是一个合法的正整数即可；取雪花量级的字面量以免与任何编号规则混淆。
     */
    private val creatorAccountId: Long = 7_000_000_000_001L

    @BeforeEach
    fun prepareSchema() {
        // 与生产"租户开通时按模版建分表"是同一条路径（ADR-0001）
        MySqlTestSupport.ensureTenantClones(dataSource, TestTables.ORG_TEMPLATES, TestTables.orgTenantIds())
        MySqlTestSupport.ensureTenantClones(
            dataSource,
            TestTables.OUTBOX_TENANT_TEMPLATES,
            TestTables.orgTenantIds(),
        )
        // 清场用 DELETE（TRUNCATE 是 DDL，会隐式提交并破坏测试的事务语义）
        MySqlTestSupport.deleteAll(dataSource, allOrgTables())
        MySqlTestSupport.deleteAll(dataSource, outboxTables())
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))

        // 组织编号计数器也要清：否则下一次运行的校区 id 从上次的号继续涨，id 不可复现
        MySqlTestSupport.deleteOrgSequences(dataSource, TestTables.orgTenantIds())

        // 步骤回报替身是**进程内可变状态**，用例之间必须清空（否则"回报了一次"这类断言会互相干扰）
        stepReporting.reset()
    }

    @AfterEach
    fun assertTemplatesEmpty() {
        TenantContext.clear()
        // 漏过租户改写的写入会落进模版表，被这条断言显式抓住（ADR-0004）
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TestTables.ORG_TEMPLATES)
        MySqlTestSupport.deleteAll(dataSource, outboxTables())
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))
    }

    // ── 主链路：命令 → 分表 → 发件箱 → OHS 端口 ───────────────────────────────

    @Test
    fun `命令链路写租户分表、事件进租户发件箱、OHS 端口读到真实数据`() {
        provisionHeadquartersViaEvent(tenantA, "集成测试机构")
        val campusId = openCampus(tenantA, "总校")
        val deptId = TenantContext.runWith(tenantA) {
            orgNodeCommands.handle(
                CreateDepartmentCmd(name = "教务部", parentId = campusId),
            ).aggregateId.toLong()
        }

        // ① 数据确实落在**本租户**的分表里（不是模版表、也不是别的租户）
        assertEquals(3L, MySqlTestSupport.count(dataSource, "t_org_node_$tenantA"))
        assertEquals(0L, MySqlTestSupport.count(dataSource, "t_org_node_$tenantB"), "B 租户不该有任何数据")

        // ② 事件真的进了本租户的发件箱，且类型已登记（未登记会在写侧快速失败）
        val eventTypes = outboxEventTypes(tenantA)
        assertTrue(OrgStructureEventTypeRegistrar.NAME_CAMPUS_OPENED in eventTypes, "E1 必须落库：$eventTypes")
        assertTrue(OrgStructureEventTypeRegistrar.NAME_DEPARTMENT_CREATED in eventTypes, "E2 必须落库：$eventTypes")
        assertTrue(OrgStructureEventTypeRegistrar.NAME_ORG_NODE_RENAMED !in eventTypes, "尚未改名，不该有 E3")

        // ③ 发件箱负载可解码（类型登记的作用：历史记录永远读得出来）
        val payload = MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT payload FROM t_outbox_event_$tenantA " +
                "WHERE event_type = '${OrgStructureEventTypeRegistrar.NAME_CAMPUS_OPENED}'",
        ).single()
        assertTrue(payload.contains("总校"), "负载必须是可读的 JSON：$payload")
        assertTrue(payload.contains(tenantA.toString()), "负载必须带 tenantId")

        // ④ StructureQueryPort（C2 OHS）——staffing 消费的就是这些方法。
        //
        // ⚠️ **V4 起本端口只据点与部门**：班级不再在组织树内（见 `StructureQueryPort` 的 KDoc），
        // 三个已弃用的班级方法在 v4 班级读侧落地前一律给"恒无班级"的答案。
        // 本用例建的就是一个"像班级的 id"（合法形状、从未创建）：它们必须给保守答案
        // （false / 空），而不是抛异常或报一个编造的名字。
        TenantContext.runWith(tenantA) {
            assertTrue(structurePort.existsNode(campusId))
            // "不存在的节点"必须用数字表达：id 变 `bigint` 后非数字 id 在端口签名上就不成立
            assertFalse(structurePort.existsNode(missingNodeId))
            assertEquals("总校", structurePort.nodeName(campusId))
            assertEquals(OrgNodeType.CAMPUS, structurePort.nodeType(campusId))
            assertEquals(campusId, structurePort.unitOf(deptId), "部门的所属单位是它挂的校区")
            // 校区是顶层单位（与总部同级），没有祖先 ⇒ 全路径就是它自己的名字；
            // 部门挂在校区下 ⇒ 全路径是"校区/部门"
            assertEquals("总校", structurePort.fullPath(campusId), "R1：全路径 = 祖先链名称拼接")
            assertEquals("总校/教务部", structurePort.fullPath(deptId))
            assertNull(structurePort.fullPath(missingNodeId))

            val clazzShapedId = OrgNodeNumbering.subUnitId(campusId, 1)
            assertFalse(structurePort.existsOpenClazz(clazzShapedId), "v4 班级读侧落地前：无班级可判")
            assertTrue(structurePort.activeClazzIds(campusId).isEmpty())
            assertTrue(structurePort.clazzBrief(listOf(clazzShapedId)).isEmpty())
        }
    }

    /**
     * 批量节点快照（`StructureQueryPort.nodeBriefs`）：**真库上恒为 1 条 SQL**，
     * 与入参个数、祖先链深度都无关；内容与单节点 `nodeName` / `fullPath` 逐字一致。
     *
     * ## 为什么这条用例必须存在（审计结论 #1a 的供应方一侧）
     *
     * staffing 的员工列表改造前逐个 id 问组织端口（每个员工 3~4 次），而查询侧
     * `open-in-view=false`、无事务 ⇒ 每次调用都是真打库。消费方改成了"整页一次批量调用"，
     * **这条断言把供应方那一半钉住**：批量的实现必须是"一次全量取回 + 内存拼祖先链"，
     * 不能退化成"循环调 `find(id)`"（那样消费方省下的调用会在供应方内部变成 N+1，
     * 而且从消费方完全看不出来）。
     */
    @Test
    fun `批量取节点快照恒为 1 条 SQL，内容与单节点点查逐字一致`() {
        provisionHeadquartersViaEvent(tenantA, "集成测试机构")
        val campusId = openCampus(tenantA, "总校")
        val deptId = TenantContext.runWith(tenantA) {
            orgNodeCommands.handle(
                CreateDepartmentCmd(name = "教务部", parentId = campusId),
            ).aggregateId.toLong()
        }

        val statistics = entityManagerFactory.unwrap(SessionFactoryImplementor::class.java).statistics

        TenantContext.runWith(tenantA) {
            statistics.clear()
            val briefs = structurePort.nodeBriefs(listOf(campusId, deptId, missingNodeId))
            val statements = statistics.prepareStatementCount

            assertEquals(
                1L,
                statements,
                "批量取节点快照必须只发 1 条 SQL（1 个 id 与 3 个 id 都是 1 条）：实际 $statements 条",
            )
            assertEquals("总校", briefs[campusId]?.name)
            assertEquals(
                structurePort.fullPath(campusId),
                briefs[campusId]?.fullPath,
                "批量结果的全路径必须与单节点点查一字不差（顶层单位 = 它自己的名字）",
            )
            assertEquals("教务部", briefs[deptId]?.name)
            assertEquals(
                structurePort.fullPath(deptId),
                briefs[deptId]?.fullPath,
                "祖先链拼接（R1）在批量路径上同样成立：总校/教务部",
            )
            assertNull(briefs[missingNodeId], "不存在的 id 不出现在映射里（调用方取值即 null）")

            // 入参翻倍也还是 1 条：查询次数与 id 个数无关（这正是消费方敢整页调用一次的依据）。
            // ⚠️ 总部的 id 必须在计数窗口**之前**读出来，否则 `findHeadquarters()` 自己那条 SQL
            // 会被一起算进来（第一次写这条断言时就是这么踩的：数字变成 2）。
            val headquarterId = nodeRepository.findHeadquarters()!!.nodeId
            statistics.clear()
            structurePort.nodeBriefs(listOf(campusId, deptId, headquarterId, missingNodeId))
            assertEquals(
                1L,
                statistics.prepareStatementCount,
                "入参个数不得影响查询次数（否则消费方的批量调用只是把 N+1 搬到了供应方）",
            )
        }
    }

    @Test
    fun `分校区数按租户分别统计，缺分表的租户返回 0`() {
        provisionHeadquartersViaEvent(tenantA, "集成测试机构")
        val campusId = openCampus(tenantA, "总校")
        openCampus(tenantA, "东校")
        // 部门不是校区：挂在校区下，但它不得计入"分校区数"
        TenantContext.runWith(tenantA) {
            orgNodeCommands.handle(CreateDepartmentCmd(name = "教务部", parentId = campusId))
        }
        provisionHeadquartersViaEvent(tenantB, "集成测试机构 B")

        // 一个**合法 7 位号、但从没有用例为它建过组织分表**的租户：模拟"已登记、还没入驻"
        val tenantWithoutShard = 9_999_001L

        val counts = campusCountPort.campusCountsOf(listOf(tenantA, tenantB, tenantWithoutShard))
        assertEquals(2, counts[tenantA], "只数 CAMPUS：总部与部门都不算")
        assertEquals(0, counts[tenantB], "B 只有总部，没有校区")
        assertEquals(
            0,
            counts[tenantWithoutShard],
            "缺组织分表的租户必须按 0 计，而不是抛 Table doesn't exist（清单里的合法状态）",
        )
        assertEquals(
            setOf(tenantA, tenantB, tenantWithoutShard),
            counts.keys,
            "批量结果不缺键：清单装配按 id 直接取值",
        )

        // 单租户点查与批量逐字一致
        assertEquals(2, campusCountPort.campusCountOf(tenantA))
        assertEquals(0, campusCountPort.campusCountOf(tenantB))
    }

    @Test
    fun `日历命令经端口合成：国家发布、校区定义、删除三层优先级`() {
        provisionHeadquartersViaEvent(tenantA, "日历测试机构")
        val campusId = openCampus(tenantA, "总校")
        val year = 9877
        val actorId = 7_000_000_099L
        val principal = AccountPrincipal(
            actorId, tenantA, 900_050_100_099L, "日历集成测试员",
            setOf(CALENDAR_TENANT_SCOPE, CALENDAR_READ, CALENDAR_SET, CALENDAR_DELETE, CALENDAR_LOGS),
            "org-it-calendar",
        )
        assertEquals(0L, jdbc.queryForObject("select count(*) from p_national_calendar_guard where id = ?", Long::class.javaObjectType, year))
        assertEquals(0L, jdbc.queryForObject("select count(*) from p_national_calendar_year where id = ?", Long::class.javaObjectType, year))
        try {
            val holiday = LocalDate.of(year, 5, 1) // 星期二（自然工作日）
            val second = LocalDate.of(year, 5, 2) // 星期三
            val makeup = LocalDate.of(year, 5, 5) // 星期六（自然休息日）

            val draft = nationalYears.replaceDraft(
                year, null,
                listOf(
                    NationalCalendarDraftRow(holiday, CalendarDateType.NATIONAL_HOLIDAY, "劳动节"),
                    NationalCalendarDraftRow(makeup, CalendarDateType.NATIONAL_MAKEUP_WORKDAY, "调休上班"),
                ),
                actorId,
            )
            val pubPreview = nationalPublications.preview(year, draft.revision!!, actorId)
            nationalPublications.confirm(year, pubPreview.previewToken, true, actorId)

            val nationalEvents = MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT DISTINCT event_type FROM p_outbox_event WHERE aggregate_id = '$year'",
            )
            assertTrue(OrgStructureEventTypeRegistrar.NAME_NATIONAL_CALENDAR_YEAR_PUBLISHED in nationalEvents)

            TenantContext.runWith(tenantA) {
                assertFalse(calendarPort.isWorkingDay(campusId, holiday))
                assertTrue(
                    calendarPort.isWorkingDay(campusId, makeup),
                    "国家 NATIONAL_MAKEUP_WORKDAY 必须让自然周末变成需考勤日",
                )

                // 校区定义优先于国家已发布：将 5 月 1 日与 2 日设为指定正常日
                val setPreview = campusCalendarChanges.preview(
                    principal, campusId,
                    CampusCalendarPreviewCommand(
                        CampusCalendarAction.SET,
                        CampusCalendarSelection(from = holiday, to = second),
                        CampusCalendarDefinition(CalendarDateType.DESIGNATED_NORMAL_DAY, "校区补课"),
                        false, null,
                    ),
                )
                val setReceipt = campusCalendarChanges.confirm(
                    principal, campusId,
                    CampusCalendarConfirmation(checkNotNull(setPreview.previewToken), true, setPreview.historyConfirmationRequired, null),
                )
                assertEquals(2, setReceipt.changedCount)
                assertTrue(calendarPort.isWorkingDay(campusId, holiday), "校区定义必须压掉国家 HOLIDAY")
                assertEquals(
                    DayType.CAMPUS_WORKDAY,
                    calendarPort.monthView(campusId, YearMonth.of(year, 5))
                        .single { it.date == holiday }.type,
                )

                // yearOverrides 只返回显式校区定义行（不含国家/自然推断）
                val overrides = calendarPort.yearOverrides(campusId, year)
                assertEquals(listOf(holiday, second), overrides.map { it.date })
                assertEquals(listOf(DayType.CAMPUS_WORKDAY), overrides.map { it.type }.distinct())

                // 删除某日定义：回落到国家已发布结论，且重复删除无副作用
                val delPreview = campusCalendarChanges.preview(
                    principal, campusId,
                    CampusCalendarPreviewCommand(
                        CampusCalendarAction.DELETE,
                        CampusCalendarSelection(dates = listOf(holiday)),
                        null, false, null,
                    ),
                )
                val delReceipt = campusCalendarChanges.confirm(
                    principal, campusId,
                    CampusCalendarConfirmation(checkNotNull(delPreview.previewToken), false, delPreview.historyConfirmationRequired, null),
                )
                assertEquals(1, delReceipt.changedCount)
                assertFalse(calendarPort.isWorkingDay(campusId, holiday), "删除后应回落到国家 HOLIDAY")

                val repeatPreview = campusCalendarChanges.preview(
                    principal, campusId,
                    CampusCalendarPreviewCommand(
                        CampusCalendarAction.DELETE,
                        CampusCalendarSelection(dates = listOf(holiday)),
                        null, false, null,
                    ),
                )
                assertTrue(repeatPreview.changes.isEmpty(), "重复删除不应产生变更")

                // monthView / workingDays / maxWorkingDate 三个方法的相互一致性
                val month = YearMonth.of(year, 5)
                val view = calendarPort.monthView(campusId, month)
                assertEquals(31, view.size)
                assertEquals(
                    view.filter { it.type.isAttendanceDay() }.map { it.date },
                    calendarPort.workingDays(campusId, month),
                )
                assertEquals(calendarPort.workingDays(campusId, month).last(), calendarPort.maxWorkingDate(campusId, month))

                val types = outboxEventTypes(tenantA)
                assertTrue(OrgStructureEventTypeRegistrar.NAME_CAMPUS_EFFECTIVE_CALENDAR_CHANGED in types, "有效变更事件：$types")
            }
        } finally {
            jdbc.update("delete from p_outbox_event where aggregate_id = ? and event_type = ?", year.toString(), OrgStructureEventTypeRegistrar.NAME_NATIONAL_CALENDAR_YEAR_PUBLISHED)
            jdbc.update("delete from p_national_calendar_publication_preview where calendar_year_id = ?", year)
            jdbc.update("delete from p_national_calendar_publication_audit where calendar_year_id = ?", year)
            jdbc.update("delete from p_national_calendar_draft_audit where calendar_year_id = ?", year)
            jdbc.update("delete from p_national_calendar_day where calendar_year_id = ?", year)
            jdbc.update("delete from p_national_calendar_year where id = ?", year)
            jdbc.update("delete from p_national_calendar_guard where id = ?", year)
        }
    }

    @Test
    fun `租户分表相互隔离：A 的命令不影响 B，端口在各自上下文里给各自的答案`() {
        provisionHeadquartersViaEvent(tenantA, "A 机构")
        provisionHeadquartersViaEvent(tenantB, "B 机构")
        val campusA = openCampus(tenantA, "A 总校")
        val campusB = openCampus(tenantB, "B 总校")

        assertEquals(2L, MySqlTestSupport.count(dataSource, "t_org_node_$tenantA"))
        assertEquals(2L, MySqlTestSupport.count(dataSource, "t_org_node_$tenantB"))

        TenantContext.runWith(tenantA) {
            assertTrue(structurePort.existsNode(campusA))
            assertFalse(structurePort.existsNode(campusB), "A 的上下文里不得看见 B 的节点（表级隔离的核心）")
            assertEquals("A 总校", structurePort.fullPath(campusA))
        }
        TenantContext.runWith(tenantB) {
            assertTrue(structurePort.existsNode(campusB))
            assertFalse(structurePort.existsNode(campusA))
            assertEquals("B 总校", structurePort.fullPath(campusB))
        }

        // 发件箱也在各自的分表里：A 的事件不该出现在 B 的发件箱
        assertTrue(outboxEventTypes(tenantA).contains(OrgStructureEventTypeRegistrar.NAME_CAMPUS_OPENED))
        val bPayloads = MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT payload FROM t_outbox_event_$tenantB WHERE event_type = " +
                "'${OrgStructureEventTypeRegistrar.NAME_CAMPUS_OPENED}'",
        )
        assertEquals(1, bPayloads.size, "B 只应有自己那一条 E1")
        assertTrue(bPayloads.single().contains("B 总校"))
        assertFalse(bPayloads.single().contains("A 总校"))
    }

    // ── 订阅路径 ──────────────────────────────────────────────────────────────

    @Test
    fun `TenantRegisteredEvt 订阅幂等：重复投递只建一个总部`() {
        val event = TenantRegisteredEvt(
            tenantId = tenantA,
            name = "幂等机构",
            creatorAccountId = creatorAccountId,
            registeredAt = Instant.parse("2026-03-01T00:00:00Z"),
        )

        tenantEventListener.on(event)

        // 建好总部必须**回报入驻步骤**：编排方（platform-tenant）据此判定"能否激活租户"。
        // 这条断言是"回报职责留在本上下文"的证据——没有它，本模块只能证明总部建好了，
        // 证明不了"编排方会知道总部建好了"。
        assertEquals(
            listOf(tenantA to OnboardingStep.DEFAULT_DIVISION),
            stepReporting.successes.toList(),
            "总部建好后必须回报 DEFAULT_DIVISION",
        )
        assertTrue(stepReporting.failures.isEmpty(), "成功路径不得产生失败回报：${stepReporting.failures}")

        val hq = TenantContext.runWith(tenantA) { nodeRepository.findHeadquarters() }
        assertNotNull(hq)
        assertEquals(OrgNodeType.HQ, hq.type)
        assertEquals("幂等机构", hq.name)
        assertEquals(OrgNodeNumbering.headquartersId(tenantA), hq.nodeId, "总部 id 必须等于 租户 id + 00001")
        assertEquals(1L, MySqlTestSupport.count(dataSource, "t_org_node_$tenantA"))

        // 同一个事件**对象**再投递一次（模拟 at-least-once 的重复投递）：
        // 去重表命中 → 业务不执行；即便去重行被清理，业务幂等（findHeadquarters 命中即返回）也兜住
        tenantEventListener.on(event)

        assertEquals(
            1L,
            MySqlTestSupport.count(dataSource, "t_org_node_$tenantA"),
            "重复投递不得产生两个总部",
        )
        assertEquals(
            1,
            stepReporting.successes.size,
            "重复投递不得重复回报步骤（去重命中即不执行委托，因此回报也只发生一次）",
        )

        // 总部无业务命令面：不发事件（蓝图采用"直接落投影"）
        assertFalse(
            outboxEventTypes(tenantA).contains(OrgStructureEventTypeRegistrar.NAME_CAMPUS_OPENED),
            "订阅路径不该产生 E1",
        )

        // 总部必须能被组织查询看见（全路径的起点；员工也挂在它下面）
        TenantContext.runWith(tenantA) {
            assertTrue(structurePort.existsNode(hq.nodeId))
            assertEquals("幂等机构", structurePort.fullPath(hq.nodeId), "顶层单位的全路径就是它自己的名字")
        }
    }

    @Test
    fun `未初始化组织树的租户不得建校区，父单位缺失不得建部门`() {
        // ① 总部还不存在（没走订阅）就建校区：明确拒绝，而不是"顺手补一个总部"——
        //    后者会把入驻流程的缺陷掩盖成"看起来能用"
        val noHq = assertFailsWith<InvariantViolationException> {
            TenantContext.runWith(tenantA) {
                // `stage` 照样给合法值：本条要断言的是**总部不存在**这条守卫，
                // 不能让它被"学段没填"抢先报错（否则测试会因为错误的原因通过）
                orgNodeCommands.handle(OpenCampusCmd(name = "孤儿校区", stage = "PRIMARY"))
            }
        }
        assertTrue(noHq.message!!.contains("总部不存在"), "报错必须点明原因：${noHq.message}")

        // ② 父单位不存在就建部门：同样明确拒绝（"当作顶层单位"会把笔误变成挂错的树）
        provisionHeadquartersViaEvent(tenantA, "有总部的机构")
        assertFailsWith<IllegalStateException> {
            TenantContext.runWith(tenantA) {
                orgNodeCommands.handle(CreateDepartmentCmd(name = "孤儿部门", parentId = missingNodeId))
            }
        }

        // 失败的两次命令都不得留下半写数据（只剩订阅建的那一个总部）
        assertEquals(1L, MySqlTestSupport.count(dataSource, "t_org_node_$tenantA"), "失败不得留下半写数据")
    }

    // ── 辅助 ──────────────────────────────────────────────────────────────────

    /**
     * 用真实的订阅入口建立**总部**（不是直接调仓储：走生产路径才能证明它接得上）。
     *
     * 总部 id 是确定的（`租户 id + 00001`），但仍从仓储回读一遍：
     * 这条断言证明"订阅路径真的把行写进了本租户的分表"，而不只是把 id 算对了。
     */
    private fun provisionHeadquartersViaEvent(tenantId: Long, tenantName: String): Long {
        tenantEventListener.on(
            TenantRegisteredEvt(
                tenantId = tenantId,
                name = tenantName,
                creatorAccountId = creatorAccountId,
                registeredAt = Instant.parse("2026-03-01T00:00:00Z"),
            ),
        )
        return TenantContext.runWith(tenantId) {
            requireNotNull(nodeRepository.findHeadquarters()).nodeId
        }
    }

    /**
     * 建校区（顶层单位，不需要 parentId；`stage` 必填，V4.4 §4.1）。
     *
     * 学段取 `PRIMARY`：本类只关心组织节点链路（编号、路由、发件箱），不关心具体学段；
     * 学段本身的守卫与读写由 `OrgNodeTest`（聚合）与 `OrgStructureApiTest`（HTTP）覆盖。
     */
    private fun openCampus(tenantId: Long, name: String): Long =
        TenantContext.runWith(tenantId) {
            // `aggregateId` 是发件箱的通用**字符串**字段（刻意保持 `String`），
            // 命令回执把它带出来；这里转回数字 id，后续断言用的都是数字口径。
            orgNodeCommands.handle(OpenCampusCmd(name = name, stage = "PRIMARY")).aggregateId.toLong()
        }

    /** 本租户发件箱里的事件类型（按 event_type 去重）。 */
    private fun outboxEventTypes(tenantId: Long): List<String> =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT DISTINCT event_type FROM t_outbox_event_$tenantId",
        )

    /** org 模版表 + 两个租户的分表（清理与断言用）。 */
    private fun allOrgTables(): List<String> = TestTables.orgAllTables()

    /** 发件箱模版表 + 两个租户的分表。 */
    private fun outboxTables(): List<String> =
        TestTables.templatesWithClones(TestTables.OUTBOX_TENANT_TEMPLATES, TestTables.orgTenantIds())
}
