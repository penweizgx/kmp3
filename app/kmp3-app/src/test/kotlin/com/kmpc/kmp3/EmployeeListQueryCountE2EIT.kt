package com.kmpc.kmp3

import com.kmpc.contracts.event.TenantRegisteredEvt
import com.kmpc.orgstructure.application.command.CreateDepartmentCmd
import com.kmpc.orgstructure.application.command.OpenCampusCmd
import com.kmpc.orgstructure.application.command.OrgNodeCommandHandler
import com.kmpc.orgstructure.infrastructure.event.OrgStructureTenantEventListener
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import com.kmpc.staffing.application.command.EmployeeCommandHandler
import com.kmpc.staffing.application.command.OnboardEmployeeCmd
import com.kmpc.staffing.application.query.EmployeeQueryService
import com.kmpc.staffing.domain.employee.EmployeeListFilter
import com.kmpc.staffing.domain.employee.EmployeeListKeyword
import com.kmpc.staffing.domain.employee.EmployeeProfile
import jakarta.persistence.EntityManagerFactory
import java.time.Instant
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * 员工列表的端到端 SQL 条数护栏（真实组合根、无替身，租户号 `9199999`）。
 * 分页改造后无任教段恒 8 条 SQL（与员工数无关）；逐条拆解与改造前后对比见
 * `docs/backend/design-notes/platform-and-app.md` §4.4。
 */
@SpringBootTest(
    // SQL 统计只在本类打开（探针不该改掉其它测试类的运行条件）
    properties = [
        // SQL 统计只在本类打开（探针不该改掉其它测试类的运行条件）
        "spring.jpa.properties.hibernate.generate_statistics=true",
        // ⚠️ **必须**关掉发件箱投递：`Statistics` 是**整个 EntityManagerFactory 共享**的计数器，
        // 而 app 的测试配置默认打开投递（间隔 200ms 的后台线程轮询 `p_outbox_event`）。
        // 不关的话，后台线程的语句会随机落进计数窗口里——实测同一条用例三次跑出 6/8、6/15、10/6
        // 三组互不相同的数字（第一次以为是自己漏了 N+1，排查后才定位到是后台线程）。
        // 本用例测的是**读侧装配**，不依赖投递，关掉它才有可复现的测量。
        "kmpc.outbox.dispatch.enabled=false",
    ],
)
class EmployeeListQueryCountE2EIT {

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var entityManagerFactory: EntityManagerFactory

    @Autowired private lateinit var employeeQueries: EmployeeQueryService

    @Autowired private lateinit var employeeCommands: EmployeeCommandHandler

    @Autowired private lateinit var orgNodeCommands: OrgNodeCommandHandler

    @Autowired private lateinit var orgTenantListener: OrgStructureTenantEventListener

    /** app 端到端 IT 号段的上界（见类 KDoc 的"数据与清场"）。 */
    private val tenantId: Long = 9_199_999L

    private var phoneSequence = 500

    @BeforeEach
    fun prepareSchema() {
        MySqlTestSupport.ensureTenantClones(dataSource, templateNames(), listOf(tenantId))
        MySqlTestSupport.deleteAll(dataSource, templateNames().map { "${it}_$tenantId" })
        MySqlTestSupport.deleteStaffingLinks(dataSource, listOf(tenantId))
        MySqlTestSupport.deleteStaffingSequences(dataSource, listOf(tenantId))
        MySqlTestSupport.deleteOrgSequences(dataSource, listOf(tenantId))
        phoneSequence = 500
    }

