package com.kmpc.orgstructure.it

import com.jayway.jsonpath.JsonPath
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.event.TenantRegisteredEvt
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.orgstructure.domain.orgnode.OrgNodeNumbering
import com.kmpc.orgstructure.domain.port.OrgNodeRepository
import com.kmpc.orgstructure.infrastructure.event.OrgStructureTenantEventListener
import com.kmpc.orgstructure.infrastructure.outbox.OrgStructureEventTypeRegistrar
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.domain.id.SnowflakeIdGenerator
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import com.kmpc.platform.testing.TestTenants
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * api 层端到端测试：HTTP → 租户上下文 → 命令/查询 → 分表。
 *
 * 这一层要证明的是**接线**，不是业务规则（后者由聚合单测与集成测试覆盖）：
 * 1. `X-Tenant-Id` 请求头把租户上下文建立起来（本模块集成测试显式开启了该过滤器，
 *    生产默认关闭的原因见 [com.kmpc.orgstructure.api.TenantContextFilter] 的 KDoc）；
 * 2. 控制器把请求翻译成正确的命令，并把 `aggregateId`、事件数包进统一返回体
 *    （`{code,data,msg}`）回给调用方——因此断言路径一律是 `$.data.*`；
 * 3. 异常被映射成**正确的错误码与状态码**（400/404/409，而不是 500）——
 *    调用方依赖这个区分来决定"重试"还是"改数据"。映射由 `platform-web` 的全局 advice 做
 *    （本模块已不再持有自己的 advice），因此这里同时钉住"错误体只有一种形状"。
 *
 * ## 2026-09-20：id 全部从字符串改成 `bigint`
 *
 * 节点/班级/校区的 id 在**请求体与路径变量里都是数字**（`{"campusId":900050100002}`），
 * 因此"不存在的 id"也只能用数字表达（非数字会被参数转换拒在协议层）。
 * 唯一的例外是命令回执里的 `aggregateId`：它是发件箱的通用字符串字段，刻意保持 `String`，
 * 所以从响应体里取出来之后要显式 `toLong()` 才能参与数字口径的断言与后续请求。
 */
@SpringBootTest(classes = [OrgStructureApiTest.TestApplication::class])
@AutoConfigureMockMvc
class OrgStructureApiTest {

    /**
     * 测试用组合根。
     *
     * [itIdGenerator] 是本类**必须**提供的替身，理由见该方法的 KDoc 与
     * [测试上下文必须提供确定性 id 替身而不是依赖系统时钟的雪花生成器]。
     *
     * ## 异常 advice 从哪来（这里为什么什么都不用写）
     *
     * 统一返回体改造后，异常 → 响应体（`{code,data,msg}` + 真实状态码）的映射
     * **全项目只有一处**：`platform-web` 的 `ApiExceptionAdvice`。它由
     * `ApiWebAutoConfiguration` 自动装配，而本模块 `implementation` 依赖了 `platform-web`，
     * 因此这个测试上下文（自己的 `@SpringBootApplication`，包 `com.kmpc.orgstructure.it`）
     * 自动带上它——本类里"404 而不是 500""错误体是 `{code,data,msg}`"这些断言测的就是
     * **生产用的那一份映射**，既不需要 `@Import`，也不需要（更不该）在测试里复制一份。
     */
    @SpringBootApplication
    @EntityScan("com.kmpc")
    class TestApplication {

        /**
         * 固定起始号的雪花 id 替身：让本类的 id 与时钟彻底无关。
         *
         * 做法与 `OrgStructureIntegrationTest.TestApplication` 相同（那里解释了
         * `@ConditionalOnMissingBean` 为什么能覆盖自动装配的默认实现）；**起始号刻意错开**
         * （集成测试从 7_000_000_000 起，这里从 8_000_000_000 起）：两个上下文写的是**同一批**
         * 测试租户分表（`t_*_9000501`），起始号相同会让"另一个上下文漏清场的残留行"与本次生成的
         * id 撞在同一个主键上——那是另一种随机红灯，且现象与本次修的缺陷难以区分。
         *
         * 为什么不能吃自动装配的生产默认值（`SnowflakeIdGenerator`）见
         * [测试上下文必须提供确定性 id 替身而不是依赖系统时钟的雪花生成器] 的 KDoc。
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
            private val counter = AtomicLong(8_000_000_000L)
            override fun nextId(): Long = counter.getAndIncrement()
        }
    }

    @Autowired private lateinit var idGenerator: IdGenerator

    @Autowired private lateinit var mockMvc: MockMvc

    @Autowired private lateinit var tenantEventListener: OrgStructureTenantEventListener

    @Autowired private lateinit var nodeRepository: OrgNodeRepository

    @Autowired private lateinit var businessClock: com.kmpc.orgstructure.domain.port.BusinessClock

    @Autowired private lateinit var dataSource: DataSource

    private val tenantId: Long = TestTenants.ORG_A

    /**
     * 另一个租户（隔离用例用）。
     *
     * 号段见 `docs/TESTING.md`：org 的静态测试租户是 `9000501`/`9000502`（`TestTenants.ORG_A`/`ORG_B`），
     * 与其它上下文互不相交——本类只清这两个租户的分表。
     */
    private val tenantB: Long = TestTenants.ORG_B

    /**
     * 总部 id（订阅路径建出来的，REST 用例依赖"总部已存在"这一前提）。
     *
     * 不用 `lateinit`：`lateinit` 不允许修饰原生类型（`Long`）的属性。它在 `@BeforeEach`
     * 里一定被赋值，初值 0 只是"尚未赋值"的占位——`0` 不是任何合法节点 id。
     */
    private var headquartersId: Long = 0L

    /**
     * 创建者账号 id（`TenantRegisteredEvt.creatorAccountId` 现在是 `bigint`）。
     *
     * 本模块**不消费**它（创建者落位由 staffing 的入驻订阅方负责，不在本模块类路径上），
     * 因此只要是一个合法的正整数即可；取雪花量级的字面量以免与任何编号规则混淆。
     */
    private val creatorAccountId: Long = 8_000_000_000_001L

    /**
     * 一个**形状合法但一定不存在**的节点 id（用于"不存在"的分支）。
     *
     * 原来是 `"no-such-node"` 这样的字符串：id 变 `bigint` 后，
     * 路径变量（`@PathVariable nodeId: Long`）与端口签名都只接受数字，
     * 非数字会在**协议层**被拒（参数转换失败），到不了"节点不存在"这条业务分支。
     * 因此"不存在"只能用数字表达：取合法形状、但从未创建过的号（序号 99999 不会被发放）。
     */
    private val missingNodeId: Long = OrgNodeNumbering.unitId(tenantId, OrgNodeNumbering.MAX_SEQUENCE)

    @BeforeEach
    fun prepareSchema() {
        MySqlTestSupport.ensureTenantClones(dataSource, TestTables.ORG_TEMPLATES, TestTables.orgTenantIds())
        MySqlTestSupport.ensureTenantClones(
            dataSource,
            TestTables.OUTBOX_TENANT_TEMPLATES,
            TestTables.orgTenantIds(),
        )
        MySqlTestSupport.deleteAll(dataSource, TestTables.orgAllTables())
        MySqlTestSupport.deleteAll(
            dataSource,
            TestTables.templatesWithClones(TestTables.OUTBOX_TENANT_TEMPLATES, TestTables.orgTenantIds()),
        )
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))

