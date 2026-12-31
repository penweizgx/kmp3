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
import com.kmpc.staffing.application.command.ReleaseTeachingCmd
import com.kmpc.staffing.application.command.ResignEmployeeCmd
import com.kmpc.staffing.application.query.EmployeePageRequest
import com.kmpc.staffing.application.query.EmployeeQueryService
import com.kmpc.staffing.domain.employee.EmployeeListFilter
import com.kmpc.staffing.domain.employee.EmployeeListKeyword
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
 * 员工列表关键字检索（`?keyword=`）真库验收：覆盖三列命中、LIKE 转义、归一化、边界拒绝与组合分页行数护栏。
 * 使用测试租户 `9000701`，员工 id 经发号器生成（`9000701xxxxx`）。详见 `docs/backend/design-notes/staffing.md`。
 */
@SpringBootTest(classes = [EmployeeListKeywordIT.TestApplication::class])
@AutoConfigureMockMvc
class EmployeeListKeywordIT {

    @SpringBootApplication
    @EntityScan("com.kmpc")
    class TestApplication {

        /** 入驻步骤回报替身（生产里由 platform-tenant 供应；入驻订阅方依赖它）。 */
        @Bean
        fun itOnboardingStepReportingPort(): InMemoryOnboardingStepReportingPort =
            InMemoryOnboardingStepReportingPort()

        /** 固定起始号的雪花 id 替身（只服务员工以外的聚合；员工 id 由租户序号发号，见类 KDoc）。 */
        @Bean
        fun itIdGenerator(): IdGenerator = object : IdGenerator {
            private val counter = AtomicLong(8_800_000_000L)
            override fun nextId(): Long = counter.getAndIncrement()
        }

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
                if (tenantId == TestTenants.STAFFING_A) "关键字检索测试机构" else null

            override fun briefsOf(tenantIds: Collection<Long>): Map<Long, TenantBrief> =
                tenantIds.distinct()
                    .filter { it == TestTenants.STAFFING_A }
                    .associateWith {
                        TenantBrief(tenantId = it, name = "关键字检索测试机构", status = TenantStatus.ACTIVE)
                    }

            override fun allTenants(): List<TenantBrief> =
                listOf(
                    TenantBrief(
                        tenantId = TestTenants.STAFFING_A,
                        name = "关键字检索测试机构",
                        status = TenantStatus.ACTIVE,
                    ),
                )
        }

        /** 把容器里的 `dataSource` 换成**记录行数**的包装（`SqlRowRecorder`，见该夹具的 KDoc）。 */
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

    private val headquartersA: Long = EmployeeNumbering.employeeId(tenantA, 1)

    private val campusA: Long = EmployeeNumbering.employeeId(tenantA, 2)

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
        structure.put(headquartersA, OrgNodeType.HQ, "关键字检索测试机构")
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

    // ── ① 三个字段各自命中 ───────────────────────────────────────────────────────

    @Test
    fun `按姓名命中：子串匹配，大小写取决于列的排序规则而不是 lower()`() {
        val zhang = onboard("张三", campusA, departmentA)
        val li = onboard("李四", campusA, departmentA)
        onboard("Alice", campusB, departmentB)

        assertEquals(listOf(zhang), hitIds("张三"), "整名命中")
        assertEquals(listOf(zhang), hitIds("张"), "子串命中（按字匹配，不是前缀匹配）")
        assertEquals(listOf(li), hitIds("四"))
        assertEquals(listOf(zhang), hitIds(" 张 "), "关键字前后空白被 trim 掉之后照样命中")

        // 大小写口径：**不写 lower()**，靠列的排序规则（本仓表是 utf8mb4 / *_ci）
        val alice = referenceIds("employee_name = 'Alice'").single()
        assertEquals(listOf(alice), hitIds("ALICE"), "大小写不敏感来自列排序规则（口径写进 docs/API.md §3.9）")

        assertEquals(emptyList(), hitIds("不存在的人"))
        assertEquals(0L, pageOf(keyword("不存在的人")).total, "没命中时 total = 0（不是全租户条数）")
        assertEquals(0, pageOf(keyword("不存在的人")).totalPages, "total = 0 ⇒ totalPages = 0")
    }