    @AfterEach
    fun cleanUp() {
        TenantContext.clear()

        // 投递器的"租户通道提示"必须先删：它是**平台表**，分表被 DROP 之后它仍然指向本租户，
        // 于是后台调度每 200ms 去读一张不存在的 `t_outbox_event_9199999`，
        // 在测试输出里刷出成片的 ERROR（看起来像投递坏了，其实只是清场漏了一行）。
        // 同一坑 `EndToEndSmokeIT.cleanUp()` 里已有记录，这里按它的做法收尾。
        MySqlTestSupport.execute(
            dataSource,
            "DELETE FROM ${TestTables.TENANT_HINT} WHERE tenant_id = '$tenantId'",
        )

        // 分表整表删掉（而不是只清行）：本租户是"只属于本用例"的临时租户，
        // 留着空表会让 `information_schema` 上多出十张没人认领的表。
        MySqlTestSupport.dropTables(dataSource, templateNames().map { "${it}_$tenantId" })
        MySqlTestSupport.deleteStaffingLinks(dataSource, listOf(tenantId))
        MySqlTestSupport.deleteStaffingSequences(dataSource, listOf(tenantId))
        MySqlTestSupport.deleteOrgSequences(dataSource, listOf(tenantId))
    }

    @Test
    fun `真实组合根下员工列表恒为 8 条 SQL：1 名与 5 名相同`() {
        val campusId = seedOrgTree()
        val departmentId = TenantContext.runWith(tenantId) {
            orgNodeCommands.handle(CreateDepartmentCmd(name = "教务部", parentId = campusId))
                .aggregateId.toLong()
        }

        val first = onboard("张三", campusId, departmentId)
        insertActiveLinks(listOf(first))

        TenantContext.runWith(tenantId) {
            // 预热一次（让连接池、Hibernate 的元模型与查询计划就绪），不计入对比
            statementsOf { employeeQueries.page() }

            val numberOfOne = statementsOf { employeeQueries.page() }

            val rest = (1..4).map { index -> onboard("员工$index", campusId, departmentId) }
            insertActiveLinks(rest)

            val numberOfFive = statementsOf { employeeQueries.page() }

            val page = employeeQueries.page()
            println(
                "[E2E 查询计数] 1 名员工：SQL=$numberOfOne；5 名员工：SQL=$numberOfFive" +
                    "（count 1 + 员工行 1 + 三个集合表 3 + 有效关联 1 + 组织节点批量 1）",
            )

            // `keyword`（片2）只改 `where`：语句条数必须与不带关键字**逐字相同**。
            // 这条与 staffing 模块内的同名录护栏是同一件事在两个装配上的验证：模块内是内存替身，
            // 这里跨上下文端口是**真实供应方**，因此它还顺带证明"关键字没有引发任何跨上下文查询"
            // （关键字只覆盖本上下文的三列：姓名 / 完整手机号 / 工号）。
            val keywordFilter = EmployeeListFilter(keyword = EmployeeListKeyword.parse("员工"))
            employeeQueries.page(filter = keywordFilter) // 预热：让这一条查询形状先编译一次，不计入对比
            val numberOfKeyword = statementsOf { employeeQueries.page(filter = keywordFilter) }
            println("[E2E 查询计数] 带关键字（命中 4 名）：SQL=$numberOfKeyword")
            assertEquals(
                numberOfFive,
                numberOfKeyword,
                "带关键字之后语句数从 $numberOfFive 变成 $numberOfKeyword：关键字只该改 where",
            )
            assertEquals(
                LIST_SQL_BUDGET,
                numberOfKeyword,
                "带关键字的列表调用也必须是 $LIST_SQL_BUDGET 条（与不带关键字同一预算）",
            )

            assertEquals(5, page.items.size, "前置自检：页面上确实有 5 名员工")
            assertEquals(5L, page.total, "分页外壳的 total 是筛选后条数（本用例无筛选 ⇒ 全租户 5 人）")
            assertNotNull(page.items.first { it.employeeId == first }.accountId, "关联必须在真实装配里被读到")
            assertEquals(
                "总校",
                page.items.first { it.employeeId == first }.unitPath,
                "顶层单位的全路径就是它自己的名字（部门的祖先链拼接由 org 的 IT 用真库断言）",
            )

            assertEquals(
                numberOfOne,
                numberOfFive,
                "员工从 1 名增到 5 名后，员工列表打库的语句数从 $numberOfOne 变成 $numberOfFive——" +
                    "列表装配里又出现了随行数增长的查询（N+1）",
            )
            assertEquals(
                LIST_SQL_BUDGET,
                numberOfFive,
                "列表装配的 SQL 条数超出预算：count 1 + 员工行 1 + 三个集合表各 1（SUBSELECT）" +
                    "+ 有效关联 1 + 组织节点批量 1（本用例无任教段 ⇒ 班级端口不发查询）",
            )
        }
    }

