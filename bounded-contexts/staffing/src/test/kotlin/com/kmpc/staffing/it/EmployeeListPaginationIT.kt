package com.kmpc.staffing.it

import com.kmpc.contracts.port.TenantBrief
import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.contracts.vo.TeachingType
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import com.kmpc.platform.testing.TestTenants
import com.kmpc.staffing.application.command.AssignTeachingCmd
import com.kmpc.staffing.application.command.EmployeeAccountLinkHandler
import com.kmpc.staffing.application.command.EmployeeCommandHandler
import com.kmpc.staffing.application.command.LinkEmployeeAccountCmd
import com.kmpc.staffing.application.command.OnboardEmployeeCmd
import com.kmpc.staffing.application.command.ResignEmployeeCmd
import com.kmpc.staffing.application.query.EmployeePageRequest
import com.kmpc.staffing.application.query.EmployeeQueryService
import com.kmpc.staffing.application.query.EmployeeView
import com.kmpc.staffing.domain.employee.EmployeeListFilter
import com.kmpc.staffing.domain.employee.EmployeeNumbering
import com.kmpc.staffing.domain.employee.EmployeeProfile
import com.kmpc.staffing.domain.employee.EmployeeStatus
import com.kmpc.staffing.domain.employee.TestNodeIds
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 员工列表分页真库验收：覆盖分页窗口不重不漏、`SqlRowRecorder` 集合行级断言、默认排序前缀等价与契约边界。
 * 使用测试租户 `9000701`。详见 `docs/backend/design-notes/staffing.md`。
 */
@SpringBootTest(classes = [EmployeeListPaginationIT.TestApplication::class])
@AutoConfigureMockMvc
class EmployeeListPaginationIT {

    @SpringBootApplication
    @EntityScan("com.kmpc")
    class TestApplication {

        /** 入驻步骤回报替身（生产里由 platform-tenant 供应；入驻订阅方依赖它）。 */
        @Bean
        fun itOnboardingStepReportingPort(): InMemoryOnboardingStepReportingPort =
            InMemoryOnboardingStepReportingPort()

        /** 固定起始号的雪花 id 替身（与同模块其它测试类错开，见类 KDoc）。 */
        @Bean
        fun itIdGenerator(): IdGenerator = object : IdGenerator {
            private val counter = AtomicLong(8_700_000_000L)
            override fun nextId(): Long = counter.getAndIncrement()
        }

        /** 固定时钟：让"入职时间/离职时间"这类出参可复现。 */
        @Bean
        fun itClock(): Clock = Clock.fixed(Instant.parse("2026-09-01T00:00:00Z"), ZoneOffset.UTC)

        @Bean
        fun itStructureQueryPort(): InMemoryStructureQueryPort = InMemoryStructureQueryPort()

        @Bean
        fun itClazzQueryPort(): InMemoryClazzQueryPort = InMemoryClazzQueryPort()

        @Bean
        fun itRoleCatalogPort(): InMemoryRoleCatalogPort = InMemoryRoleCatalogPort()

        @Bean
        fun itTenantRoleProvisioningPort(): InMemoryTenantRoleProvisioningPort =
            InMemoryTenantRoleProvisioningPort()

        @Bean
        fun itAccountProvisioningPort(): InMemoryAccountProvisioningPort = InMemoryAccountProvisioningPort()

        @Bean
        fun itNotificationPort(): RecordingNotificationPort = RecordingNotificationPort()

        @Bean
        fun itTenantViewPort(): TenantViewPort = object : TenantViewPort {
            override fun statusOf(tenantId: Long): TenantStatus? =
                if (tenantId == TestTenants.STAFFING_A) TenantStatus.ACTIVE else null

            override fun nameOf(tenantId: Long): String? =
                if (tenantId == TestTenants.STAFFING_A) "分页测试机构" else null

            override fun briefsOf(tenantIds: Collection<Long>): Map<Long, TenantBrief> =
                tenantIds.distinct()
                    .filter { it == TestTenants.STAFFING_A }
                    .associateWith { TenantBrief(tenantId = it, name = "分页测试机构", status = TenantStatus.ACTIVE) }

            override fun allTenants(): List<TenantBrief> =
                listOf(TenantBrief(tenantId = TestTenants.STAFFING_A, name = "分页测试机构", status = TenantStatus.ACTIVE))
        }

