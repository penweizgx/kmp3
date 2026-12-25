package com.kmpc.platformtenant.it

import com.kmpc.contracts.event.OnboardingStep
import com.kmpc.contracts.port.OnboardingStepReportingPort
import com.kmpc.contracts.port.TenantCampusCountPort
import com.kmpc.contracts.port.TenantViewPort
import com.kmpc.contracts.vo.TenantStatus
import com.kmpc.platform.domain.InvariantViolationException
import com.kmpc.platform.persistence.tenant.TenantTableRegistry
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platformtenant.application.ActivateTenantCmd
import com.kmpc.platformtenant.application.OnboardingCommandHandler
import com.kmpc.platformtenant.application.ReportOnboardingStepCmd
import com.kmpc.platformtenant.application.StartOnboardingCmd
import com.kmpc.platformtenant.application.StartOnboardingResult
import com.kmpc.platformtenant.application.TenantQueryService
import com.kmpc.platformtenant.domain.model.Tenant
import com.kmpc.platformtenant.domain.port.TenantSchemaPort
import com.kmpc.platformtenant.infrastructure.outbox.PlatformTenantEventTypeRegistrar
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.springframework.beans.factory.annotation.Autowired
import org.junit.jupiter.api.AfterEach
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.transaction.support.TransactionTemplate

/**
 * 入驻闭环的真实 MySQL 集成测试（Phase 0.7.2 的验收证据）。
 *
 * 覆盖的不是"方法能被调用"，而是三条**只有真库才能证伪**的性质：
 * 1. 分表确实按 JPA 元模型推导出的清单被建出来（不是按某份手工清单）；
 * 2. E1/E2/E3 确实进了平台发件箱（通道正确、类型已登记）；
 * 3. 激活前置（R5：步骤未收齐不得激活）在**跨聚合**的编排路径上依然成立。
 *
 * 测试类位于 `com.kmpc.platformtenant.it`（不是四层包内）是刻意的：
 * 组合根的包决定了 Spring Data 的默认扫描范围，把它放在四层包之下会让
 * "测试自己扫到了仓储"掩盖"自动装配是否真的接上了仓储"。
 * 放在独立的包里，被测的就是**生产接线路径**（`AutoConfiguration.imports`）。
 */
@SpringBootTest(classes = [OnboardingIntegrationTest.TestApplication::class])
class OnboardingIntegrationTest {

    /**
     * 测试用组合根。
     *
     * `@EntityScan("com.kmpc")`：本模块的实体 + platform-outbox 的实体（后者证明
     * "发件箱表也在租户模版清单里"，从而会被一起克隆）。
     *
     * **不再有固定的 id 生成器替身**：租户 id 现在由 `p_seq_counter` 发放（号段在
     * `application.properties` 里配置为 7 位保留段 9000001~9099999），
     * 入驻案 id 用自动装配的雪花生成器即可——它不进分表名，不需要确定性。
     */
    @SpringBootApplication
    @EntityScan("com.kmpc")
    class TestApplication {

        /**
         * 分校区数端口替身（生产里由 **org-structure** 供应）。
         *
         * 本模块的测试上下文只有 platform-tenant 自己的表，没有 `t_org_node_<tenantId>` 分表，
         * 因此这里给一个**恒 0** 的替身：它让"清单/详情真的带上了 campusCount"可断言；
         * 真实统计口径（CAMPUS、逻辑删除、缺分表）由 org-structure 的集成测试在真库上覆盖。
         */
        @Bean
        fun itTenantCampusCountPort(): TenantCampusCountPort = object : TenantCampusCountPort {
            override fun campusCountOf(tenantId: Long): Int = 0

            override fun campusCountsOf(tenantIds: Collection<Long>): Map<Long, Int> =
                tenantIds.associateWith { 0 }
        }
    }

    @Autowired
    private lateinit var commandHandler: OnboardingCommandHandler

    @Autowired
    private lateinit var queryService: TenantQueryService

    @Autowired
    private lateinit var tenantViewPort: TenantViewPort

    @Autowired
    private lateinit var tenantSchemaPort: TenantSchemaPort

    @Autowired
    private lateinit var tenantTableRegistry: TenantTableRegistry

    @Autowired
    private lateinit var dataSource: DataSource

    /** 真实实现（不是替身）：本用例要证的正是它的 `REQUIRES_NEW` 事务语义。 */
    @Autowired
    private lateinit var stepReporting: OnboardingStepReportingPort