    @Test
    fun `按完整手机号命中：含带空格或连字符的输入形态，掩码串则搜不到`() {
        val first = onboard("员工甲", campusA, departmentA, phone = "13999990701")
        onboard("员工乙", campusA, departmentA, phone = "13999990702")

        assertEquals(listOf(first), hitIds("13999990701"), "完整号码命中——**前端旧实现做不到**（它手里只有掩码串）")
        assertEquals(listOf(first), hitIds("99990701"), "手机号也是子串匹配（按后 8 位找人）")

        // 归一化：检索侧与建档侧必须是同一套（否则用户输入 `139-9999-0701` 搜不到库里的 `13999990701`）
        assertEquals(listOf(first), hitIds("139-9999-0701"), "带连字符的输入必须先归一化再匹配")
        assertEquals(listOf(first), hitIds("139 9999 0701"), "带空格的输入同理（从通讯录粘贴的常见形态）")

        // 反面证据：响应里的掩码串搜不到 —— 证明**库里存的是归一化原值、只有响应才脱敏**
        assertEquals(emptyList(), hitIds("139****0701"), "掩码串不是库里的值，搜不到（脱敏只发生在响应侧）")
        assertEquals(0L, pageOf(keyword("139****0701")).total)
        // 响应侧确实仍然是脱敏的（口径没被"为了方便检索"改掉）
        val shown = TenantContext.runWith(tenantA) { queries.get(first) }
        assertEquals("139****0701", shown.phone, "检索按原值、响应按掩码：两条口径各自成立")
    }

    @Test
    fun `按工号命中：12 位员工编号的子串（保住前端旧实现的工号匹配）`() {
        val first = onboard("一", campusA, departmentA)
        onboard("二", campusA, departmentA)
        onboard("三", campusB, departmentB)

        assertEquals(listOf(first), hitIds(first.toString()), "完整 12 位工号命中")
        assertEquals(listOf(first), hitIds("00001"), "工号子串命中（与前端旧实现的 `includes` 同口径）")

        // 工号是**子串**匹配，因此租户前缀部分也能搜到——如实钉住这个语义（不是"精确匹配"）
        val allIds = referenceIds()
        assertEquals(3, allIds.size, "前置自检：库里有 3 名员工")
        assertEquals(allIds, hitIds("9000701"), "按 12 位编号的租户前缀搜会命中全体（子串语义，与前端旧实现一致）")
    }

    // ── ② 转义：五个形态只命中"真的含该字符"的行 ─────────────────────────────────

    @Test
    fun `LIKE 通配符转义：百分号 下划线 反斜杠 组合与转义符自身都按字面匹配`() {
        // 名字里刻意放进这些字符（外加一个不含任何特殊字符的对照行）：
        // 不做转义时 `keyword=%` 会返回**全部 6 行**，而 `keyword=_` 会匹配任意单字符
        val percent = onboard("甲%乙", campusA, departmentA)
        val underscore = onboard("丙_丁", campusA, departmentA)
        val backslash = onboard("戊\\己", campusA, departmentA)
        val both = onboard("庚%_辛", campusA, departmentA)
        val bang = onboard("壬!癸", campusA, departmentA)
        val plain = onboard("普通姓名", campusB, departmentB)

        val allIds = referenceIds()
        assertEquals(6, allIds.size, "前置自检：6 行（5 个特殊字符行 + 1 个对照行）")

        assertEquals(listOf(percent, both).sorted(), hitIds("%"), "`%` 只命中名字里真的含 % 的行（不是全表）")
        assertEquals(listOf(underscore, both).sorted(), hitIds("_"), "`_` 不再是「任意单字符」")
        assertEquals(listOf(backslash), hitIds("\\"), "反斜杠在 escape '!' 下是普通字符，按字面命中")
        assertEquals(listOf(both), hitIds("%_"), "组合形态 `%_` 按两个字面字符匹配")
        assertEquals(listOf(bang), hitIds("!"), "转义符自身被转义（`!` → `!!`），不会退化成通配")

        // 每个形态的 total 都必须是**精确的那个数**，而不是全表（全表 = 通配符没被转义）
        assertEquals(2L, pageOf(keyword("%")).total)
        assertEquals(2L, pageOf(keyword("_")).total)
        assertEquals(1L, pageOf(keyword("\\")).total)
        assertEquals(1L, pageOf(keyword("%_")).total)
        assertEquals(1L, pageOf(keyword("!")).total)
        // 对照行在任何形态下都不该出现
        listOf("%", "_", "\\", "%_", "!").forEach { raw ->
            assertTrue(plain !in hitIds(raw), "不含特殊字符的对照行不该被 `$raw` 命中")
        }
    }