        /**
         * 把容器里的 `dataSource` 换成**记录行数**的包装（`SqlRowRecorder`）。
         *
         * 注册成 `BeanPostProcessor` 而不是自己 `@Bean` 建 DataSource：后者要重新解析
         * `kmp3-test-datasource.properties` 那一整套连接参数（Druid 池、UTC 时区、`ddl-auto` 校验源），
         * 一旦与基座漂移，测出来的就不是生产路径了。包装则完全不碰配置。
         */
        @Bean
        fun itSqlRowCounting(): SqlRowCountPostProcessor = SqlRowCountPostProcessor()
    }

    @Autowired private lateinit var mockMvc: MockMvc

    @Autowired private lateinit var employeeCommands: EmployeeCommandHandler

    @Autowired private lateinit var linkCommands: EmployeeAccountLinkHandler

    @Autowired private lateinit var queries: EmployeeQueryService

    @Autowired private lateinit var structure: InMemoryStructureQueryPort

    @Autowired private lateinit var clazzes: InMemoryClazzQueryPort

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var sqlRowCounting: SqlRowCountPostProcessor

    private val tenantA: Long = TestTenants.STAFFING_A

    /** A 租户的总部（单位之一）。 */
    private val headquartersA: Long = EmployeeNumbering.employeeId(tenantA, 1)

    /** A 租户的校区甲（单位之一）。 */
    private val campusA: Long = EmployeeNumbering.employeeId(tenantA, 2)

    /** A 租户的校区乙（第二个单位 ⇒ `unitId` 筛选的判别数据集）。 */
    private val campusB: Long = EmployeeNumbering.employeeId(tenantA, 3)

    private val departmentA: Long = TestNodeIds.subNodeId(campusA, 1)

    private val departmentB: Long = TestNodeIds.subNodeId(campusB, 1)

    private val clazzA: Long = TestNodeIds.subNodeId(campusA, 2)

    private var phoneSequence = 700

    private fun nextPhone(): String = "1399999${(phoneSequence++).toString().padStart(4, '0')}"