    @Autowired
    private lateinit var transactionTemplate: TransactionTemplate

    /** 本用例创建过的租户/入驻案，收尾时定向清理（绝不整表 DELETE：库是共享的）。 */
    private val startedTenants = mutableListOf<Long>()
    private val startedCases = mutableListOf<Long>()
    private val createdTables = mutableListOf<String>()

    @AfterEach
    fun cleanup() {
        if (createdTables.isNotEmpty()) {
            MySqlTestSupport.dropTables(dataSource, createdTables)
        }
        if (startedTenants.isNotEmpty()) {
            val placeholders = startedTenants.joinToString(",") { "?" }
            MySqlTestSupport.execute(
                dataSource,
                "DELETE FROM p_tenant WHERE id IN ($placeholders)",
                *startedTenants.toTypedArray(),
            )
            // `p_outbox_event.aggregate_id` 是 VARCHAR 信封字段：**必须按字符串绑定**。
            // 绑 `Long` 会让 MySQL 把整列隐式转成数字再比较，库里只要有一行非数字聚合 id
            // （例如 identity 的模板事件 `tpl.teacher`）就报
            // `Truncated incorrect DOUBLE value`，清理失败、用例连带变红——与本用例毫无关系。
            deleteOutboxByAggregateIds(startedTenants)
        }
        if (startedCases.isNotEmpty()) {
            val placeholders = startedCases.joinToString(",") { "?" }
            MySqlTestSupport.execute(
                dataSource,
                "DELETE FROM p_onboarding_case WHERE id IN ($placeholders)",
                *startedCases.toTypedArray(),
            )
            deleteOutboxByAggregateIds(startedCases)
        }
        MySqlTestSupport.execute(
            dataSource,
            "DELETE FROM p_seq_counter WHERE name = 'platform-tenant:tenant-id-test'",
        )
    }

    /**
     * 按聚合 id 定向清理本用例写进平台发件箱的事件。
     *
     * **按字符串绑定**：`aggregate_id` 是 VARCHAR 信封（事件里一律 `id.toString()`），
     * 绑 `Long` 会触发 MySQL 的隐式数值转换——只要库里存在别的上下文的非数字聚合 id
     * （identity 的模板事件就是 `tpl.teacher`），清理就抛 `Truncated incorrect DOUBLE value`。
     */
    private fun deleteOutboxByAggregateIds(aggregateIds: List<Long>) {
        val placeholders = aggregateIds.joinToString(",") { "?" }
        MySqlTestSupport.execute(
            dataSource,
            "DELETE FROM p_outbox_event WHERE aggregate_id IN ($placeholders)",
            *aggregateIds.map { it.toString() }.toTypedArray(),
        )
    }

    @Test
    fun `受理入驻后分表齐全、租户落库、E1 与本地步 E2 进入平台发件箱`() {
        val result = startOnboarding()

        // ① 分表清单必须等于"元模型推导出的租户表 × 本租户"——不是某份手工清单
        val expectedTables = tenantTableRegistry.tenantLogicalTables()
            .map { "${it}_${result.tenantId}" }
            .sorted()
        assertEquals(expectedTables, result.createdTables.sorted())
        assertTrue(expectedTables.isNotEmpty(), "元模型里应当至少含发件箱的租户表")
        result.createdTables.forEach { table ->
            assertEquals(1L, countInInformationSchema(table), "分表 $table 应当已存在")
        }

        // ② 租户记录：ONBOARDING + 7 位编号
        assertEquals(
            listOf("ONBOARDING"),
            MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT status FROM p_tenant WHERE id = '${result.tenantId}'",
            ),
        )
        // 编号形状的断言随类型归一换了口径：`Long` 下"是 7 位数字"由**范围**表达
        // （MIN_TENANT_ID~MAX_TENANT_ID 就是全部 7 位编号，`1_000_000` 是编号起点之前的空号）。
        // 旧断言里的"长度 7"与"每个字符都是数字"两条在 `Long` 上分别退化成"范围"与恒真
        // （非数字在类型上不可表达），因此合并成下面这一条，强度不降。
        assertTrue(
            result.tenantId in Tenant.MIN_TENANT_ID..Tenant.MAX_TENANT_ID,
            "租户 id 必须是 7 位编号（${Tenant.MIN_TENANT_ID}~${Tenant.MAX_TENANT_ID}），" +
                "实际为「${result.tenantId}」",
        )