    // ── 辅助 ────────────────────────────────────────────────────────────────

    /** 进行一次被计数的调用（清空统计 → 执行 → 读次数）。 */
    private fun statementsOf(call: () -> Any): Long {
        val statistics = entityManagerFactory.unwrap(SessionFactoryImplementor::class.java).statistics
        statistics.clear()
        call()
        return statistics.prepareStatementCount
    }

    /** 建总部（走真实订阅入口）与一个校区，返回校区 id。 */
    private fun seedOrgTree(): Long {
        orgTenantListener.on(
            TenantRegisteredEvt(
                tenantId = tenantId,
                name = "查询计数临时机构",
                // 本模块的订阅方不消费创建者（员工档案由入驻链路另建），取一个合法的雪花量级字面量
                creatorAccountId = 7_700_000_000_001L,
                registeredAt = Instant.parse("2026-03-01T00:00:00Z"),
            ),
        )
        return TenantContext.runWith(tenantId) {
            orgNodeCommands.handle(OpenCampusCmd(name = "总校", stage = "PRIMARY")).aggregateId.toLong()
        }
    }

    /** 建档（挂在校区 + 一个部门下）：走真实命令处理器与真实端口。 */
    private fun onboard(name: String, campusId: Long, departmentId: Long): Long =
        TenantContext.runWith(tenantId) {
            employeeCommands.handle(
                OnboardEmployeeCmd(
                    profile = EmployeeProfile(
                        name = name,
                        phone = "1399999${(phoneSequence++).toString().padStart(4, '0')}",
                        onboardedAt = Instant.parse("2026-09-01T00:00:00Z"),
                    ),
                    unitId = campusId,
                    departmentIds = setOf(departmentId),
                ),
            ).aggregateId.toLong()
        }

    /**
     * 直接写有效关联行。
     *
     * 刻意**不走** `EmployeeAccountLinkHandler`：它会经 `TenantViewPort` 查 `p_tenant` 的名称
     * 并真的去建平台账号（本用例既没有入驻案也没有账号授权），而本用例要测的是**读侧的装配次数**，
     * 关联怎么来与它无关。表的写入形状与处理器一致（`status = ACTIVE` + `active_flag = 1`）。
     */
    private fun insertActiveLinks(employeeIds: List<Long>) {
        employeeIds.forEach { employeeId ->
            val accountId = 7_700_000_000_000L + employeeId % 10_000
            val now = System.currentTimeMillis()
            MySqlTestSupport.execute(
                dataSource,
                "INSERT INTO p_employee_account_link " +
                    "(id, tenant_id, account_id, employee_id, status, active_flag, linked_at, " +
                    "opt_created_at, opt_modified_at, opt_version, opt_deleted) " +
                    "VALUES (?, ?, ?, ?, 'ACTIVE', 1, NOW(6), ?, ?, 0, 0)",
                accountId,
                tenantId,
                accountId,
                employeeId,
                now,
                now,
            )
        }
    }

    /** 本用例要克隆/清理的全部模版表（org + staffing + 发件箱）。 */
    private fun templateNames(): List<String> =
        TestTables.ORG_TEMPLATES + TestTables.STAFFING_TEMPLATES + TestTables.OUTBOX_TENANT_TEMPLATES

    private companion object {
        /**
         * 无任教段时的预算：**count 1** + 本页 id 1 + 员工聚合 1 + 三个集合表 3 + 关联 1 + 组织节点 1。
         *
         * "本页 id"那一格是**两段式**分页的第一段（2026-10-05）：三个集合是
         * `EAGER + @Fetch(SUBSELECT)`，Hibernate 的集合子查询**不带上层的 `limit`**，
         * 只发一条带 `limit ? offset ?` 的聚合查询会"语句条数正常、行数一行没省"
         * （实测见 `EmployeeListPaginationIT`）。多一条语句换回行数。
         */
        const val LIST_SQL_BUDGET = 8L
    }
}