    @Test
    fun `原始 SQL 证据：命中语句里带着 escape 子句（转义真的进了语句）`() {
        onboard("甲%乙", campusA, departmentA)
        onboard("普通姓名", campusA, departmentA)

        val recorder = sqlRowCounting.recorder
        assertNotNull(recorder, "SqlRowCountPostProcessor 没有包装 dataSource —— SQL 证据取不到")
        recorder.clear()

        assertEquals(1, hitIds("%").size, "前置自检：`%` 只命中 1 行（转义生效）")

        val employeeTable = "t_employee_$tenantA"
        val keywordStatements = recorder.statements.filter {
            it.outerTable == employeeTable && it.sql.lowercase().contains("like")
        }
        println("[关键字 SQL 证据] 关键字命中相关的语句（表 → 行数）：")
        keywordStatements.forEach { println("  ${it.rows} 行  ${it.sql.replace(Regex("\\s+"), " ")}") }

        assertEquals(2, keywordStatements.size, "关键字条件进 count 与「本页 id」两条语句（列表聚合里没有 where）")
        keywordStatements.forEach { statement ->
            assertTrue(
                statement.sql.lowercase().contains("escape '!'"),
                "关键字条件必须带 `escape '!'` 子句，否则 `%`/`_` 会退化成通配符：${statement.sql}",
            )
            assertTrue(
                statement.sql.lowercase().contains("cast("),
                "工号那一支是 `cast(e.id as string) like ?`（Hibernate 译成 `cast(id as char)`）：${statement.sql}",
            )
        }
    }

    // ── ③ 归一化后为空 ⇒ 不发手机号条件 ──────────────────────────────────────────

    @Test
    fun `关键字归一化后为空时不发手机号条件（否则 like 空模式会匹配一切）`() {
        repeat(3) { onboard("员工$it", campusA, departmentA) }

        // `---` / `-` 去空白后**非空**（所以不是"未传"），但手机号归一化之后是空串：
        // 此时若照常拼 `phone like '%%'`，就会变成"列出全部人"——一次静默的错误答案
        listOf("---", "-", " -- ", "-\t-").forEach { raw ->
            val filter = keyword(raw)
            assertEquals(0L, pageOf(filter).total, "`$raw` 不该命中任何人（更不该匹配全部）")
            assertEquals(emptyList(), hitIds(raw), "`$raw` 的 items 必须是空数组")
        }
    }

    // ── ④ 空白不过滤、超长拒绝 ───────────────────────────────────────────────────