        // 组织编号计数器也要清：否则下一次运行的校区 id 从上次的号继续涨，id 不可复现
        MySqlTestSupport.deleteOrgSequences(dataSource, TestTables.orgTenantIds())
        // 走生产订阅路径建总部（REST 用例依赖"总部已存在"这一前提：建校区要求组织树已初始化）
        tenantEventListener.on(
            TenantRegisteredEvt(
                tenantId = tenantId,
                name = "接口测试机构",
                creatorAccountId = creatorAccountId,
                registeredAt = Instant.parse("2026-03-01T00:00:00Z"),
            ),
        )
        headquartersId =
            TenantContext.runWith(tenantId) { requireNotNull(nodeRepository.findHeadquarters()).nodeId }
    }

    @AfterEach
    fun assertTemplatesEmpty() {
        TenantContext.clear()
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TestTables.ORG_TEMPLATES)
    }

    @Test
    fun `校区与节点的完整 HTTP 链路`() {
        // ① 建校区：返回 200 + 统一返回体（code=0，载荷里是 aggregateId + 已记录事件数）
        val campusId = mockMvc.post("/api/org/nodes/campuses") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"HTTP 总校","stage":"KINDERGARTEN"}"""
        }.andExpect {
            // 这些端点返回的是**命令受理回执**（aggregateId + 已记录事件数），不是资源表示，
            // 因此统一 200 而不是 201：创建成功与否由回执内容表达，调用方不需要区分两种 2xx。
            status { isOk() }
            jsonPath("$.code") { value(0) }
            jsonPath("$.msg") { value("ok") }
            jsonPath("$.data.aggregateId") { exists() }
            jsonPath("$.data.recordedEvents") { value(1) }
        }.andReturn().response.contentAsString.let { body ->
            // 回执的 aggregateId 是字符串（见类 KDoc），节点/班级 id 是 bigint，转回数字口径
            Regex("\"aggregateId\":\"([^\"]+)\"").find(body)!!.groupValues[1].toLong()
        }

        // ② 查节点：名称与全路径（全路径由祖先链在内存里拼出来，不落库）
        mockMvc.get("/api/org/nodes/$campusId") {
            header("X-Tenant-Id", tenantId)
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.name") { value("HTTP 总校") }
            jsonPath("$.data.type") { value("CAMPUS") }
        }

        mockMvc.get("/api/org/nodes/$campusId/path") {
            header("X-Tenant-Id", tenantId)
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.fullPath") { value("HTTP 总校") }
        }

        // ③ 建部门（挂在校区下）
        val deptId = mockMvc.post("/api/org/nodes/departments") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"语文组","parentId":$campusId}"""
        }.andExpect {
            status { isOk() }
        }.andReturn().response.contentAsString.let { body ->
            // 回执的 aggregateId 是字符串（见类 KDoc），节点/班级 id 是 bigint，转回数字口径
            Regex("\"aggregateId\":\"([^\"]+)\"").find(body)!!.groupValues[1].toLong()
        }

        // ④ 改名：E3 落库
        mockMvc.post("/api/org/nodes/$deptId/update") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"语文教研组"}"""
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.aggregateId") { value(deptId.toString()) }
            jsonPath("$.data.recordedEvents") { value(1) }
        }

        // 数据必须落在本租户分表里（而不是模版表——模版表另由 @AfterEach 断言为空）
        assertEquals(3L, MySqlTestSupport.count(dataSource, "t_org_node_$tenantId"))
    }

    @Test
    fun `日历 HTTP 链路：导入模板、校区覆盖、冲突 400、撤销`() {
        val campusId = mockMvc.post("/api/org/nodes/campuses") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"日历总校","stage":"KINDERGARTEN"}"""
        }.andReturn().response.contentAsString.let { body ->
            // 回执的 aggregateId 是字符串（见类 KDoc），节点/班级 id 是 bigint，转回数字口径
            Regex("\"aggregateId\":\"([^\"]+)\"").find(body)!!.groupValues[1].toLong()
        }

        // 导入全局模板
        mockMvc.post("/api/org/calendar/global/2026") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"days":[{"date":"2026-05-01","type":"HOLIDAY","remark":"劳动节"}]}"""
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.recordedEvents") { value(1) }
        }

        // 单日类型：全局模板生效（5 月 1 日不是需考勤日）
        mockMvc.get("/api/org/calendar/campuses/$campusId/days/2026-05-01") {
            header("X-Tenant-Id", tenantId)
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.type") { value("HOLIDAY") }
            jsonPath("$.data.attendanceDay") { value(false) }
        }

        // 校区覆盖
        mockMvc.post("/api/org/calendar/campuses/$campusId/overrides") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"fromDate":"2026-05-01","toDate":"2026-05-02","type":"CAMPUS_WORKDAY","remark":"补课"}"""
        }.andExpect {
            status { isOk() }
        }

        mockMvc.get("/api/org/calendar/campuses/$campusId/days/2026-05-01") {
            header("X-Tenant-Id", tenantId)
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.type") { value("CAMPUS_WORKDAY") }
            jsonPath("$.data.attendanceDay") { value(true) }
        }

        // 同一区间再覆盖 → 400 + 错误码 20003 + 冲突日期（调用方据此改范围，而不是盲目重试）。
        // 冲突日期走 `data.conflicts` 而不是 msg：它是结构化明细，客户端不该解析人读的文案。
        mockMvc.post("/api/org/calendar/campuses/$campusId/overrides") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"fromDate":"2026-05-01","toDate":"2026-05-03","type":"CAMPUS_HOLIDAY"}"""
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.CALENDAR_OVERRIDE_CONFLICT.code) }
            jsonPath("$.data.conflicts[0]") { value("2026-05-01") }
        }

        // 撤销后回落到全局模板
        mockMvc.post("/api/org/calendar/campuses/$campusId/overrides/restore?date=2026-05-01") {
            header("X-Tenant-Id", tenantId)
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.recordedEvents") { value(1) }
        }

        mockMvc.get("/api/org/calendar/campuses/$campusId/days/2026-05-01") {
            header("X-Tenant-Id", tenantId)
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.type") { value("HOLIDAY") }
        }

        // 需考勤日查询（attendance 直接消费的形态）
        mockMvc.get("/api/org/calendar/campuses/$campusId/months/2026-05/attendance-days") {
            header("X-Tenant-Id", tenantId)
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.days") { isArray() }
            jsonPath("$.data.maxWorkingDate") { exists() }
            jsonPath("$.data.month") { value("2026-05") }
        }
    }

    @Test
    fun `不存在的节点返回 404 而不是 500`() {
        // "不存在"的 id 现在是**数字**（形状合法但从未创建）：id 变 `bigint` 后，
        // `no-such-node` 这样的非数字路径段会在**参数转换**阶段被拒（协议层的 400），
        // 到不了"节点不存在"这条业务分支——那条分支由下面这两条断言守着。
        mockMvc.get("/api/org/nodes/$missingNodeId") {
            header("X-Tenant-Id", tenantId)
        }.andExpect {
            status { isBadRequest() }
            // 状态码回答"协议上怎么归类"，code 回答"业务上出了什么事"：两者都要对
            jsonPath("$.code") { value(ErrorCode.ORG_NODE_NOT_FOUND.code) }
            jsonPath("$.msg") { value("组织节点不存在：$missingNodeId") }
            // 失败响应没有业务载荷：data 是 null（而不是缺字段，也不是一个假的空对象）
            jsonPath("$.data") { value(nullValue()) }
        }

        // 层级非法（部门不能挂在部门下）→ **400**（`INVARIANT_VIOLATED` 90008），而不是 500：
        // 这是"请求内容不合法"，重试没有意义
        val deptId = mockMvc.post("/api/org/nodes/departments") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"处室","parentId":$headquartersId}"""
        }.andReturn().response.contentAsString.let { body ->
            // 回执的 aggregateId 是字符串（见类 KDoc），节点/班级 id 是 bigint，转回数字口径
            Regex("\"aggregateId\":\"([^\"]+)\"").find(body)!!.groupValues[1].toLong()
        }

        mockMvc.post("/api/org/nodes/departments") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"下属科室","parentId":$deptId}"""
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.INVARIANT_VIOLATED.code) }
        }
    }

    /**
     * 回归守卫：API 层测试上下文必须提供确定性 id 替身（保证断言可预测，避免同 JVM 多上下文撞号）。
     * 历史雪花位布局缺陷背景见 `docs/backend/design-notes/org-structure.md#orgstructureapitestkt确定性-id-替身回归用例`。
     */
    @Test
    fun `测试上下文必须提供确定性 id 替身而不是依赖系统时钟的雪花生成器`() {
        assertFalse(
            idGenerator is SnowflakeIdGenerator,
            "api 层测试不得使用生产的雪花生成器：它的 id 由系统时钟推导（断言写不出稳定期望值），" +
                "且同 JVM 多上下文共用默认节点号时会撞号。" +
                "请像 OrgStructureIntegrationTest 一样提供固定起始号的 IdGenerator 替身。",
        )
    }

    @Test
    fun `学期的 v3 HTTP 链路`() {
        // 先建一个真实校区：学期可挂在该校区下（T3 的 campusId）。
        val campusId = mockMvc.post("/api/org/nodes/campuses") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"v3 HTTP 校区","stage":"KINDERGARTEN"}"""
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.aggregateId") { exists() }
        }.andReturn().response.contentAsString.let { body ->
            Regex("\"aggregateId\":\"([^\"]+)\"").find(body)!!.groupValues[1].toLong()
        }

        val fromDate = businessClock.today()
        val toDate = fromDate.plusMonths(4)

        // ① 定义学期：学校时间的权威事实，后续查询能用年份/日期精确定位。
        // 固定 commandId 连续提交两次，钉住真实 HTTP + MySQL 幂等链路。
        val defineTermCommandId = UUID.randomUUID().toString()
        val defineTermBody = """
                {
                  "commandId":"$defineTermCommandId",
                  "campusId":$campusId,
                  "year":${fromDate.year},
                  "termType":"PROMOTION",
                  "name":"${fromDate.year} 春季学期",
                  "fromDate":"$fromDate",
                  "toDate":"$toDate",
                  "schemeVersion":1
                }
            """.trimIndent()
        val firstTermDefineBody = mockMvc.post("/api/org/academic-terms") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = defineTermBody
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.version") { value("0") }
            jsonPath("$.data.eventTypes[0]") { value("AcademicTermDefinedEvt") }
        }.andReturn().response.contentAsString
        val termId = Regex("\"aggregateId\":\"([^\"]+)\"")
            .find(firstTermDefineBody)!!.groupValues[1].toLong()

        mockMvc.post("/api/org/academic-terms") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = defineTermBody
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.version") { value("0") }
            jsonPath("$.data.eventTypes[0]") { value("AcademicTermDefinedEvt") }
        }.andReturn().response.contentAsString.let { body ->
            val repeatedAggregateId = Regex("\"aggregateId\":\"([^\"]+)\"")
                .find(body)!!.groupValues[1]
            assertEquals(termId.toString(), repeatedAggregateId)
        }

        mockMvc.get("/api/org/academic-terms/$termId") {
            header("X-Tenant-Id", tenantId)
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.name") { value("${fromDate.year} 春季学期") }
            jsonPath("$.data.scope") { value("CAMPUS") }
            // 升级型必有 year 与系统排定的 ordinalInYear（本组只有它 ⇒ 1）。
            jsonPath("$.data.year") { value(fromDate.year) }
            jsonPath("$.data.ordinalInYear") { value(1) }
            // C12 软提示：可用集合里只有一个学年 ⇒ 没有相邻学年可比 ⇒ 不提示。
            jsonPath("$.data.yearWarning") { value(false) }
            // C11 推定值：排除自己后集合为空 ⇒ 退回 fromDate 的日历年。
            jsonPath("$.data.suggestedYear") { value(fromDate.year) }
            // C15：详情才下发引用信息，且计数为 0（本用例只建了学期，没有 v4 班级）。
            jsonPath("$.data.referencedByClazz") { value(false) }
            jsonPath("$.data.referencedByClazzCount") { value(0) }
        }

        // ①-1 学期列表分页与筛选：R5/R10 覆盖统一分页形状、学期类型、时间状态和排序。
        mockMvc.get("/api/org/academic-terms") {
            header("X-Tenant-Id", tenantId)
            param("campusId", campusId.toString())
            param("termType", "PROMOTION")
            param("timeStatus", "ACTIVE")
            param("keyword", "春季学期")
            param("page", "1")
            param("size", "20")
            param("sort", "year,asc")
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.items.length()") { value(1) }
            jsonPath("$.data.items[0].termId") { value(termId) }
            jsonPath("$.data.items[0].timeStatus") { value("ACTIVE") }
            jsonPath("$.data.items[0].ordinalInYear") { value(1) }
            jsonPath("$.data.page") { value(1) }
            jsonPath("$.data.size") { value(20) }
            jsonPath("$.data.total") { value(1) }
        }
    }

    @Test
    fun `缺少租户头时快速失败且不写任何数据`() {
        // 没有 X-Tenant-Id → 不建立租户上下文 → 触碰租户表时快速失败。
        // 关键是**不能**退化成"读全部租户"或"写模版表"：模版表由 @AfterEach 断言为空，
        // 因此任何漏路由的写入都会在这条用例里暴露。
        val before = MySqlTestSupport.count(dataSource, "t_org_node_$tenantId")

        // 对外形状：400 + `TENANT_CONTEXT_MISSING`（90007）。
        //
        // 这条断言在统一返回体改造后**变强了**：改造前 `TenantContextMissingException` 由
        // platform-persistence 抛出，本模块的 advice 刻意不碰它（api 层依赖 infrastructure 会破坏
        // 六边形分层，ADR-0006），于是 MockMvc 直接把异常抛出来——"没有静默降级"只能靠
        // "抛了异常"来证明，调用方看到的则是一个 Spring 默认形状的 500。
        // 现在映射在 `platform-web` 的全局 advice（它本来就有权依赖 platform-persistence），
        // 因此这条路径终于有了明确的协议答案：客户端动作也清楚——补 `X-Tenant-Id` 请求头。
        mockMvc.post("/api/org/nodes/campuses") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"无租户校区"}"""
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.TENANT_CONTEXT_MISSING.code) }
        }

        assertEquals(before, MySqlTestSupport.count(dataSource, "t_org_node_$tenantId"))
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TestTables.ORG_TEMPLATES)
    }

    // ── 校区学段（P2-4）：T12 建校区带学段 / T5 校区列表 / T13 改学段 ──────────────

    /**
     * T12 + T5 的主链路：建校区必须带学段（否则 `20010`），列表把这一个字段原样回显。
     *
     * 这条用例同时钉住两件**容易在实现里漏掉**的事：
     * 1. **存量校区**（本列引入之前建的行）必须仍然出现在列表里、`stage` 为 `null`，
     *    而不是被过滤掉、也不是被填成一个哨兵学段——它们承载着历史班级，
     *    从下拉里消失等于"这些校区的数据看不见了"；
     * 2. 列表**只**返回校区：总部不是校区，不该出现在给前端下拉用的数据源里。
     */
    @Test
    fun `T12 建校区必须带学段，T5 列出校区学段（含存量空学段）`() {
        val before = MySqlTestSupport.count(dataSource, "t_org_node_$tenantId")

        // ① 缺 `stage`：400 + 20010（专属码，前端据此把错误定位到表单的"学段"项）
        mockMvc.post("/api/org/nodes/campuses") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"没学段的校区"}"""
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.CAMPUS_STAGE_REQUIRED.code) }
        }

        // ② 学段取值非法：**90001 + `data.fieldErrors.stage`**（与"没给"的 20010 分开——
        //    非法枚举值属于参数校验家族；大小写/空白由领域 `SchoolStage.of` 宽容解析，
        //    所以这里用的是真正不存在的取值，而不是格式差异）
        mockMvc.post("/api/org/nodes/campuses") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"学段非法的校区","stage":"UNIVERSITY"}"""
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            jsonPath("$.data.fieldErrors.stage") { exists() }
        }

        assertEquals(before, MySqlTestSupport.count(dataSource, "t_org_node_$tenantId"), "被拒的建校区不得写库")

        // ③ 合法：首尾空白也要收下（入参来自 HTTP 表单，不该因为多打一个空格让用户重填）
        val primary = createCampus("城北小学", " primary ")
        val junior = createCampus("城东初中", "JUNIOR")
        assertEquals(
            "PRIMARY",
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT COALESCE(JSON_UNQUOTE(JSON_EXTRACT(config_json, '$.stage')), '<none>') " +
                    "FROM t_org_node_$tenantId WHERE id = $primary",
            ).single(),
            "解析结果必须以枚举名落进 config_json.stage（不是用户提交的原始字符串）",
        )

        // ④ 把其中一个校区的配置清空：模拟"配置列引入之前建的行"（存量数据 => config_json 为空）
        MySqlTestSupport.execute(
            dataSource,
            "UPDATE t_org_node_$tenantId SET config_json = NULL WHERE id = $junior",
        )

        val campuses = campusList()
        assertEquals(
            listOf("城北小学", "城东初中"),
            campuses.map { it["name"] },
            "列表只含校区（总部不在其中），按 id 升序",
        )
        assertEquals(SchoolStage.PRIMARY.name, campuses[0]["stage"])
        assertNull(campuses[1]["stage"], "存量校区的学段必须原样是 null，不能用哨兵值填充")
        assertEquals("城北小学", campuses[0]["fullPath"], "校区是顶层单位：全路径就是自己")

        // ⑤ 学段过滤：只看某一个学段时，存量（null）校区不该混进来
        assertEquals(
            listOf("城北小学"),
            campusList(stage = "PRIMARY").map { it["name"] },
        )
        // ⑥ 关键字过滤（前端搜索框）
        assertEquals(
            listOf("城东初中"),
            campusList(keyword = "城东").map { it["name"] },
        )
        // ⑥-1 通配符必须按**字面**匹配（`escape '!'` 存在的全部理由）。
        //      这两条只有走真 SQL 才测得到：
        //      - `_` 转义失效时它变成"任意单字符"，`a_b` 就会匹配到 `axb`（搜索框里的假命中）；
        //      - `%` 转义失效时它变成"全部"，搜 `%` 会返回整张列表。
        createCampus("a_b 校区", "PRIMARY")
        createCampus("axb 校区", "PRIMARY")
        assertEquals(
            listOf("a_b 校区"),
            campusList(keyword = "a_b").map { it["name"] },
            "`_` 必须按字面匹配：否则 `a_b` 会假命中 `axb`",
        )
        assertTrue(campusList(keyword = "%").isEmpty(), "`%` 必须按字面匹配，而不是通配符")
        // ⑦ 非法 `stage` 参数：这是参数层错误（90001），不是"查不到所以空列表"
        mockMvc.get("/api/org/campuses") {
            header("X-Tenant-Id", tenantId)
            param("stage", "UNIVERSITY")
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
        }
    }

    /**
     * T13 成功路径：改学段 → 写回、发事件、读侧立刻反映。
     *
     * 同时钉住"空变更"：提交同一学段仍返回 200，但 `recordedEvents` 为 0
     * （与改名同一口径，见 `OrgNodeCommandHandler.handle(ReviseCampusStageCmd)` 的 KDoc）。
     */
    @Test
    fun `T13 改学段：列表立刻反映新学段并落 CampusStageRevisedEvt`() {
        val campusId = createCampus("待改学段校区", "JUNIOR")

        mockMvc.post("/api/org/campuses/$campusId/stage/revise") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"stage":"SENIOR","reason":"建校区时选错了"}"""
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.aggregateId") { value(campusId.toString()) }
            jsonPath("$.data.recordedEvents") { value(1) }
        }

        // ① 真的落库（不是只在内存里改了聚合）
        assertEquals(
            "SENIOR",
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT COALESCE(JSON_UNQUOTE(JSON_EXTRACT(config_json, '$.stage')), '<none>') " +
                    "FROM t_org_node_$tenantId WHERE id = $campusId",
            ).single(),
        )
        // ② 事件类型已登记且落进本租户发件箱（未登记的类型会在写侧快速失败）
        assertTrue(
            outboxEventTypes().contains(OrgStructureEventTypeRegistrar.NAME_CAMPUS_STAGE_REVISED),
            "T13 必须发 CampusStageRevisedEvt：${outboxEventTypes()}",
        )
        // ③ 负载带"改前 / 改后"两个学段：下游（班级年级域重算）只靠这个事件就知道变了什么
        val payload = MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT payload FROM t_outbox_event_$tenantId WHERE event_type = " +
                "'${OrgStructureEventTypeRegistrar.NAME_CAMPUS_STAGE_REVISED}'",
        ).single()
        assertTrue(
            payload.contains("JUNIOR") && payload.contains("SENIOR"),
            "事件负载必须同时带改前与改后学段：$payload",
        )

        // ④ 读侧立刻反映（前端改完就刷新下拉与年级域）
        assertEquals("SENIOR", campusList().single()["stage"])

        // ⑤ 提交同一学段：合法但无变化 → 200 + recordedEvents 0（不空发事件）
        mockMvc.post("/api/org/campuses/$campusId/stage/revise") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"stage":"SENIOR"}"""
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.recordedEvents") { value(0) }
        }
    }

    /**
     * T13 的三条守卫与"节点不存在"，以及**学段冻结**的真实判据（`t_clazz` 里有行）。
     *
     * 冻结那一条不用班级接口造数据：班级写接口正在被 v4 单层模型替换，
     * 而这条守卫只关心"表里有行"这一个事实——因此直接插一行，
     * 列清单从 `information_schema` 现场探测（见 [insertAnyClazzRow]）。
     */
    @Test
    fun `T13 三条守卫：非校区 20010、已有班级 90001、学段非法 90001、节点不存在 20001`() {
        val campusId = createCampus("有班级的校区", "PRIMARY")

        // ① 节点不存在 → 20001（"你要改的东西不在"，与"参数不合法"区分开）
        mockMvc.post("/api/org/campuses/$missingNodeId/stage/revise") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"stage":"SENIOR"}"""
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.ORG_NODE_NOT_FOUND.code) }
        }

        // ② 目标是总部（存在但不是校区）→ **20010**：契约把它与"缺 stage"归为同一件事
        //    （"这个操作需要校区语境"），见 docs/API.md 端点表 7a 行与 §3.3；
        //    而**取值非法**走 90001（见 ③）——两个码的分工不要弄反。
        mockMvc.post("/api/org/campuses/$headquartersId/stage/revise") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"stage":"SENIOR"}"""
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.CAMPUS_STAGE_REQUIRED.code) }
        }

        // ③-a **没给** `stage`（缺字段 / 空串）→ 20010（与建校区同一个码，前端两处的表单校验可以共用）
        listOf("""{}""", """{"stage":""}""").forEach { body ->
            mockMvc.post("/api/org/campuses/$campusId/stage/revise") {
                header("X-Tenant-Id", tenantId)
                contentType = MediaType.APPLICATION_JSON
                content = body
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.CAMPUS_STAGE_REQUIRED.code) }
            }
        }

        // ③-b **给了但非法** → 90001 + `data.fieldErrors.stage`：非法枚举值属于参数校验家族，
        //     形状与 `platform-web` 的字段级校验失败一致（前端可把两类 400 并排显示）。
        mockMvc.post("/api/org/campuses/$campusId/stage/revise") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"stage":"UNIVERSITY"}"""
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            jsonPath("$.data.fieldErrors.stage") { exists() }
        }

        // ④ 校区已有班级 → 90001 冻结（README §4.1 / D12：换学段等于重解释这些班级的年级）
        insertAnyClazzRow(campusId)
        mockMvc.post("/api/org/campuses/$campusId/stage/revise") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"stage":"SENIOR"}"""
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            jsonPath("$.msg") { value(containsString("学段已冻结")) }
        }
        // 被拒绝的变更不得改状态
        assertEquals(
            "PRIMARY",
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT COALESCE(JSON_UNQUOTE(JSON_EXTRACT(config_json, '$.stage')), '<none>') " +
                    "FROM t_org_node_$tenantId WHERE id = $campusId",
            ).single(),
        )
    }

    // ── 校区扩展配置（T14 描述符 / T15 回读 / T16 偏量修改） ─────────────────────

    /**
     * T14：配置键描述符**不读库**、**有序**，`stage` 是唯一的必填保留键。
     *
     * 前端靠这份描述符动态渲染配置表单，因此 `reserved` 与 `required` 两个布尔必须真实下发：
     * 少了 `reserved`，前端会把 `stage` 渲染成一个可编辑字段，用户一改就撞 T16 的 `90001`——
     * 这正是"保留键"要在描述符里对前端可见的理由。
     */
    @Test
    fun `T14 配置描述符：stage 是唯一必填保留键且候选与领域枚举同源`() {
        val body = mockMvc.get("/api/org/campus-config/keys") {
            header("X-Tenant-Id", tenantId)
        }.andExpect {
            status { isOk() }
        }.andReturn().response.contentAsString

        val keys = JsonPath.read<List<Map<String, Any?>>>(body, "$.data")
        val byKey = keys.associateBy { it["key"] }

        val stage = byKey.getValue("stage")
        assertEquals("SELECT", stage["type"])
        assertEquals(true, stage["reserved"], "stage 必须标记为保留键：T16 不得改它")
        assertEquals(true, stage["required"], "stage 是校区唯一必填的配置项")
        @Suppress("UNCHECKED_CAST")
        val options = stage["options"] as List<Map<String, Any?>>
        assertEquals(
            SchoolStage.entries.map { it.name },
            options.map { it["value"] },
            "候选值必须与领域枚举同源，不能各写一份",
        )

        val capacity = byKey.getValue("capacity")
        assertEquals("INT", capacity["type"])
        assertEquals(false, capacity["required"])
        assertEquals(0, (capacity["min"] as Number).toInt())
        assertEquals(100_000, (capacity["max"] as Number).toInt())

        assertEquals(
            listOf("stage"),
            keys.filter { it["required"] == true }.map { it["key"] },
            "当前只有 stage 是必填项",
        )
    }

    /**
     * T15：配置回读是**稀疏**形状，含保留键 `stage`；未设置的键**缺席**（不是 null 占位）。
     *
     * 同时钉住两条分支：目标不是校区 → `20010`（"这个节点没有校区语境"，与"缺 stage"同一件事），
     * 目标不存在 → `20001`。
     */
    @Test
    fun `T15 配置回读：稀疏形状含 stage，非校区 20010，不存在 20001`() {
        val campusId = createCampus("配置回读校区", "PRIMARY")

        val body = mockMvc.get("/api/org/campuses/$campusId/config") {
            header("X-Tenant-Id", tenantId)
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.campusId") { value(campusId) }
            jsonPath("$.data.values.stage") { value("PRIMARY") }
        }.andReturn().response.contentAsString

        val values = JsonPath.read<Map<String, Any?>>(body, "$.data.values")
        assertEquals(
            setOf("stage"),
            values.keys,
            "未配置的可选键必须缺席（稀疏形状），不能补 null 占位",
        )

        // 目标不是校区（总部）→ 20010：与"缺 stage"归为同一件事（缺校区语境）
        mockMvc.get("/api/org/campuses/$headquartersId/config") {
            header("X-Tenant-Id", tenantId)
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.CAMPUS_STAGE_REQUIRED.code) }
        }

        // 不存在 → 20001（业务"不存在"是 400，不是 404）
        mockMvc.get("/api/org/campuses/$missingNodeId/config") {
            header("X-Tenant-Id", tenantId)
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.ORG_NODE_NOT_FOUND.code) }
        }
    }

    /**
     * T16：偏量修改配置——落库进 `config_json`、发 `CampusConfigRevisedEvt`、读侧立刻反映；
     * `null` 清空、无变化不记事件；`stage` 与非法值被守卫拦住。
     *
     * `stage` 那条守卫是本用例最重要的断言：它是"通用配置接口不能绕过 T13 冻结守卫"的唯一防线。
     * 旧列 `school_stage` 必须保持 NULL——应用只写 `config_json`（存储口径见 `docs/API.md` §3.3）。
     */
    @Test
    fun `T16 偏量修改配置：落库发事件，stage 被拒，非法值 90001，清空与空变更`() {
        val campusId = createCampus("配置修改校区", "PRIMARY")

        // ① 成功：偏量设置两个可选键 → 200 + recordedEvents 1
        mockMvc.post("/api/org/campuses/$campusId/config/revise") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"values":{"capacity":120,"contactName":"王老师"},"reason":"补充办学信息"}"""
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.aggregateId") { value(campusId.toString()) }
            jsonPath("$.data.recordedEvents") { value(1) }
        }

        // ② 落库：写进 config_json；保留列 school_stage 不再被写入（存储口径的硬断言）
        assertEquals(
            "120",
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT JSON_UNQUOTE(JSON_EXTRACT(config_json, '$.capacity')) " +
                    "FROM t_org_node_$tenantId WHERE id = $campusId",
            ).single(),
            "capacity 必须以 JSON 数值落进 config_json",
        )
        assertEquals(
            "<none>",
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT COALESCE(school_stage, '<none>') FROM t_org_node_$tenantId WHERE id = $campusId",
            ).single(),
            "应用只写 config_json：保留列 school_stage 不得再被写入",
        )

        // ③ 发事件：CampusConfigRevisedEvt 已登记并落进本租户发件箱（未登记的类型写侧会快速失败）
        assertTrue(
            outboxEventTypes().contains(OrgStructureEventTypeRegistrar.NAME_CAMPUS_CONFIG_REVISED),
            "T16 必须发 CampusConfigRevisedEvt：${outboxEventTypes()}",
        )

        // ④ 读侧立刻反映：含保留键 stage 与两个新键
        val readBack = JsonPath.read<Map<String, Any?>>(
            mockMvc.get("/api/org/campuses/$campusId/config") {
                header("X-Tenant-Id", tenantId)
            }.andExpect { status { isOk() } }.andReturn().response.contentAsString,
            "$.data.values",
        )
        assertEquals("PRIMARY", readBack["stage"])
        assertEquals(120, (readBack["capacity"] as Number).toInt())
        assertEquals("王老师", readBack["contactName"])

        // ⑤ 提交保留键 stage：拒绝（否则会绕过 T13 的"有班级即冻结"守卫）
        mockMvc.post("/api/org/campuses/$campusId/config/revise") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"values":{"stage":"SENIOR"}}"""
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            jsonPath("$.data.fieldErrors.stage") { exists() }
        }

        // ⑥ 非法值：未知键 / 越界 / 非整数 / 类型不匹配 / 超长——全部 90001 + 字段级明细
        val tooLongLogo = "联".repeat(501)
        listOf(
            """{"values":{"ghost":"x"}}""" to "ghost",
            """{"values":{"capacity":-1}}""" to "capacity",
            """{"values":{"capacity":100001}}""" to "capacity",
            """{"values":{"capacity":3.5}}""" to "capacity",
            """{"values":{"capacity":"120"}}""" to "capacity",
            """{"values":{"logoUrl":"$tooLongLogo"}}""" to "logoUrl",
        ).forEach { (requestBody, field) ->
            mockMvc.post("/api/org/campuses/$campusId/config/revise") {
                header("X-Tenant-Id", tenantId)
                contentType = MediaType.APPLICATION_JSON
                content = requestBody
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
                jsonPath("$.data.fieldErrors.$field") { exists() }
            }
        }

        // ⑦ 非校区 → 20010；不存在 → 20001
        mockMvc.post("/api/org/campuses/$headquartersId/config/revise") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"values":{"capacity":1}}"""
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.CAMPUS_STAGE_REQUIRED.code) }
        }
        mockMvc.post("/api/org/campuses/$missingNodeId/config/revise") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"values":{"capacity":1}}"""
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.ORG_NODE_NOT_FOUND.code) }
        }

        // ⑧ null = 清空可选键（不是"无变化"）：发事件，读侧该键缺席，未出现的键保持原值
        mockMvc.post("/api/org/campuses/$campusId/config/revise") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"values":{"capacity":null}}"""
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.recordedEvents") { value(1) }
        }
        val afterClear = JsonPath.read<Map<String, Any?>>(
            mockMvc.get("/api/org/campuses/$campusId/config") {
                header("X-Tenant-Id", tenantId)
            }.andExpect { status { isOk() } }.andReturn().response.contentAsString,
            "$.data.values",
        )
        assertFalse(afterClear.containsKey("capacity"), "清空后该键必须从稀疏映射里消失")
        assertEquals("王老师", afterClear["contactName"], "偏量语义：未出现的键保持原值")

        // ⑨ 空变更：再次提交 null（已是空）→ 200 但 recordedEvents 0
        mockMvc.post("/api/org/campuses/$campusId/config/revise") {
            header("X-Tenant-Id", tenantId)
            contentType = MediaType.APPLICATION_JSON
            content = """{"values":{"capacity":null}}"""
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.recordedEvents") { value(0) }
        }
    }

    // ── T17 组织节点枚举（`GET /api/org/nodes`，2026-10-04 S-a） ───────────────
    //
    // 这一族用例钉的是"前端组织选择器能不能拿到数据"，也就是 `docs/API.md` §六 那条缺口的闭环：
    // ①不传 parentId 列顶层单位（**总部 + 校区**，含总部——T5 只列校区，故此前选不了总部）；
    // ②传 parentId 列该单位下的**部门**（此前连仓储层都没有按 parentId 的查询）；
    // ③不存在的 parentId → 20001（与 UC-Q1 同码同形状）；④非法 type → 90001 + fieldErrors.type；
    // ⑤租户隔离；⑥软删节点不出现；⑦nodeTypeName 与 fullPath 正确（枚举名 + 中文名成对下发）。
    //
    // **2026-10-04 修正**：①②里"不传 parentId"被硬编码成"只取顶层单位"（两个维度是无条件 AND），
    // 于是 `?type=DEPARTMENT` 在有部门的租户上恒返回 `[]`——静默错误的答案。修正后 `type` 在
    // 缺省 `parentId` 时是**整租户**过滤；三种组合各自的语义由本节末尾那批用例（"参数语义修正"）
    // 逐条钉住，上面的 ①~⑦ 全部保持原样（回归）。
    //
    // 数据用保留号段（`TestTenants.ORG_A` = 9000501 / `ORG_B` = 9000502，见 docs/TESTING.md），
    // 真实 MySQL，不引入 H2。

    @Test
    fun `T17 不传 parentId 列出顶层单位：总部与校区都在，含中文名与全路径`() {
        // 建两个校区：顶层单位从此是"1 总部 + 2 校区"（组织树没有单一根节点，parent_id IS NULL 即顶层）
        val kindergarten = createCampus("城北幼儿园", "KINDERGARTEN")
        val primary = createCampus("城东小学", "PRIMARY")

        val rows = nodeList()

        // 三条都在，且**总部在内**——这正是本片要解决的第一个问题（T5 只列校区 ⇒ 选不了总部）
        assertEquals(3, rows.size, "顶层单位应当是 1 总部 + 2 校区：$rows")
        // 排序确定性：按 nodeId 升序（id 编码了单位序号 ⇒ 总部 00001 自然排在全部校区之前）
        assertEquals(
            listOf(headquartersId.toString(), kindergarten.toString(), primary.toString()),
            rows.map { it["nodeId"] },
            "必须按 nodeId 升序；总部（单位序号 00001）排在全部校区之前",
        )

        // 总部：中文名 + 顶层（parentId = null）+ 全路径就是自己的名字
        assertEquals("HQ", rows[0]["nodeType"])
        assertEquals("总部", rows[0]["nodeTypeName"], "枚举名与中文名必须成对下发（前端不写第二份映射）")
        assertEquals("接口测试机构", rows[0]["name"])
        assertNull(rows[0]["parentId"], "顶层单位的 parentId 必须是 null")
        assertEquals("接口测试机构", rows[0]["fullPath"], "顶层单位的全路径就是它自己的名字")

        // 校区：同样的三件事，只是类型不同
        assertEquals("CAMPUS", rows[1]["nodeType"])
        assertEquals("校区", rows[1]["nodeTypeName"])
        assertEquals(kindergarten.toString(), rows[1]["nodeId"])
        assertNull(rows[1]["parentId"])
        assertEquals("城北幼儿园", rows[1]["fullPath"])
    }

    @Test
    fun `T17 传 parentId 列出该单位下的部门，路径为 单位名 斜杠 部门名`() {
        val campusId = createCampus("城北幼儿园", "KINDERGARTEN")
        val chinese = createDepartment("语文组", campusId)
        val math = createDepartment("数学组", campusId)
        val hqDept = createDepartment("总务处", headquartersId)

        // ① 校区下的部门：两条，按 nodeId 升序；路径带上父单位名（选择器要的层级感）
        val campusDepartments = nodeList(parentId = campusId.toString())
        assertEquals(listOf(chinese.toString(), math.toString()), campusDepartments.map { it["nodeId"] })
        assertEquals("DEPARTMENT", campusDepartments[0]["nodeType"])
        assertEquals("部门", campusDepartments[0]["nodeTypeName"])
        assertEquals("语文组", campusDepartments[0]["name"])
        assertEquals(
            campusId.toString(),
            campusDepartments[0]["parentId"],
            "部门的 parentId 是它的父单位 id（**不是** null——null 是顶层单位的标志）",
        )
        assertEquals(
            "城北幼儿园/语文组",
            campusDepartments[0]["fullPath"],
            "路径分隔符是 /（与 /{nodeId}/path、员工视图 unitPath 同一口径）",
        )

        // ② 总部下的部门：只返回总部那一条（过滤是按 parentId，不是把全租户的部门都倒出来）
        val hqDepartments = nodeList(parentId = headquartersId.toString())
        assertEquals(listOf(hqDept.toString()), hqDepartments.map { it["nodeId"] })
        assertEquals("接口测试机构/总务处", hqDepartments[0]["fullPath"])

        // ③ 部门不可再分层（OrgNode.validateHierarchy）⇒ 以部门为 parentId 合法但恒返回空数组
        assertEquals(
            emptyList<Any>(),
            nodeList(parentId = chinese.toString()),
            "部门是叶子：以它为 parentId 合法，但一定没有子节点（空数组，不是错误）",
        )
    }

    @Test
    fun `T17 parentId 指向不存在或从未发放的节点都报 20001，非数字参数报 90001`() {
        val campusId = createCampus("城北幼儿园", "KINDERGARTEN")

        // ① 形状合法（12 位单位 id）但从未发放的号（单位序号 99999 不会被发放）
        nodeListRequest(parentId = missingNodeId.toString()).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.ORG_NODE_NOT_FOUND.code) }
            jsonPath("$.msg") { value("组织节点不存在：$missingNodeId") }
        }

        // ② 形状合法的**下级 id**（部门/班级）但不存在：与"节点不存在"同一处理
        nodeListRequest(parentId = OrgNodeNumbering.subUnitId(campusId, 88).toString()).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.ORG_NODE_NOT_FOUND.code) }
        }

        // ③ 非数字（含空串）在协议层被拒 ⇒ 90001；与 T7 的 campusId= 同口径。
        //    "选中的单位被删了"（20001）与"参数写错了"（90001）对前端的动作不同，必须分得开。
        nodeListRequest(parentId = "not-a-node-id").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
        }
    }

    @Test
    fun `T17 非法 type 取值 90001 且带 fieldErrors 点名字段，CLAZZ 也被拒`() {
        createCampus("城北幼儿园", "KINDERGARTEN")
        createCampus("城东小学", "PRIMARY")

        // ① 枚举里没有的取值
        nodeListRequest(type = "TEACHER").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            jsonPath("$.data.fieldErrors.type") { exists() }
        }

        // ② CLAZZ **是** OrgNodeType 的合法枚举值，但班级不在 t_org_node 表里（清单是 T7）。
        //    接受它并返回 [] 会被读成"这个租户没有班级"——静默省略造成的错误结论，因此显式拒绝。
        nodeListRequest(type = "CLAZZ").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            jsonPath("$.msg") { value(containsString("HQ / CAMPUS / DEPARTMENT")) }
        }

        // ③ 解析口径：大小写不敏感、忽略首尾空白；空白串视为**不过滤**（前端清空选择框常传空串）
        assertEquals(2, nodeList(type = "campus").size, "小写取值应当被接受（口径同 SchoolStage.of）")
        assertEquals(2, nodeList(type = "  CAMPUS  ").size, "首尾空白应当被忽略")
        assertEquals(3, nodeList(type = "").size, "空串 = 不过滤（顶层单位 1 总部 + 2 校区），不是非法取值")
    }

    @Test
    fun `T17 租户隔离：A 看不到 B 的节点，跨租户 parentId 报 20001`() {
        // B 租户走生产订阅路径建总部（与 @BeforeEach 里 A 的做法相同），再建一个校区
        tenantEventListener.on(
            TenantRegisteredEvt(
                tenantId = tenantB,
                name = "B 机构",
                creatorAccountId = creatorAccountId,
                registeredAt = Instant.parse("2026-03-01T00:00:00Z"),
            ),
        )
        val campusA = createCampus("A 校区", "KINDERGARTEN")
        val campusB = createCampus("B 校区", "PRIMARY", tenant = tenantB)

        // ① 各自只看得到自己分表里的顶层单位
        assertEquals(
            listOf(headquartersId.toString(), campusA.toString()),
            nodeList().map { it["nodeId"] },
            "A 的列表里不得出现 B 的节点",
        )
        assertEquals(
            listOf(OrgNodeNumbering.headquartersId(tenantB).toString(), campusB.toString()),
            nodeList(tenant = tenantB).map { it["nodeId"] },
            "B 的列表里不得出现 A 的节点",
        )

        // ② 跨租户的 parentId：表级隔离下它不在本租户分表里 ⇒ 与"不存在"同一处理（20001）。
        //    刻意不区分"不存在"与"属于别的租户"：区分会把本端点变成探测别租户 id 的接口。
        nodeListRequest(parentId = campusB.toString()).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.ORG_NODE_NOT_FOUND.code) }
        }

        // ③ 物理证据：两边各自落在自己的分表里（不是"接口写着隔离、数据其实在一起"）
        assertEquals(2L, MySqlTestSupport.count(dataSource, "t_org_node_$tenantId"), "A 分表应当是 1 总部 + 1 校区")
        assertEquals(
            2L,
            MySqlTestSupport.count(dataSource, "t_org_node_$tenantB"),
            "B 分表应当是 1 总部 + 1 校区（A 的数据不得漏过去）",
        )
    }

    @Test
    fun `T17 软删节点不出现：列表里没有它，拿它当 parentId 报 20001`() {
        val campusId = createCampus("城北幼儿园", "KINDERGARTEN")
        val kept = createDepartment("语文组", campusId)
        val removed = createDepartment("已撤销的组", campusId)

        // 软删只走 SQL：当前没有删除节点的生产入口（`docs/API.md` §六），
        // 但 opt_deleted 的过滤必须已经在读侧生效（ADR-0005：这条过滤是"为将来准备的"，
        // 因此由真库用例钉住"过滤真的生效"而不是"配置写了"）。标记值是**该行自己的 id**。
        MySqlTestSupport.execute(
            dataSource,
            "UPDATE t_org_node_$tenantId SET opt_deleted = id WHERE id = $removed",
        )

        // ① 它不出现在列表里（@SQLRestriction("opt_deleted = 0") 对 JPQL 统一过滤）
        assertEquals(
            listOf(kept.toString()),
            nodeList(parentId = campusId.toString()).map { it["nodeId"] },
            "被软删的节点不得出现在列表里",
        )
        // ② 顶层单位同理
        MySqlTestSupport.execute(
            dataSource,
            "UPDATE t_org_node_$tenantId SET opt_deleted = id WHERE id = $campusId",
        )
        assertEquals(
            listOf(headquartersId.toString()),
            nodeList().map { it["nodeId"] },
            "被软删的校区不得出现在顶层单位里",
        )
        // ③ 指向被软删的父节点 ⇒ "不存在"（20001），而不是"这个单位下没有部门"（空数组）
        nodeListRequest(parentId = campusId.toString()).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.ORG_NODE_NOT_FOUND.code) }
        }
    }

    @Test
    fun `T17 nodeTypeName 与 fullPath 三种类型都正确，type 过滤与排序确定`() {
        val kindergarten = createCampus("城北幼儿园", "KINDERGARTEN")
        val primary = createCampus("城东小学", "PRIMARY")
        val department = createDepartment("教务部", kindergarten)

        // ① 三种类型的"枚举名 + 中文名"成对正确（中文名取自 OrgNodeType.displayName，唯一定义点）
        val triples = listOf(
            nodeList(type = "HQ").single(),
            nodeList(type = "CAMPUS").first { it["nodeId"] == kindergarten.toString() },
            nodeList(parentId = kindergarten.toString()).single(),
        )
        assertEquals(listOf("HQ", "CAMPUS", "DEPARTMENT"), triples.map { it["nodeType"] })
        assertEquals(listOf("总部", "校区", "部门"), triples.map { it["nodeTypeName"] })

        // ② fullPath：顶层 = 自身名字；部门 = 父单位名 + "/" + 自己
        assertEquals(
            listOf("接口测试机构", "城北幼儿园", "城北幼儿园/教务部"),
            triples.map { it["fullPath"] },
        )

        // ③ type 过滤是"只少不多"：不传 = 全部顶层单位；type=CAMPUS = 排掉总部（校区下拉仍建议用 T5，它带 stage）
        assertEquals(3, nodeList().size)
        assertEquals(
            listOf(kindergarten.toString(), primary.toString()),
            nodeList(type = "CAMPUS").map { it["nodeId"] },
            "type=CAMPUS 必须排掉总部，但保留全部校区",
        )

        // ④ 排序确定：无论建校顺序如何，返回顺序恒定按 nodeId 升序
        val firstCall = nodeList().map { it["nodeId"] }
        val secondCall = nodeList().map { it["nodeId"] }
        assertEquals(firstCall, secondCall, "同一份数据两次调用必须给出同一个顺序")
        assertEquals(
            firstCall.sortedBy { it.toString().toLong() },
            firstCall,
            "顺序就是 nodeId 升序（不用 name：中文排序受 collation 影响，改一次名还会重排）",
        )
        // ⑤ 零匹配 = 空数组（不是 null、也不是错误）：这里是"总部下没有部门"
        assertEquals(emptyList<Any>(), nodeList(parentId = headquartersId.toString()))
        assertEquals(emptyList<Any>(), nodeList(parentId = kindergarten.toString(), type = "CAMPUS"))
        // ⑥ 部门确实在（证明上面两条空数组是"真的没有"，不是接口没实现）
        assertEquals(listOf(department.toString()), nodeList(parentId = kindergarten.toString()).map { it["nodeId"] })
    }

    // ── T17 参数语义修正（2026-10-04：`type` 在缺省 `parentId` 时是**整租户**过滤）──────
    //
    // 上面那批用例钉的是"端点能不能用"；这一批钉的是**三个参数组合各自的语义**——
    // 原实现把两个维度写成了无条件 AND（先 `node.parentId == parentId`，再按 `type`），
    // 于是"没给 parentId"被硬编码成"顶层单位"，`?type=DEPARTMENT` 恒返回 `[]`（见下面第一例的注释）。

    @Test
    fun `T17 不传 parentId 只给 type 时按整租户过滤：跨单位的部门全部返回且 parentId 与 fullPath 逐条正确`() {
        // 数据：总部 + 两个校区，部门**分散在三个不同的父单位**下（其中校区下有两个）
        val kindergarten = createCampus("城北幼儿园", "KINDERGARTEN")
        val primary = createCampus("城东小学", "PRIMARY")
        val kindergartenChinese = createDepartment("语文组", kindergarten)
        val kindergartenMath = createDepartment("数学组", kindergarten)
        val primaryDean = createDepartment("教务处", primary)
        val hqGeneral = createDepartment("总务处", headquartersId)

        // 另一个租户也有部门：证明"整租户"是"本租户"，不是"全库"
        tenantEventListener.on(
            TenantRegisteredEvt(
                tenantId = tenantB,
                name = "B 机构",
                creatorAccountId = creatorAccountId,
                registeredAt = Instant.parse("2026-03-01T00:00:00Z"),
            ),
        )
        val bDepartment = createDepartment(
            "B 的部门",
            OrgNodeNumbering.headquartersId(tenantB),
            tenant = tenantB,
        )

        val rows = nodeList(type = "DEPARTMENT")

        // ① 四个部门全部返回。
        //    **修正前这里是 `[]`**：实现先过滤 `node.parentId == null`（缺省 parentId 被当成"顶层单位"）
        //    再按 type 过滤，而部门都不是顶层单位 ⇒ 交集恒为空。
        //    调用方（前端部门多选）拿到的是一个**静默错误的答案**："这个租户没有部门"。
        assertEquals(
            listOf(hqGeneral, kindergartenChinese, kindergartenMath, primaryDean).map { it.toString() },
            rows.map { it["nodeId"] },
            "type=DEPARTMENT 且不给 parentId ⇒ 整租户的全部部门，仍按 nodeId 升序",
        )
        // ② 逐条断言 parentId：它是**真正的父单位**（跨三个父单位），不是 null
        assertEquals(
            listOf(
                headquartersId.toString(),
                kindergarten.toString(),
                kindergarten.toString(),
                primary.toString(),
            ),
            rows.map { it["parentId"] },
            "每行的 parentId 是它自己的父单位；null 只属于顶层单位",
        )
        // ③ 逐条断言 fullPath：按类型整租户过滤时仍要拼出父链（复用同一次查询结果集里的上溯，
        //    不是为了这条新路径重写一套）；父单位是校区与总部两种，路径前缀各自正确
        assertEquals(
            listOf(
                "接口测试机构/总务处",
                "城北幼儿园/语文组",
                "城北幼儿园/数学组",
                "城东小学/教务处",
            ),
            rows.map { it["fullPath"] },
            "整租户按类型过滤时 fullPath 必须仍等于 父单位名 + / + 自己",
        )
        // ④ 类型与中文名成对（前端不写第二份映射）
        assertEquals(List(4) { "DEPARTMENT" }, rows.map { it["nodeType"] })
        assertEquals(List(4) { "部门" }, rows.map { it["nodeTypeName"] })

        // ⑤ 隔离：A 的整租户列表里不得出现 B 的部门；B 自己查只看到自己的那一行
        assertFalse(rows.any { it["nodeId"] == bDepartment.toString() }, "A 的列表里不得出现 B 的部门")
        assertEquals(
            listOf(bDepartment.toString()),
            nodeList(type = "DEPARTMENT", tenant = tenantB).map { it["nodeId"] },
            "B 的整租户部门列表里只有 B 自己的部门",
        )
    }

    @Test
    fun `T17 三种参数组合的语义表：都不给列顶层、只给 parentId 列子节点、两个都给取交集`() {
        val kindergarten = createCampus("城北幼儿园", "KINDERGARTEN")
        val primary = createCampus("城东小学", "PRIMARY")
        val kindergartenDean = createDepartment("教务部", kindergarten)
        val primaryDean = createDepartment("教务处", primary)
        val hqGeneral = createDepartment("总务处", headquartersId)

        // ① 两者都不给 ⇒ 顶层单位（总部 + 全部校区）；部门不在其中（**回归：行为不变**）
        assertEquals(
            listOf(headquartersId, kindergarten, primary).map { it.toString() },
            nodeList().map { it["nodeId"] },
            "都不给 = 顶层单位（parent_id IS NULL）；部门可见性不受本次修正影响",
        )
        // 顶层单位上的 type 过滤仍只在顶层范围内（HQ / CAMPUS 本来就都是顶层单位 ⇒ 结果不变）
        assertEquals(listOf(headquartersId.toString()), nodeList(type = "HQ").map { it["nodeId"] })
        assertEquals(
            listOf(kindergarten, primary).map { it.toString() },
            nodeList(type = "CAMPUS").map { it["nodeId"] },
        )

        // ② 只给 parentId ⇒ 它的直接子节点，不跨单位（**回归：行为不变**）
        assertEquals(
            listOf(kindergartenDean.toString()),
            nodeList(parentId = kindergarten.toString()).map { it["nodeId"] },
        )
        assertEquals(
            listOf(primaryDean.toString()),
            nodeList(parentId = primary.toString()).map { it["nodeId"] },
            "只给 parentId 时不得把别的单位的部门也倒出来",
        )

        // ③ 两个都给 ⇒ **交集**："该单位下" ∧ "类型命中"（**回归：行为不变**）
        assertEquals(
            listOf(kindergartenDean.toString()),
            nodeList(parentId = kindergarten.toString(), type = "DEPARTMENT").map { it["nodeId"] },
        )
        assertEquals(
            emptyList<Any>(),
            nodeList(parentId = kindergarten.toString(), type = "CAMPUS"),
            "校区不可能是校区的子节点 ⇒ 交集为空数组（不是错误）",
        )

        // ④ 与 ②③ 对照：缺省 parentId 时 type 是**整租户**过滤 ⇒ 部门数严格多于任一单位下的部门数
        assertEquals(
            listOf(hqGeneral, kindergartenDean, primaryDean).map { it.toString() },
            nodeList(type = "DEPARTMENT").map { it["nodeId"] },
            "整租户口径把三个父单位下的部门一次给全（这是本次修正的核心行为）",
        )
        // ⑤ 三种组合的"行数关系"作为语义摘要：单位内 ⊆ 整租户
        assertTrue(
            nodeList(parentId = kindergarten.toString(), type = "DEPARTMENT").size <
                nodeList(type = "DEPARTMENT").size,
            "同一 type 下：某单位内的部门数必须少于整租户的部门数（否则两种口径被写成了一种）",
        )
    }

    @Test
    fun `T17 父单位被软删的部门在整租户按类型过滤时仍返回，fullPath 回落为 null`() {
        val campusId = createCampus("城北幼儿园", "KINDERGARTEN")
        val orphan = createDepartment("语文组", campusId)

        // 软删父单位（当前没有删除节点的生产入口，只走 SQL —— 同本节既有的软删用例）
        MySqlTestSupport.execute(
            dataSource,
            "UPDATE t_org_node_$tenantId SET opt_deleted = id WHERE id = $campusId",
        )

        // ① 部门行**自己没被删** ⇒ 它仍是本租户的一个部门，整租户口径下必须出现。
        //    另一种做法是把它一起藏掉，但那会让真实存在的部门在选择器里凭空消失；
        //    这里选"返回 + 路径回落"，口径同 fullPath 的断链约定（读接口不把数据损坏变成异常）。
        val rows = nodeList(type = "DEPARTMENT")
        assertEquals(listOf(orphan.toString()), rows.map { it["nodeId"] })
        assertEquals(
            campusId.toString(),
            rows[0]["parentId"],
            "parentId 仍如实指向那个（已被软删的）父单位 id",
        )
        assertNull(
            rows[0]["fullPath"],
            "祖先链断在软删的父单位 ⇒ 全路径没有诚实答案：返回 null 由前端回落到 name",
        )

        // ② 以那个已软删的校区为 parentId 仍是 20001（**回归：行为不变**）
        nodeListRequest(parentId = campusId.toString()).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value(ErrorCode.ORG_NODE_NOT_FOUND.code) }
        }
    }

    // ── 本节的测试辅助 ────────────────────────────────────────────────────────

    /** T12 建校区（成功路径）：返回新校区的 id。 */
    private fun createCampus(name: String, stage: String, tenant: Long = tenantId): Long {
        val body = mockMvc.post("/api/org/nodes/campuses") {
            header("X-Tenant-Id", tenant)
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"$name","stage":"$stage"}"""
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.aggregateId") { exists() }
        }.andReturn().response.contentAsString
        return Regex("\"aggregateId\":\"([^\"]+)\"").find(body)!!.groupValues[1].toLong()
    }

    /** UC-02 建部门（成功路径）：返回新部门的 id。T17 的"列子节点"用例拿它造数据。 */
    private fun createDepartment(name: String, parentId: Long, tenant: Long = tenantId): Long {
        val body = mockMvc.post("/api/org/nodes/departments") {
            header("X-Tenant-Id", tenant)
            contentType = MediaType.APPLICATION_JSON
            content = """{"name":"$name","parentId":$parentId}"""
        }.andExpect {
            status { isOk() }
            jsonPath("$.data.aggregateId") { exists() }
        }.andReturn().response.contentAsString
        return Regex("\"aggregateId\":\"([^\"]+)\"").find(body)!!.groupValues[1].toLong()
    }

    /**
     * 原样发起 T17 请求（**不断言状态码**）：错误分支的用例要自己断言 400 与 `code`。
     *
     * 参数都是 `String?`（不是 `Long?`）：本片要测的分支包含"传了非数字/空串"，
     * 用 `Long?` 会让这类用例根本写不出来（类型系统在编译期就挡住了）。
     *
     * 返回 `ResultActionsDsl`（**不是** `ResultActions`）：`mockMvc.get(...)` 的 Kotlin DSL 返回前者，
     * 只有它带着 `andExpect { status { … } }` 这套 lambda 接收者；写成 `ResultActions` 会静默退化成
     * "lambda 转 `ResultMatcher`"，于是 `status`/`jsonPath` 全部变成 Unresolved reference。
     */
    private fun nodeListRequest(
        parentId: String? = null,
        type: String? = null,
        tenant: Long = tenantId,
    ): ResultActionsDsl =
        mockMvc.get("/api/org/nodes") {
            header("X-Tenant-Id", tenant)
            parentId?.let { param("parentId", it) }
            type?.let { param("type", it) }
        }

    /**
     * 调 T17 取组织节点列表（断言 200 后返回 `data` 数组）。
     *
     * 与 [campusList] 同一做法：用 `JsonPath` 拿整个数组再逐字段断言，
     * 免得一条断言被拆成五六行魔数下标。
     */
    private fun nodeList(
        parentId: String? = null,
        type: String? = null,
        tenant: Long = tenantId,
    ): List<Map<String, Any?>> {
        val body = nodeListRequest(parentId, type, tenant)
            .andExpect { status { isOk() } }
            .andReturn().response.contentAsString
        return JsonPath.read(body, "$.data")
    }

    /**
     * 调 T5 取校区列表，返回 `data` 数组。
     *
     * 用 `JsonPath`（就是 `jsonPath(...)` 断言背后的那个库，已在测试类路径上）而不是逐条
     * `jsonPath("$.data[i].字段")`：本节要按顺序比对**多个**字段，下标写法会把一条断言拆成
     * 五六行魔数下标，改一次列表顺序就要全改。
     */
    private fun campusList(keyword: String? = null, stage: String? = null): List<Map<String, Any?>> {
        val body = mockMvc.get("/api/org/campuses") {
            header("X-Tenant-Id", tenantId)
            keyword?.let { param("keyword", it) }
            stage?.let { param("stage", it) }
        }.andExpect {
            status { isOk() }
        }.andReturn().response.contentAsString
        return JsonPath.read(body, "$.data")
    }

    /** 本租户发件箱里出现过的事件类型。 */
    private fun outboxEventTypes(): List<String> =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT DISTINCT event_type FROM t_outbox_event_$tenantId",
        )

    /**
     * 直接往 `t_clazz_<租户>` 插一行（T13「该校区已有班级」守卫的输入）。
     *
     * 列清单**从 `information_schema` 现场探测**：班级表当前是 v2、即将切成 v4 单层模型，
     * 两套 DDL 的必填列不同（v2 要 `clazz_name`/`from_date`/`head_teacher_id`，
     * v4 要 `clazz_type`/`name`/`start_term_id`/`status`）。写死任一版都会在模型切换当天
     * 变成一条"守卫坏了"的假失败，而这条守卫与"班级长什么样"无关，只要表里有行。
     */
    private fun insertAnyClazzRow(campusId: Long) {
        val table = "t_clazz_$tenantId"
        val required = MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT CONCAT(column_name, '|', data_type) FROM information_schema.columns " +
                "WHERE table_schema = DATABASE() AND table_name = '$table' " +
                "AND is_nullable = 'NO' AND column_default IS NULL " +
                "AND extra NOT LIKE '%auto_increment%'",
        ).map { it.split("|") }

        val columns = mutableListOf<String>()
        val values = mutableListOf<String>()
        required.forEach { (column, type) ->
            columns += column
            values += when (column) {
                "id" -> OrgNodeNumbering.subUnitId(campusId, 99).toString()
                "campus_id" -> campusId.toString()
                "opt_created_at", "opt_modified_at" -> System.currentTimeMillis().toString()
                // v2 与 v4 各写一套"看起来像真数据"的值，让这行在人工排查时也读得懂
                "clazz_name", "name" -> "'学段冻结守卫班级'"
                "clazz_type" -> "'PROMOTION'"
                "status" -> "'ACTIVE'"
                else -> when (type) {
                    "bigint", "int", "smallint", "tinyint" -> "1"
                    "date" -> "'2026-03-01'"
                    "datetime", "timestamp" -> "'2026-03-01 00:00:00'"
                    else -> "'学段冻结守卫'"
                }
            }
        }
        MySqlTestSupport.execute(
            dataSource,
            "INSERT INTO $table (${columns.joinToString(", ")}) VALUES (${values.joinToString(", ")})",
        )
    }
}