    @BeforeEach
    fun prepareSchema() {
        MySqlTestSupport.ensureTenantClones(dataSource, TestTables.STAFFING_TEMPLATES, TestTables.staffingTenantIds())
        MySqlTestSupport.ensureTenantClones(
            dataSource,
            TestTables.OUTBOX_TENANT_TEMPLATES,
            TestTables.staffingTenantIds(),
        )
        MySqlTestSupport.deleteAll(dataSource, TestTables.staffingTenantTables())
        // 平台表按**测试租户**收窄（整表 DELETE 会删掉同库其他租户的关联行）
        MySqlTestSupport.deleteStaffingLinks(dataSource, TestTables.staffingTenantIds())
        MySqlTestSupport.deleteAll(dataSource, outboxTables())
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))
        MySqlTestSupport.deleteStaffingSequences(dataSource, TestTables.staffingTenantIds())

        phoneSequence = 700
        structure.put(headquartersA, OrgNodeType.HQ, "分页测试机构")
        structure.put(campusA, OrgNodeType.CAMPUS, "总校", unitId = campusA)
        structure.put(campusB, OrgNodeType.CAMPUS, "东校", unitId = campusB)
        structure.put(departmentA, OrgNodeType.DEPARTMENT, "教务部", unitId = campusA)
        structure.put(departmentB, OrgNodeType.DEPARTMENT, "教务部", unitId = campusB)
        clazzes.putClazz(clazzA, campusA, name = "一年一班", displayName = "一年级·一年一班", clazzType = ClazzType.PROMOTION)
    }

    @AfterEach
    fun cleanUp() {
        TenantContext.clear()
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TestTables.STAFFING_TEMPLATES)
        MySqlTestSupport.deleteAll(dataSource, TestTables.staffingTenantTables())
        MySqlTestSupport.deleteStaffingLinks(dataSource, TestTables.staffingTenantIds())
        MySqlTestSupport.deleteAll(dataSource, outboxTables())
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))
        MySqlTestSupport.deleteStaffingSequences(dataSource, TestTables.staffingTenantIds())
    }

    // ── ① 分页窗口：把全集不重不漏地切完 ─────────────────────────────────────────

    @Test
    fun `分页窗口把全集不重不漏地切完（无筛选）`() {
        repeat(10) { onboard("员工$it", campusA, departmentA) }

        val expected = referenceIds()
        assertEquals(10, expected.size, "前置自检：库里有 10 名员工")

        val windowed = allWindowIds(EmployeeListFilter(), size = 3)
        assertEquals(expected, windowed, "连续页拼起来必须**逐行等于**全集（同一顺序）：不重、不漏、不换序")
        assertEquals(expected.size, windowed.toSet().size, "同一名员工不得出现在两页里")

        // 10 = 3 + 3 + 3 + 1：最后一页不满，且第 5 页必须为空（越界 ⇒ 空，而不是回到第 1 页）
        assertEquals(3, windowIds(EmployeeListFilter(), page = 1, size = 3).size)
        assertEquals(1, windowIds(EmployeeListFilter(), page = 4, size = 3).size)
        assertEquals(emptyList(), windowIds(EmployeeListFilter(), page = 5, size = 3))
        assertEquals(4, pageOf(EmployeeListFilter(), size = 3).totalPages)
    }

    @Test
    fun `分页窗口把筛选后的子集不重不漏地切完，且 total 就是筛选后条数`() {
        // 校区甲 6 人（其中 2 人注销）、校区乙 5 人（其中 1 人注销）⇒ 全量 11
        repeat(6) { onboard("甲$it", campusA, departmentA) }
        repeat(5) { onboard("乙$it", campusB, departmentB) }
        val resigned = referenceIds("unit_id = $campusA").take(2) + referenceIds("unit_id = $campusB").take(1)
        resigned.forEach { resign(it) }

        // ① 按单位：窗口 == 该单位的全集顺序；total == 该单位条数（不是 11）
        val unitAIds = referenceIds("unit_id = $campusA")
        assertEquals(6, unitAIds.size)
        val unitAFilter = EmployeeListFilter(unitId = campusA)
        assertEquals(unitAIds, allWindowIds(unitAFilter, size = 2), "按 unitId 的窗口必须逐行等于该单位全集")
        assertEquals(6L, pageOf(unitAFilter, size = 2).total, "total 必须是**符合筛选**的条数，不是全租户人数")
        assertEquals(3, pageOf(unitAFilter, size = 2).totalPages)

        // ② 按状态（2026-10-05 刚从内存过滤下推到 SQL 的那条路径）
        val resignedIds = referenceIds("employee_status = 'RESIGNED'")
        assertEquals(3, resignedIds.size)
        val resignedFilter = EmployeeListFilter(status = EmployeeStatus.RESIGNED)
        assertEquals(resignedIds, allWindowIds(resignedFilter, size = 1), "按 status 的窗口必须逐行等于已注销全集")
        assertEquals(3L, pageOf(resignedFilter, size = 1).total)

        val activeIds = referenceIds("employee_status = 'ACTIVE'")
        assertEquals(8, activeIds.size)
        val activeFilter = EmployeeListFilter(status = EmployeeStatus.ACTIVE)
        assertEquals(activeIds, allWindowIds(activeFilter, size = 3), "在职同理")
        assertEquals(8L, pageOf(activeFilter, size = 3).total)

        // ③ 两个条件是 **and**：total 必须同时反映它们
        val bothFilter = EmployeeListFilter(unitId = campusA, status = EmployeeStatus.RESIGNED)
        assertEquals(2, referenceIds("unit_id = $campusA AND employee_status = 'RESIGNED'").size)
        assertEquals(referenceIds("unit_id = $campusA AND employee_status = 'RESIGNED'"), allWindowIds(bothFilter, size = 1))
        assertEquals(2L, pageOf(bothFilter, size = 1).total)
        assertEquals(11L, pageOf(EmployeeListFilter(), size = 5).total, "不带筛选时 total 才是全租户条数")
    }

    // ── ② 与改造前的默认顺序逐行前缀等价（旧实现重建对照） ────────────────────────

    @Test
    fun `默认分页与改造前的全量列表逐行前缀等价（旧实现重建对照）`() {
        val ids = (1..7).map { onboardFullShape("员工$it") }

        // "旧实现"的重建：它的 SQL 就是 `select e from EmployeeEntity e order by e.id`
        // （默认排序与它逐字一致），装配走同一份 assemble（单行 vs 整页的字段一致性另有内容护栏）。
        val expectedOldFullList: List<EmployeeView> = referenceIds().map { employeeId ->
            TenantContext.runWith(tenantA) { queries.get(employeeId) }
        }
        assertEquals(7, expectedOldFullList.size)
        assertEquals(ids.sorted(), expectedOldFullList.map { it.employeeId }, "对照实现取的就是全集、按 id 升序")

        // 整份等价：size=7 的一页 == 旧实现的全量结果（**逐字段**，data class 相等）
        val whole = pageOf(EmployeeListFilter(), page = 1, size = 7)
        assertEquals(expectedOldFullList, whole.items, "分页后的整份结果必须与改造前的全量结果逐字段相同")
        assertEquals(7L, whole.total)

        // 前缀等价：第 1 页 3 行 == 旧结果的前 3 行；第 3 页（7 = 3 + 3 + 1）== 旧结果的第 7 行
        assertEquals(expectedOldFullList.take(3), pageOf(EmployeeListFilter(), page = 1, size = 3).items)
        assertEquals(expectedOldFullList.drop(3).take(3), pageOf(EmployeeListFilter(), page = 2, size = 3).items)
        assertEquals(expectedOldFullList.drop(6), pageOf(EmployeeListFilter(), page = 3, size = 3).items)

        // 默认排序 == 显式 `id,asc`（口径写在契约里：默认 `id asc` 与改造前的 `order by e.id` 逐字一致）
        assertEquals(
            pageOf(EmployeeListFilter(), page = 1, size = 7).items,
            TenantContext.runWith(tenantA) {
                queries.page(EmployeeListFilter(), EmployeePageRequest(page = 1, size = 7, sort = listOf("id,asc"))).items
            },
        )
    }

    // ── ③ 行级证据：集合子查询只覆盖本页宿主 ─────────────────────────────────────

    @Test
    fun `行级证据：三个集合表只取本页行数（两段式分页真的省了行）`() {
        // 5 名员工、每人 1 个部门 + 1 个任教段 + 1 个显式角色 ⇒ 每个集合表共 **5** 行；取 `size=2` 的第 2 页。
        //
        // ⚠️ 这条用例是本片**唯一**能证明"分页省下了行"的装置，它抓到过一个真实缺陷：
        // 直觉写法"一条 `select e … limit ? offset ?`"在 `@Fetch(SUBSELECT)` 下**省不了行**——
        // 实测 Hibernate 的集合子查询是
        // `… where employee_id in (select id from t_employee_<t> where opt_deleted = 0)`
        // （**没有 limit，也没有 order by**）⇒ `size=2` 的一页，三个集合表各取回 **5** 行，
        // 而语句条数依然正常（这正是"数语句条数抓不住行数回归"）。
        // 修法是两段式：先只取本页 id（标量投影），再 `where e.id in (:ids)` 取聚合——
        // 集合子查询的宿主范围因此被限制在本页。
        repeat(5) { onboardFullShape("员工$it") }
        val expectedIds = referenceIds().drop(2).take(2)
        assertEquals(2, expectedIds.size)

        val recorder = sqlRowCounting.recorder
        assertNotNull(recorder, "SqlRowCountPostProcessor 没有包装 dataSource —— 行级证据取不到，不要用别的手段绕过")
        recorder.clear()

        val page = pageOf(EmployeeListFilter(), page = 2, size = 2)
        assertEquals(expectedIds, page.items.map { it.employeeId }, "前置自检：取到的正是第 2 页那两行")

        val statements = recorder.statements
        println("[行级证据] 本次分页调用打出的语句（表 → 行数）：")
        statements.forEach { println("  ${it.rows} 行  ${it.sql.replace(Regex("\\s+"), " ").take(260)}") }

        val employeeTable = "t_employee_$tenantA"
        val countRows = statements.filter { it.outerTable == employeeTable && it.isCount }
        assertEquals(1, countRows.size, "分页的 total 应当**恰好**一条 count 语句：${statements.map { it.outerTable }}")
        assertEquals(1, countRows.single().rows, "count(*) 恒返回一行")

        val employeeRows = statements.filter { it.outerTable == employeeTable && !it.isCount }
        assertEquals(2, employeeRows.size, "员工表上应当恰好两条：先取本页 id、再按 id 取聚合")
        employeeRows.forEach { statement ->
            assertEquals(
                2,
                statement.rows,
                "员工表上的语句取了 ${statement.rows} 行，而不是本页的 2 行：${statement.sql}",
            )
        }
        assertTrue(
            employeeRows.any { it.sql.lowercase().contains("select ee1_0.id") || it.sql.contains("select e.id") || it.sql.contains(".id from") },
            "其中一条应当是**只取 id** 的标量投影（第一段；它不加载聚合，因此不触发集合表）：" +
                employeeRows.map { it.sql },
        )

        listOf("t_employee_department", "t_employee_teaching", "t_employee_role").forEach { template ->
            val collection = statements.filter { it.isCollectionOf("${template}_$tenantA") }
            assertEquals(1, collection.size, "$template 的集合查询应当恰好一条（SUBSELECT 批量）")
            assertEquals(
                2,
                collection.single().rows,
                "$template 的子查询取了 ${collection.single().rows} 行，而不是本页的 2 行 —— " +
                    "集合子查询的宿主范围没有被限制在本页（分页省掉的行数又回来了）。" +
                    "SQL=${collection.single().sql}",
            )
            assertTrue(
                collection.single().sql.lowercase().contains("in (?"),
                "集合子查询的内层子查询应当带上本页的 id 条件（`id in (?, ?)`），" +
                    "否则宿主范围仍是全租户：${collection.single().sql}",
            )
        }

        // 装配仍然正确：本页两行各自的集合内容都在（行数被限制住 ≠ 内容缺失）
        assertEquals(listOf(departmentA), page.items[0].departments.map { it.nodeId })
        assertEquals(listOf(clazzA), page.items[0].teachings.map { it.clazzId })
        assertEquals(listOf("coach"), page.items[0].explicitRoleCodes)
    }

    // ── ④ 契约的其他面 ───────────────────────────────────────────────────────────

    @Test
    fun `参数边界：非法 page、size、sort、status 一律 400 加 90001`() {
        onboard("张三", campusA, departmentA)

        val illegal = listOf(
            "page=0" to "page 从 1 起（0 不是合法页号）",
            "page=-1" to "负数页号",
            "page=abc" to "非数字页号",
            "size=0" to "size 下界",
            "size=201" to "size 上界（硬上限 200）",
            "size=100000" to "远超上限",
            "size=abc" to "非数字 size",
            "sort=phone" to "白名单外的排序字段（掩码号排序会泄漏/看起来乱）",
            "sort=id,sideways" to "非法排序方向",
            "sort=idCardNo" to "敏感字段不在白名单",
            "sort=derivedRoleCodes,asc" to "派生字段不在白名单（不在 SQL 里）",
            "status=FOO" to "非法状态枚举",
            "unitId=abc" to "非数字单位 id",
        )
        TenantContext.runWith(tenantA) {
            illegal.forEach { (query, _) ->
                mockMvc.get("/api/staffing/employees?$query") {
                }.andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
                }
            }
        }
        // `90001` 是**既有**码（`PARAM_INVALID`），本片没有新增错误码
        assertEquals(90001, ErrorCode.PARAM_INVALID.code, "本片沿用既有 90001，不新增错误码")
    }

    @Test
    fun `默认值与显式传参完全一致`() {
        repeat(3) { onboard("员工$it", campusA, departmentA) }

        fun body(url: String): String = TenantContext.runWith(tenantA) {
            mockMvc.get(url) { }.andReturn().response.contentAsString
        }

        val default = body("/api/staffing/employees")
        assertTrue(default.contains("\"items\""), "响应必须是分页外壳：$default")
        assertEquals(
            default,
            body("/api/staffing/employees?page=1&size=20&sort=id,asc"),
            "缺省值必须与显式传 `page=1&size=20&sort=id,asc` 逐字节一致",
        )
        assertEquals(
            default,
            body("/api/staffing/employees?sort=id"),
            "`sort=id`（方向缺省 asc）也必须是同一个结果",
        )
        assertEquals(
            default,
            body("/api/staffing/employees?page=&size="),
            "空串参数按未传处理（Spring 对包装类型把空串转成 null），不报错",
        )
    }

    @Test
    fun `越界页返回 200 加空数组加真实 total（不是 400）`() {
        repeat(3) { onboard("员工$it", campusA, departmentA) }

        TenantContext.runWith(tenantA) {
            mockMvc.get("/api/staffing/employees?page=99&size=10") {
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.items.length()") { value(0) }
                jsonPath("$.data.page") { value(99) }
                jsonPath("$.data.size") { value(10) }
                jsonPath("$.data.total") { value("3") }
                jsonPath("$.data.totalPages") { value(1) }
            }
        }
        // 越界**不是**"查不到数据"：`total` 仍是真实的筛选后条数
        assertEquals(3L, pageOf(EmployeeListFilter(), page = 99, size = 10).total)
        assertEquals(1, pageOf(EmployeeListFilter(), page = 99, size = 10).totalPages)
    }

    @Test
    fun `排序白名单逐字段与 SQL 的 ORDER BY 一致（name 是 collation 序，不是拼音序）`() {
        // 名字刻意取成"拼音序 ≠ 码点序"的一组：若有人把排序改成拼音序（或反过来），这条会红
        val names = listOf("阿宝", "波波", "陈晨", "丁丁", "张三", "李四")
        names.forEachIndexed { index, name ->
            val unit = if (index % 2 == 0) campusA else campusB
            onboard(name, unit, if (unit == campusA) departmentA else departmentB, onboardedAt = "2026-08-0${index + 1}T00:00:00Z")
        }
        // 制造 status / resignedAt 的取值差异：注销最后两名（固定时钟 ⇒ 两条 resignedAt 相同，
        // 于是 `sort=status`/`sort=resignedAt` 都**必然并列**，靠 `id ASC` 兜底才稳定）
        val allIds = referenceIds()
        assertEquals(6, allIds.size)
        resign(allIds[4])
        resign(allIds[5])

        // 每个白名单字段 × 两个方向：结果顺序必须与"同一条 ORDER BY 的 SQL"逐行一致。
        // 并列键的兜底是 `id ASC`（仓储在显式键不含 id 时追加）——这正是"稳定"的含义。
        val cases = listOf(
            Triple("id", "id", false),
            Triple("name", "employee_name", true),
            Triple("unitId", "unit_id", true),
            Triple("status", "employee_status", true),
            Triple("onboardedAt", "onboarded_at", true),
            Triple("resignedAt", "resigned_at", true),
        )
        cases.forEach { (field, column, hasIdTieBreak) ->
            listOf("asc", "desc").forEach { direction ->
                val tieBreak = if (hasIdTieBreak && field != "id") ", id ASC" else ""
                val expected = referenceIds(orderBy = "$column ${direction.uppercase()}$tieBreak")
                val actual = TenantContext.runWith(tenantA) {
                    queries.page(
                        EmployeeListFilter(),
                        EmployeePageRequest(page = 1, size = 200, sort = listOf("$field,$direction")),
                    ).items.map { it.employeeId }
                }
                assertEquals(expected, actual, "`sort=$field,$direction` 的顺序与 SQL `ORDER BY $column ${direction.uppercase()}$tieBreak` 不一致")
            }
        }

        // 稳定：同一请求连打两次，顺序必须一模一样（并列键没有兜底时这里会随机红）
        val once = idsSortedBy("status,asc")
        val twice = idsSortedBy("status,asc")
        assertEquals(once, twice, "同一排序键重复请求必须给出同一顺序（并列以 id 兜底）")

        // 非拼音序的**显式**口径：只断言"与数据库 collation 一致"，不断言具体顺序
        val byNameInDatabase = referenceIds(orderBy = "employee_name ASC, id ASC")
        assertEquals(byNameInDatabase, idsSortedBy("name,asc"), "`name` 排序必须与数据库 collation 一致")
        println("[排序口径] `name` 的数据库 collation 序 = ${byNameInDatabase.map { id -> names[referenceIds().indexOf(id)] }}（不是拼音序）")
    }

    // ── 夹具 ─────────────────────────────────────────────────────────────────────

    /** 建档（可指定单位/部门/入职时间），返回员工 id。 */
    private fun onboard(
        name: String,
        unitId: Long,
        departmentId: Long,
        onboardedAt: String = "2026-09-01T00:00:00Z",
    ): Long = TenantContext.runWith(tenantA) {
        employeeCommands.handle(
            OnboardEmployeeCmd(
                profile = EmployeeProfile(
                    name = name,
                    phone = nextPhone(),
                    onboardedAt = Instant.parse(onboardedAt),
                ),
                unitId = unitId,
                departmentIds = setOf(departmentId),
                // 刻意用非派生码：三类教师角色不能手工授予（30013）
                roleCodes = setOf("coach"),
            ),
        ).aggregateId.toLong()
    }

    /** 建档 + 一个开放任教段 + 一个有效账号关联（列表装配的完整形态）。 */
    private fun onboardFullShape(name: String): Long {
        val employeeId = onboard(name, campusA, departmentA)
        TenantContext.runWith(tenantA) {
            employeeCommands.handle(AssignTeachingCmd(employeeId, clazzA, TeachingType.TEACHER, LocalDate.of(2026, 9, 1)))
            linkCommands.handle(LinkEmployeeAccountCmd(employeeId))
        }
        return employeeId
    }

    private fun resign(employeeId: Long) {
        TenantContext.runWith(tenantA) { employeeCommands.handle(ResignEmployeeCmd(employeeId, "分页用例")) }
    }

    /** 参照实现：**直接用 SQL** 取 id（与 JPQL 的 `order by` 同一份排序键）。 */
    private fun referenceIds(where: String = "1 = 1", orderBy: String = "id ASC"): List<Long> =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT id FROM t_employee_$tenantA WHERE opt_deleted = 0 AND ($where) ORDER BY $orderBy",
        ).map { it.toLong() }

    private fun pageOf(filter: EmployeeListFilter, page: Int = 1, size: Int = 20) =
        TenantContext.runWith(tenantA) { queries.page(filter, EmployeePageRequest(page = page, size = size)) }

    private fun windowIds(filter: EmployeeListFilter, page: Int, size: Int): List<Long> =
        pageOf(filter, page, size).items.map { it.employeeId }

    /**
     * 按 `size` 连续翻页，把各页 id 拼起来（翻到空页为止；上限 100 页防止写错死循环）。
     *
     * 这**不**依赖任何对照实现：它是"分页窗口必须把全集切完"这条性质本身。
     */
    private fun allWindowIds(filter: EmployeeListFilter, size: Int): List<Long> {
        val collected = mutableListOf<Long>()
        for (page in 1..100) {
            val ids = windowIds(filter, page, size)
            if (ids.isEmpty()) return collected
            collected += ids
        }
        error("翻页超过 100 页仍未取空——`page`/`offset` 很可能算错了")
    }

    private fun idsSortedBy(sort: String): List<Long> = TenantContext.runWith(tenantA) {
        queries.page(EmployeeListFilter(), EmployeePageRequest(page = 1, size = 200, sort = listOf(sort)))
            .items.map { it.employeeId }
    }

    /**
     * 本用例要清理的发件箱**分表**（`t_outbox_event_<tenantId>`）。
     *
     * 展开成实际表名而不是模版名：`deleteAll` 执行的是 `DELETE FROM <表>`，
     * 对模版表动手等于往模版表写入（基座有一条"模版表必须始终为空"的断言盯着它）。
     */
    private fun outboxTables(): List<String> = TestTables.OUTBOX_TENANT_TEMPLATES.flatMap { template ->
        TestTables.staffingTenantIds().map { "${template}_$it" }
    }
}