        // ③ 平台发件箱：E1（租户）+ E2（本地步 SCHEMA_READY）
        val outboxTypes = MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT event_type FROM p_outbox_event WHERE aggregate_id IN " +
                "('${result.tenantId}', '${result.caseId}') ORDER BY event_type",
        )
        assertTrue(
            PlatformTenantEventTypeRegistrar.NAME_TENANT_REGISTERED in outboxTypes,
            "E1 必须进平台发件箱，实际为 $outboxTypes",
        )
        assertTrue(
            PlatformTenantEventTypeRegistrar.NAME_ONBOARDING_STEP_REPORTED in outboxTypes,
            "本地步回报必须留痕，实际为 $outboxTypes",
        )

        // ④ 模版表必须仍然为空：克隆是复制结构，不是复制数据
        MySqlTestSupport.assertTemplatesEmpty(dataSource, tenantTableRegistry.tenantLogicalTables().toList())
    }

    @Test
    fun `重复建表幂等`() {
        val result = startOnboarding()

        // 入驻可重试、崩溃可重跑，因此建表必须幂等（CREATE TABLE IF NOT EXISTS）
        val again = tenantSchemaPort.createTables(result.tenantId)

        assertEquals(result.createdTables.sorted(), again.sorted())
        assertEquals(
            result.createdTables.sorted(),
            tenantSchemaPort.existingTables(result.tenantId).sorted(),
            "existingTables 应当枚举出刚建好的全部分表",
        )
    }

    @Test
    fun `未收齐步骤不得激活，补齐后激活并可经契约端口读到 ACTIVE`() {
        val result = startOnboarding()

        // 必需步骤 = SCHEMA_READY + IDENTITY_LINK（见测试 application.properties），
        // 此刻只完成了本地步，因此激活必须被拒绝（R5）
        assertFailsWith<InvariantViolationException> {
            commandHandler.activate(ActivateTenantCmd(result.caseId))
        }
        assertEquals(TenantStatus.ONBOARDING, tenantViewPort.statusOf(result.tenantId))

        // 远端订阅方回报（本阶段由测试直接扮演 identity 的订阅方）
        commandHandler.reportStep(
            ReportOnboardingStepCmd(
                caseId = result.caseId,
                step = OnboardingStep.IDENTITY_LINK,
                ok = true,
                message = "管理员链接已建立",
            )
        )

        // **收齐即自动激活**（2026-09-18 入驻闭环）：最后一个必需步骤到达时，租户已经被推进到 ACTIVE，
        // 不需要任何人再点一下激活。上面那次"未收齐不得激活"的断言与这里共同钉住这条闭环。
        assertEquals(
            TenantStatus.ACTIVE,
            tenantViewPort.statusOf(result.tenantId),
            "必需步骤收齐后租户必须自动激活（否则每个租户都要人工点一次，且卡住时没有信号）",
        )

        val view = queryService.tenantView(result.tenantId)
        assertEquals(TenantStatus.ACTIVE, view.status)
        // 详情与清单都要带上"分校区数"：本上下文没有组织分表，替身端口恒给 0
        assertEquals(0, view.campusCount, "未建组织分表时详情里的分校区数按 0 计")
        assertEquals(
            0,
            queryService.tenantList().single { it.tenantId == result.tenantId }.campusCount,
            "清单装配必须逐行带上分校区数（批量端口按租户回填，缺键按 0）",
        )
        assertTrue(queryService.onboardingProgress(result.caseId).ready)

        // E3 进平台发件箱
        assertTrue(
            PlatformTenantEventTypeRegistrar.NAME_TENANT_ACTIVATED in MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT event_type FROM p_outbox_event WHERE aggregate_id = '${result.tenantId}'",
            ),
            "E3 必须进平台发件箱",
        )

        // 激活端点**幂等**：自动激活之后"再调一次"是常态（编排脚本、客户端重试、运维手册），
        // 报错会让调用方以为入驻失败，从而去修一个没坏的东西。
        val first = commandHandler.activate(ActivateTenantCmd(result.caseId))
        val again = commandHandler.activate(ActivateTenantCmd(result.caseId))
        assertEquals(result.tenantId, again.tenantId)
        assertEquals(first.activatedAt, again.activatedAt, "幂等重放必须返回同一个激活时间")

        // 但入驻案结束后**不再接受步骤回报**：案已结束还回报说明编排有 bug（或事件被重放到很久以后），
        // 静默接受会让"租户已激活但步骤表还在变"这种不一致无声发生。
        assertFailsWith<InvariantViolationException> {
            commandHandler.reportStep(
                ReportOnboardingStepCmd(result.caseId, OnboardingStep.RESOURCE_WARMUP, true)
            )
        }
    }

    /**
     * 本用例是 `reportFailure` 的 `REQUIRES_NEW` 的**变异验证**：把传播改成 `REQUIRED`
     * （即"失败回报加入调用方事务"）后它立刻变红——这正是"失败回报若与订阅方同事务，
     * 就会被订阅方的回滚一起带走"的可执行证据。做过一次，结论已确认。
     */
    @Test
    fun `失败回报在调用方事务回滚后仍然可见（失败可见性是入驻闭环的关键）`() {
        val result = startOnboarding()

        // 扮演一个**会失败的订阅方**：在事务里做业务写入 + 回报失败，然后抛异常让整段回滚
        // （这正是发件箱重试时发生的事）。
        assertFailsWith<IllegalStateException> {
            transactionTemplate.executeWithoutResult {
                stepReporting.reportFailure(
                    tenantId = result.tenantId,
                    step = OnboardingStep.IDENTITY_LINK,
                    reason = "总部建不起来：模拟订阅方失败",
                )
                throw IllegalStateException("订阅方失败 ⇒ 整段回滚（发件箱将安排重试）")
            }
        }

        // 关键断言：失败回报**活了下来**。若它加入调用方事务，就会随上面那次回滚一起消失，
        // 于是运维只看到"某步骤一直没回报"、永远看不到原因——这正是 `REQUIRES_NEW` 的全部意义。
        val view = queryService.onboardingProgress(result.caseId)
        assertEquals(
            listOf(OnboardingStep.IDENTITY_LINK),
            view.failedSteps,
            "失败回报必须在调用方回滚后仍然存在（独立事务），否则失败永远不可见",
        )
        assertEquals(
            "总部建不起来：模拟订阅方失败",
            view.reports.single { it.step == OnboardingStep.IDENTITY_LINK }.message,
            "失败原因必须被完整保留（它是运维定位问题的唯一线索）",
        )
        assertEquals(
            TenantStatus.ONBOARDING,
            tenantViewPort.statusOf(result.tenantId),
            "有失败步骤时租户必须停在 ONBOARDING（可见的失败，而不是被跳过的成功）",
        )
    }

    @Test
    fun `没有进行中的入驻案时步骤回报被忽略而不是让订阅方失败`() {
        val result = startOnboarding()
        // 本模块测试配置的必需集合是 SCHEMA_READY + IDENTITY_LINK，补上后者即触发自动激活（案随之结束）
        commandHandler.reportStep(ReportOnboardingStepCmd(result.caseId, OnboardingStep.IDENTITY_LINK, true))

        // 案已结束 ⇒ 没有"进行中的案"：回报必须**静默忽略**。
        // 让一条无害的回报把订阅方的初始化事务打回退避，是拿可用性换一个不存在的错误。
        stepReporting.reportSuccess(result.tenantId, OnboardingStep.RESOURCE_WARMUP, "迟到的回报")
        stepReporting.reportFailure(result.tenantId, OnboardingStep.RESOURCE_WARMUP, "迟到的失败回报")

        assertEquals(
            TenantStatus.ACTIVE,
            tenantViewPort.statusOf(result.tenantId),
            "迟到的回报不得改变已激活租户的状态",
        )
    }

    @Test
    fun `步骤回报失败会留在 ONBOARDING 且进度视图可见失败原因`() {
        val result = startOnboarding()

        commandHandler.reportStep(
            ReportOnboardingStepCmd(
                caseId = result.caseId,
                step = OnboardingStep.IDENTITY_LINK,
                ok = false,
                message = "手机号已被其他机构占用",
            )
        )

        val progress = queryService.onboardingProgress(result.caseId)
        assertEquals(listOf(OnboardingStep.IDENTITY_LINK), progress.failedSteps)
        assertTrue(!progress.ready)
        assertNull(progress.finalizedAt)
        assertEquals(
            "手机号已被其他机构占用",
            progress.reports.single { it.step == OnboardingStep.IDENTITY_LINK }.message,
        )

        // R5：失败不回滚已创建的租户记录，转人工修复
        assertEquals(TenantStatus.ONBOARDING, tenantViewPort.statusOf(result.tenantId))
        assertFailsWith<InvariantViolationException> {
            commandHandler.activate(ActivateTenantCmd(result.caseId))
        }
    }

    @Test
    fun `租户状态端口对不存在的租户返回 null`() {
        assertNull(tenantViewPort.statusOf(999999999L))
    }

    @Test
    fun `租户编号按顺序发放且不重复`() {
        val first = startOnboarding()
        val second = startOnboarding()

        val ids = listOf(first.tenantId, second.tenantId)
        assertEquals(2, ids.toSet().size, "租户编号不得重复：$ids")
        assertEquals(ids.sorted(), ids, "租户编号必须按发放顺序递增")
        // 编号形状同样是**范围**口径（见上面第一条用例的说明）：`Long` 上"7 位数字"
        // 等价于"落在 MIN_TENANT_ID~MAX_TENANT_ID"，长度与"全是数字"两条不再可分别表达。
        ids.forEach {
            assertTrue(
                it in Tenant.MIN_TENANT_ID..Tenant.MAX_TENANT_ID,
                "租户编号必须是 7 位编号（${Tenant.MIN_TENANT_ID}~${Tenant.MAX_TENANT_ID}）：$it",
            )
        }

        // 编号是**顺序**发放的（行锁自增），不是随机/时间戳：相邻两次入驻的编号只差 1
        assertEquals(
            first.tenantId + 1,
            second.tenantId,
            "租户编号必须连续递增（$ids）",
        )
    }

    /** 受理一次入驻并登记清理现场。 */
    private fun startOnboarding(): StartOnboardingResult {
        val result = commandHandler.start(
            StartOnboardingCmd(name = "集成测试机构", creatorAccountId = CREATOR_ACCOUNT_ID)
        )
        startedTenants += result.tenantId
        startedCases += result.caseId
        createdTables += result.createdTables
        return result
    }

    @Test
    fun `元模型推导的租户表清单必须与库中模版表一致且不带租户后缀`() {
        // 先制造一个真实租户 id，让"已知租户 id 集合"非空——否则本条守卫是空跑。
        startOnboarding()

        val tenantIds = MySqlTestSupport.queryStrings(dataSource, "SELECT id FROM p_tenant")
        assertTrue(tenantIds.isNotEmpty(), "库中应至少有一个租户 id，否则比对无意义")

        val logicalTables = tenantTableRegistry.tenantLogicalTables()

        // ① 关闭 Phase 0.3 遗留：逻辑表名不得带**已知租户 id** 后缀。
        //    这比"后缀看起来像数字"的启发式精确：`t_report_2026` 这类合法逻辑表名不受影响，
        //    因为比的是"注册表里真实存在的租户 id"。
        //    误映射物理表名（@Table("t_org_node_9000501")）会让该表被**再追加一次**租户后缀，
        //    得到一张不存在的表并在运行时快速失败；本守卫把这个失败提前到 CI。
        logicalTables.forEach { table ->
            tenantIds.forEach { tenantId ->
                assertTrue(
                    !table.endsWith("_$tenantId"),
                    "逻辑表名「$table」带了租户后缀「_$tenantId」：实体把**物理表名**写进了 @Table 映射",
                )
            }
        }

        // ② 元模型说有的表，库里必须有模版表。`ddl-auto=validate` 只校验实体映射到的表**结构**，
        //    不保证"克隆源存在"——克隆源缺失时 CREATE TABLE ... LIKE 会失败，而那是生产路径。
        val templatesInDb = MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT table_name FROM information_schema.tables " +
                "WHERE table_schema = DATABASE() AND table_name LIKE 't\\_%'",
        ).filterNot { name -> tenantIds.any { name.endsWith("_$it") } }.toSet()

        val missing = logicalTables - templatesInDb
        assertTrue(missing.isEmpty(), "以下租户表在元模型里有实体但库中没有模版表：$missing")
    }

    /** 查 information_schema 判断物理表是否存在（1 = 存在）。 */
    private fun countInInformationSchema(tableName: String): Long =
        MySqlTestSupport.count(
            dataSource,
            "information_schema.tables",
            "table_schema = DATABASE() AND table_name = '$tableName'",
        )

    private companion object {
        /**
         * 创建者账号 id（占位值）。
         *
         * 主键归一为 `Long` 之前这里是 `"admin-it-1"` 这类占位串；类型归一后非数字 id
         * 不可表达，因此换成任意正整数——本用例只经命令处理器受理入驻（不走 identity 的
         * 注册端点），创建者账号只需要满足 `> 0` 的聚合守卫。
         */
        const val CREATOR_ACCOUNT_ID = 9002001L
    }
}