    @Test
    fun `空白关键字不过滤；50 字放行、51 字 400 加 90001 加 fieldErrors 不截断`() {
        repeat(3) { onboard("员工$it", campusA, departmentA) }

        val default = body("/api/staffing/employees")
        assertEquals(
            default,
            body("/api/staffing/employees", "keyword" to ""),
            "空串关键字必须与不传**逐字节一致**（前端 allow-clear 清空输入框会发 `keyword=`）",
        )
        assertEquals(
            default,
            body("/api/staffing/employees", "keyword" to "   "),
            "全空白同理（trim 后为空 ⇒ 不过滤）",
        )
        assertEquals(
            default,
            body("/api/staffing/employees", "keyword" to "\t\n"),
            "制表符/换行也算空白",
        )

        TenantContext.runWith(tenantA) {
            // 50 字 = `employee_name` 的列宽，放行（匹配不到人是正常的）
            mockMvc.get("/api/staffing/employees") { param("keyword", "a".repeat(50)) }.andExpect {
                status { isOk() }
                jsonPath("$.data.items.length()") { value(0) }
            }
            // 51 字：**拒绝而不是截断**（截断会让"我搜的东西没在结果里"变得无法解释）
            mockMvc.get("/api/staffing/employees") { param("keyword", "a".repeat(51)) }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
                jsonPath("$.data.fieldErrors.keyword") { exists() }
            }
        }
        assertEquals(90001, ErrorCode.PARAM_INVALID.code, "本片沿用既有 90001，不新增错误码")
    }

    // ── ⑤ 组合：筛选 × 分页 × 排序下落，total 与"窗口不重不漏" ─────────────────────

    @Test
    fun `keyword 与 unitId-status-排序组合时 total 是筛选后条数，且窗口把该筛选全集切完`() {
        repeat(6) { onboard("甲班0$it", campusA, departmentA) }
        repeat(6) { onboard("乙班0$it", campusB, departmentB) }
        // 校区甲 2 人注销、校区乙 1 人注销 ⇒ 用于"keyword ∧ unitId ∧ status"的三重组合
        referenceIds("unit_id = $campusA").take(2).forEach { resign(it) }
        referenceIds("unit_id = $campusB").take(1).forEach { resign(it) }
        assertEquals(12, referenceIds().size, "前置自检：库里 12 名员工")

        // ① 只有 keyword：窗口（size=5）必须逐行等于"该筛选的全集"
        val byName = keyword("班")
        val allMatched = referenceIds("employee_name like '%班%'")
        assertEquals(12, allMatched.size)
        assertEquals(allMatched, allWindowIds(byName, size = 5), "连续页拼起来必须逐行等于该筛选全集")
        assertEquals(12L, pageOf(byName).total, "total 是**筛选后**条数（本例里恰好是全租户）")

        // ② keyword ∧ unitId（AND）：另一个单位一条都不该漏进来
        val unitAFilter = keyword("班", unitId = campusA)
        val unitAMatched = referenceIds("employee_name like '%班%' AND unit_id = $campusA")
        assertEquals(6, unitAMatched.size)
        assertEquals(unitAMatched, allWindowIds(unitAFilter, size = 2))
        assertEquals(6L, pageOf(unitAFilter).total)
        assertEquals(0L, pageOf(keyword("甲班", unitId = campusB)).total, "keyword 与 unitId 是 **and**：乙校区没有「甲班」")
        assertEquals(emptyList(), hitIds("甲班", unitId = campusB))

        // ③ keyword ∧ status（AND）：注销状态可查，两个状态互斥
        val activeMatched = referenceIds("employee_name like '%甲班%' AND employee_status = 'ACTIVE'")
        assertEquals(4, activeMatched.size)
        assertEquals(activeMatched, allWindowIds(keyword("甲班", status = EmployeeStatus.ACTIVE), size = 3))
        assertEquals(4L, pageOf(keyword("甲班", status = EmployeeStatus.ACTIVE)).total)
        val resignedMatched = referenceIds("employee_name like '%甲班%' AND employee_status = 'RESIGNED'")
        assertEquals(2, resignedMatched.size)
        assertEquals(resignedMatched, allWindowIds(keyword("甲班", status = EmployeeStatus.RESIGNED), size = 1))
        assertEquals(2L, pageOf(keyword("甲班", status = EmployeeStatus.RESIGNED)).total)
        assertEquals(6L, pageOf(keyword("甲班")).total, "不带状态时两个状态都算（6 人）")

        // ④ keyword ∧ 排序：窗口顺序必须与同一条 ORDER BY 的 SQL 逐行一致（并列以 id 兜底）
        val sortedBySql = referenceIds("employee_name like '%班%'", orderBy = "employee_name DESC, id ASC")
        assertEquals(
            sortedBySql,
            allWindowIds(byName, size = 4, sort = "name,desc"),
            "带关键字的排序窗口必须与 SQL 的 ORDER BY employee_name DESC, id ASC 逐行一致",
        )
        assertEquals(
            referenceIds("employee_name like '%班%'", orderBy = "unit_id ASC, id ASC"),
            allWindowIds(byName, size = 5, sort = "unitId,asc"),
            "换一个排序键同理（`unitId` 并列多，靠 id 兜底才稳定）",
        )

        // ⑤ 三重组合：keyword ∧ unitId ∧ status
        val tripleMatched = referenceIds(
            "employee_name like '%班%' AND unit_id = $campusA AND employee_status = 'RESIGNED'",
        )
        assertEquals(2, tripleMatched.size)
        assertEquals(tripleMatched, allWindowIds(keyword("班", unitId = campusA, status = EmployeeStatus.RESIGNED), size = 1))
        assertEquals(2L, pageOf(keyword("班", unitId = campusA, status = EmployeeStatus.RESIGNED)).total)

        // ⑥ 窗口完整性再自查：不重、不漏、不换序（对每个组合都成立）
        listOf(
            unitAFilter to "employee_name like '%班%' AND unit_id = $campusA",
            keyword("甲班") to "employee_name like '%甲班%'",
            keyword("班", status = EmployeeStatus.ACTIVE) to
                "employee_name like '%班%' AND employee_status = 'ACTIVE'",
        ).forEach { (filter, where) ->
            val windowed = allWindowIds(filter, size = 2)
            assertEquals(windowed.size, windowed.toSet().size, "同一名员工不得出现在两页里（$where）")
            assertEquals(referenceCount(where), windowed.size.toLong(), "窗口长度必须等于该筛选的条数（$where）")
        }
    }

    // ── ⑥ 行级证据：keyword 不改变"集合表只取本页" ───────────────────────────────

    @Test
    fun `行级证据：带 keyword 时三个集合表仍只取本页行数`() {
        // 5 名员工（每人 1 部门 + 1 任教段 + 1 显式角色 ⇒ 每个集合表共 5 行），关键字只命中 3 人、每页 2 行
        listOf("命中甲", "命中乙", "命中丙", "无关一", "无关二").forEach { onboardFullShape(it) }
        val matched = referenceIds("employee_name like '%命中%'")
        assertEquals(3, matched.size, "前置自检：关键字命中 3 人")

        val recorder = sqlRowCounting.recorder
        assertNotNull(recorder, "SqlRowCountPostProcessor 没有包装 dataSource —— 行级证据取不到")
        recorder.clear()

        val page = pageOf(keyword("命中"), page = 1, size = 2)
        assertEquals(3L, page.total, "total 是关键字之后的条数（3），而不是本页行数")
        assertEquals(2, page.items.size, "本页 2 行（关键字 ∧ limit 同时生效）")
        assertEquals(matched.take(2), page.items.map { it.employeeId }, "取到的是命中的前 2 人")

        val statements = recorder.statements
        println("[行级证据] keyword 下的分页语句（表 → 行数）：")
        statements.forEach { println("  ${it.rows} 行  ${it.sql.replace(Regex("\\s+"), " ").take(300)}") }

        val employeeTable = "t_employee_$tenantA"
        val countRows = statements.filter { it.outerTable == employeeTable && it.isCount }
        assertEquals(1, countRows.size, "恰好一条 count（带上关键字条件的 where）")
        assertEquals(1, countRows.single().rows, "count 恒返回一行")
        assertTrue(
            countRows.single().sql.lowercase().contains("like"),
            "count 与列表**共用同一段 where**：count 里也必须带关键字条件（否则 total 与 items 说的不是一回事）：" +
                countRows.single().sql,
        )

        val employeeRows = statements.filter { it.outerTable == employeeTable && !it.isCount }
        assertEquals(2, employeeRows.size, "员工表上恰好两条：先取本页 id、再按 id 取聚合")
        employeeRows.forEach { statement ->
            assertEquals(
                2,
                statement.rows,
                "员工表上的语句取了 ${statement.rows} 行，而不是本页的 2 行：${statement.sql}",
            )
        }

        // 关键：关键字窄化了 where，但**行数仍由 limit 切住**（不是"3 行命中 ⇒ 集合表取 3 行"）
        listOf("t_employee_department", "t_employee_teaching", "t_employee_role").forEach { template ->
            val collection = statements.filter { it.isCollectionOf("${template}_$tenantA") }
            assertEquals(1, collection.size, "$template 的集合查询应当恰好一条（SUBSELECT 批量）")
            assertEquals(
                2,
                collection.single().rows,
                "$template 的子查询取了 ${collection.single().rows} 行，而不是本页的 2 行 —— " +
                    "关键字不该让分页省下的行数回来：${collection.single().sql}",
            )
        }

        // 装配内容照旧（行数被限制住 ≠ 内容缺失）
        assertEquals(listOf(departmentA), page.items[0].departments.map { it.nodeId })
        assertEquals(listOf(clazzA), page.items[0].teachings.map { it.clazzId })
        assertEquals(listOf("coach"), page.items[0].explicitRoleCodes)

        // 第 2 页只剩 1 行：集合表也必须跟着变成 1 行
        recorder.clear()
        assertEquals(1, pageOf(keyword("命中"), page = 2, size = 2).items.size)
        listOf("t_employee_department", "t_employee_teaching", "t_employee_role").forEach { template ->
            val collection = recorder.statements.filter { it.isCollectionOf("${template}_$tenantA") }
            assertEquals(1, collection.single().rows, "$template 在第 2 页应只取 1 行：${collection.single().sql}")
        }
    }

    // ── ⑦ 在任教师筛选（activeTeacherOnly） ────────────────────────────────────

    @Test
    fun `activeTeacherOnly 只命中存在开放任教段的员工，不重复且排除已结束-未任教-已注销`() {
        val openTeacher = onboard("张老师", campusA, departmentA)
        val multiOpenTeacher = onboard("李双班", campusA, departmentA)
        val endedOnlyTeacher = onboard("王历史", campusA, departmentA)
        val noTeachingEmployee = onboard("赵行政", campusA, departmentA)
        val resignedTeacher = onboard("钱离职", campusA, departmentA)
        val otherCampusTeacher = onboard("孙东校", campusB, departmentB)

        val clazzB = TestNodeIds.subNodeId(campusB, 2)
        clazzes.putClazz(clazzB, campusB, name = "二年一班", displayName = "二年级·二年一班", clazzType = ClazzType.PROMOTION)

        TenantContext.runWith(tenantA) {
            // 开放任教段
            employeeCommands.handle(
                AssignTeachingCmd(openTeacher, clazzA, TeachingType.TEACHER, LocalDate.of(2026, 9, 1)),
            )
            // 多段开放任教 + 一段已结束：EXISTS 不得产生重复行
            employeeCommands.handle(
                AssignTeachingCmd(multiOpenTeacher, clazzA, TeachingType.HEAD_TEACHER, LocalDate.of(2026, 8, 1)),
            )
            employeeCommands.handle(
                ReleaseTeachingCmd(multiOpenTeacher, clazzA, TeachingType.HEAD_TEACHER, LocalDate.of(2026, 8, 20)),
            )
            employeeCommands.handle(
                AssignTeachingCmd(multiOpenTeacher, clazzA, TeachingType.TEACHER, LocalDate.of(2026, 9, 1)),
            )
            employeeCommands.handle(
                AssignTeachingCmd(multiOpenTeacher, clazzA, TeachingType.LIFE_TEACHER, LocalDate.of(2026, 9, 1)),
            )
            // 仅已结束历史任教段
            employeeCommands.handle(
                AssignTeachingCmd(endedOnlyTeacher, clazzA, TeachingType.TEACHER, LocalDate.of(2026, 8, 1)),
            )
            employeeCommands.handle(
                ReleaseTeachingCmd(endedOnlyTeacher, clazzA, TeachingType.TEACHER, LocalDate.of(2026, 8, 31)),
            )
            // 曾任教后注销：resign 级联截断开放段
            employeeCommands.handle(
                AssignTeachingCmd(resignedTeacher, clazzA, TeachingType.TEACHER, LocalDate.of(2026, 8, 1)),
            )
            employeeCommands.handle(ResignEmployeeCmd(resignedTeacher, "测试离职"))
            // 东校开放任教
            employeeCommands.handle(
                AssignTeachingCmd(otherCampusTeacher, clazzB, TeachingType.TEACHER, LocalDate.of(2026, 9, 1)),
            )
        }

        // ① 仅 activeTeacherOnly=true：命中 3 人，不重不漏，排除已结束/无任教/已注销
        val activeOnly = EmployeeListFilter(activeTeacherOnly = true)
        val expected = listOf(openTeacher, multiOpenTeacher, otherCampusTeacher).sorted()
        assertEquals(expected, allWindowIds(activeOnly, size = 2), "分页窗口应完整切完且无重复")
        assertEquals(3L, pageOf(activeOnly, size = 2).total, "total 应为筛选后的 3 人")
        assertEquals(2, pageOf(activeOnly, size = 2).totalPages)

        // 验证 endedOnlyTeacher / noTeachingEmployee / resignedTeacher 均未出现
        val activeIds = allWindowIds(activeOnly, size = 20)
        assertTrue(endedOnlyTeacher !in activeIds, "仅有历史已结束任教段的员工不得命中")
        assertTrue(noTeachingEmployee !in activeIds, "无任教段的员工不得命中")
        assertTrue(resignedTeacher !in activeIds, "已注销员工不得命中")

        // ② 缺省与 activeTeacherOnly=false：返回全部 6 人
        assertEquals(6L, pageOf(EmployeeListFilter(activeTeacherOnly = false)).total)

        // ③ 组合 unitId / status / keyword（AND 语义）
        val unitAAndTeacher = EmployeeListFilter(unitId = campusA, activeTeacherOnly = true)
        assertEquals(listOf(openTeacher, multiOpenTeacher).sorted(), allWindowIds(unitAAndTeacher, size = 1))
        assertEquals(2L, pageOf(unitAAndTeacher).total)

        val statusActiveAndTeacher = EmployeeListFilter(status = EmployeeStatus.ACTIVE, activeTeacherOnly = true)
        assertEquals(expected, allWindowIds(statusActiveAndTeacher, size = 2))
        assertEquals(0L, pageOf(EmployeeListFilter(status = EmployeeStatus.RESIGNED, activeTeacherOnly = true)).total)

        val keywordAndTeacher = EmployeeListFilter(
            unitId = campusA,
            status = EmployeeStatus.ACTIVE,
            keyword = EmployeeListKeyword.parse("张"),
            activeTeacherOnly = true,
        )
        assertEquals(listOf(openTeacher), allWindowIds(keywordAndTeacher, size = 10))
        assertEquals(1L, pageOf(keywordAndTeacher).total)

        // ④ HTTP 端点参数接线 + SQL EXISTS 证据（count 与本页 id 两条语句均含 exists）
        val recorder = sqlRowCounting.recorder
        assertNotNull(recorder, "SqlRowCountPostProcessor 没有包装 dataSource")
        recorder.clear()

        TenantContext.runWith(tenantA) {
            mockMvc.get("/api/staffing/employees") {
                param("activeTeacherOnly", "true")
                param("unitId", campusA.toString())
                param("page", "1")
                param("size", "1")
            }.andExpect {
                status { isOk() }
                jsonPath("$.data.total") { value("2") }
                jsonPath("$.data.totalPages") { value(2) }
                jsonPath("$.data.items.length()") { value(1) }
                jsonPath("$.data.items[0].employeeId") { value(openTeacher.toString()) }
            }
        }

        val existsStatements = recorder.statements.filter {
            it.outerTable == "t_employee_$tenantA" && it.sql.lowercase().contains("exists")
        }
        assertEquals(2, existsStatements.size, "count 与本页 id 两条 SQL 必须共用 whereOf 中的 exists 子查询")
        existsStatements.forEach { statement ->
            assertTrue(
                statement.sql.lowercase().contains("t_employee_teaching_$tenantA"),
                "exists 子查询应命中本租户任教分表：${statement.sql}",
            )
            assertTrue(
                statement.sql.lowercase().contains("end_date is null"),
                "exists 子查询应限定开放任教段 end_date is null：${statement.sql}",
            )
        }
    }

    // ── 夹具 ─────────────────────────────────────────────────────────────────────

    /** 建档（可指定单位/部门/手机号/入职时间），返回员工 id。 */
    private fun onboard(
        name: String,
        unitId: Long,
        departmentId: Long,
        phone: String = nextPhone(),
        onboardedAt: String = "2026-09-01T00:00:00Z",
    ): Long = TenantContext.runWith(tenantA) {
        employeeCommands.handle(
            OnboardEmployeeCmd(
                profile = EmployeeProfile(
                    name = name,
                    phone = phone,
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
        TenantContext.runWith(tenantA) { employeeCommands.handle(ResignEmployeeCmd(employeeId, "关键字用例")) }
    }

    /** 关键字筛选（走**与 controller 同一条**解析入口：trim / 空转未传 / 超长拒绝 / 转义）。 */
    private fun keyword(
        raw: String,
        unitId: Long? = null,
        status: EmployeeStatus? = null,
    ): EmployeeListFilter = EmployeeListFilter(
        unitId = unitId,
        status = status,
        keyword = EmployeeListKeyword.parse(raw),
    )

    private fun pageOf(filter: EmployeeListFilter, page: Int = 1, size: Int = 20, sort: List<String> = emptyList()) =
        TenantContext.runWith(tenantA) {
            queries.page(filter, EmployeePageRequest(page = page, size = size, sort = sort))
        }

    /** 关键字命中的员工 id（按默认排序 `id asc`）。 */
    private fun hitIds(
        raw: String,
        unitId: Long? = null,
        status: EmployeeStatus? = null,
    ): List<Long> = pageOf(keyword(raw, unitId, status), size = 200).items.map { it.employeeId }

    /**
     * 按 `size` 连续翻页，把各页 id 拼起来（翻到空页为止；上限 100 页防止写错死循环）。
     *
     * 这**不**依赖任何对照实现：它是"分页窗口必须把筛选后的全集切完"这条性质本身。
     */
    private fun allWindowIds(filter: EmployeeListFilter, size: Int, sort: String? = null): List<Long> {
        val collected = mutableListOf<Long>()
        for (page in 1..100) {
            val ids = pageOf(filter, page = page, size = size, sort = sort?.let { listOf(it) } ?: emptyList())
                .items.map { it.employeeId }
            if (ids.isEmpty()) return collected
            collected += ids
        }
        error("翻页超过 100 页仍未取空——`page`/`offset` 很可能算错了")
    }

    /** 参照实现：**直接用 SQL** 取 id（与 JPQL 的 where/order by 同一份条件）。 */
    private fun referenceIds(where: String = "1 = 1", orderBy: String = "id ASC"): List<Long> =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT id FROM t_employee_$tenantA WHERE opt_deleted = 0 AND ($where) ORDER BY $orderBy",
        ).map { it.toLong() }

    /** 参照实现：直接用 SQL 数条数（用来对 `total`）。条件由用例**显式写出**，不做任何推导。 */
    private fun referenceCount(where: String): Long = MySqlTestSupport.queryStrings(
        dataSource,
        "SELECT count(*) FROM t_employee_$tenantA WHERE opt_deleted = 0 AND ($where)",
    ).single().toLong()

    /** 发一次列表请求（带可选查询参数），返回响应体原文。 */
    private fun body(url: String, vararg params: Pair<String, String>): String = TenantContext.runWith(tenantA) {
        mockMvc.get(url) { params.forEach { (name, value) -> param(name, value) } }
            .andReturn()
            .response
            .contentAsString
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
