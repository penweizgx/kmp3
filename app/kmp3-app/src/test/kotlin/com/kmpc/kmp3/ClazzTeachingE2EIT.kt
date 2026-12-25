package com.kmpc.kmp3

import com.kmpc.contracts.event.TenantRegisteredEvt
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.contracts.vo.TeachingType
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
import com.kmpc.staffing.application.TeachingClazzInvalidException
import com.kmpc.staffing.application.command.AssignTeachingCmd
import com.kmpc.staffing.application.command.EmployeeCommandHandler
import com.kmpc.staffing.application.command.OnboardEmployeeCmd
import com.kmpc.staffing.application.command.ReleaseTeachingCmd
import com.kmpc.staffing.application.query.ClazzTeachingQueryService
import com.kmpc.staffing.domain.employee.EmployeeProfile
import jakarta.persistence.EntityManager
import jakarta.persistence.EntityManagerFactory
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 班级任教名单（`UC-Q5` / F4-A）的端到端 SQL 条数护栏（真实组合根、无替身，租户号 `9199999`）。
 * 实测恒 5 条 SQL（含 `ClazzQueryPort` 4 条 + 本读侧 [PAIR_TEACHING_QUERY_COUNT] 1 条），
 * 逐条拆解与设计稿差异说明见 `docs/backend/design-notes/platform-and-app.md` §4.3。
 */
@SpringBootTest(
    properties = [
        // SQL 统计只在本类打开（探针不该改掉其它测试类的运行条件）
        "spring.jpa.properties.hibernate.generate_statistics=true",
        // ⚠️ 必须关掉发件箱投递：`Statistics` 是整个 EntityManagerFactory 共享的计数器，
        // 后台投递线程（200ms 轮询）的语句会随机落进计数窗口，让同一条用例跑出不同的数字。
        // 本用例测的是读侧取数，不依赖投递。
        "kmpc.outbox.dispatch.enabled=false",
    ],
)
class ClazzTeachingE2EIT {

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var entityManagerFactory: EntityManagerFactory

    @Autowired private lateinit var entityManager: EntityManager

    @Autowired private lateinit var clazzTeachingQueries: ClazzTeachingQueryService

    @Autowired private lateinit var employeeCommands: EmployeeCommandHandler

    @Autowired private lateinit var clazzCommands: ClazzCommandHandler

    @Autowired private lateinit var orgNodeCommands: OrgNodeCommandHandler

    @Autowired private lateinit var orgTenantListener: OrgStructureTenantEventListener

    @Autowired private lateinit var academicTerms: AcademicTermRepository

    /** 只用于"写学期"这类需要事务的准备工作；被测调用一律在事务外（见 `seedOrgTree`）。 */
    @Autowired private lateinit var transactionTemplate: TransactionTemplate

    /** app 端到端 IT 号段的上界（见类 KDoc 的"数据与清场"）。 */
    private val tenantId: Long = 9_199_999L

    /** 学期与班级用固定 id（本租户是临时租户，不必担心与别的用例撞）。 */
    private val termId: Long = 8_199_999_000_001L

    /** 本用例唯一的校区（`seedOrgTree` 里建，建档时挂在它下面）。 */
    private var campusId: Long = 0L

    private val september1: LocalDate = LocalDate.of(2026, 9, 1)

    private var phoneSequence = 600

    @BeforeEach
    fun prepareSchema() {
        MySqlTestSupport.ensureTenantClones(dataSource, templateNames(), listOf(tenantId))
        MySqlTestSupport.deleteAll(dataSource, templateNames().map { "${it}_$tenantId" })
        MySqlTestSupport.deleteStaffingLinks(dataSource, listOf(tenantId))
        MySqlTestSupport.deleteStaffingSequences(dataSource, listOf(tenantId))
        MySqlTestSupport.deleteOrgSequences(dataSource, listOf(tenantId))
        phoneSequence = 600
    }

    @AfterEach
    fun cleanUp() {
        TenantContext.clear()

        // 投递器的"租户通道提示"必须先删：它是平台表，分表被 DROP 之后仍指向本租户，
        // 后台调度会去读一张不存在的 `t_outbox_event_9199999` 并刷 ERROR
        // （`EndToEndSmokeIT` / `EmployeeListQueryCountE2EIT` 都有同一笔记录）。
        MySqlTestSupport.execute(
            dataSource,
            "DELETE FROM ${TestTables.TENANT_HINT} WHERE tenant_id = '$tenantId'",
        )
        MySqlTestSupport.dropTables(dataSource, templateNames().map { "${it}_$tenantId" })
        MySqlTestSupport.deleteStaffingLinks(dataSource, listOf(tenantId))
        MySqlTestSupport.deleteStaffingSequences(dataSource, listOf(tenantId))
        MySqlTestSupport.deleteOrgSequences(dataSource, listOf(tenantId))
    }

    /**
     * **本片的组合根护栏**：一次调用恒 [CLAZZ_TEACHINGS_E2E_SQL_BUDGET] 条 SQL，
     * 且"这个班有 1 位老师"与"3 位老师"逐项相等。
     */
    @Test
    fun `真实组合根下班级任教名单恒为 5 条 SQL：1 位与 3 位老师相同`() {
        val campusId = seedOrgTree()
        val clazzId = openClazz(campusId, "太阳班")
        val otherClazzId = openClazz(campusId, "月亮班")

        val headTeacher = onboard("张三")
        val otherTeacher = onboard("李四")

        TenantContext.runWith(tenantId) {
            employeeCommands.handle(AssignTeachingCmd(headTeacher, clazzId, TeachingType.HEAD_TEACHER, september1))
            // 干扰数据：另一个班也有开放段（取数若漏了 clazz_id 过滤，会多出这一行）
            employeeCommands.handle(AssignTeachingCmd(otherTeacher, otherClazzId, TeachingType.TEACHER, september1))

            // 预热一次（连接池、元模型、查询计划就绪），不计入对比
            measure { clazzTeachingQueries.teachingsOf(clazzId) }

            val withOne = measure { clazzTeachingQueries.teachingsOf(clazzId) }

            val more = (1..2).map { onboard("本班$it") }
            more.forEach { employeeId ->
                employeeCommands.handle(AssignTeachingCmd(employeeId, clazzId, TeachingType.TEACHER, september1))
            }

            val withThree = measure { clazzTeachingQueries.teachingsOf(clazzId) }

            println(
                "[E2E 查询计数] 班级任教名单：1 位老师 SQL=${withOne.sqlStatements}；" +
                    "3 位老师 SQL=${withThree.sqlStatements}",
            )

            assertEquals(
                withOne.sqlStatements,
                withThree.sqlStatements,
                "本班老师从 1 位增到 3 位后语句数变了（${withOne.sqlStatements} → ${withThree.sqlStatements}）：" +
                    "读侧出现了随行数增长的查询（N+1）",
            )
            assertEquals(
                CLAZZ_TEACHINGS_E2E_SQL_BUDGET,
                withThree.sqlStatements,
                "班级任教名单一次调用的 SQL 条数超出预算：4 条来自被复用的 ClazzQueryPort.clazzBriefs" +
                    "（学期 + 班级行 + 组织节点 ×2），1 条是本读侧的 tuple 取数",
            )
            assertEquals(
                PAIR_TEACHING_QUERY_COUNT,
                withThree.jpql.count { it.contains("join e.teachings t") && it.contains("t.endDate is null") },
                "本读侧的取数必须**恰好一条**（元组投影）；多出来的语句只能来自被复用的班级读侧：" +
                    withThree.jpql,
            )

            // 内容也顺手钉死：三行都在，顺序为 班主任 → 普通老师（组内 id 升序）
            val list = clazzTeachingQueries.teachingsOf(clazzId)
            assertEquals(3, list.size, "前置自检：本班 3 条开放任教段")
            assertEquals(TeachingType.HEAD_TEACHER, list.first().type, "班主任在最前")
            assertEquals(listOf(headTeacher) + more, list.map { it.employeeId }, "组内按 employeeId 数值升序")
            assertTrue(
                list.none { it.employeeId == otherTeacher },
                "另一个班的任教段串进来了 —— `clazz_id = ?` 没生效（行数偏大正是这条的形态）",
            )
        }
    }

    /**
     * 组合根上的**真实**存在性校验：`clazzId` 不存在 ⇒ `90001`（不是空清单）。
     *
     * 模块内那条用例用的是内存替身（`InMemoryClazzQueryPort`）；这里走的是**真实适配器**
     * （读 `t_clazz` 的行）。两者证的不是同一件事：替身证明"服务层的分支正确"，
     * 真实适配器证明"库里查不到时 `clazzBriefs` 确实返回空 ⇒ 路径上是 90001"。
     */
    @Test
    fun `真实组合根下 clazzId 不存在：90001 而不是空清单`() {
        val campusId = seedOrgTree()
        val clazzId = openClazz(campusId, "太阳班")
        val missingClazzId = clazzId + 1_000L

        TenantContext.runWith(tenantId) {
            val failure = assertFailsWith<TeachingClazzInvalidException> {
                clazzTeachingQueries.teachingsOf(missingClazzId)
            }
            assertEquals(90001, failure.errorCode.code)
            assertEquals(missingClazzId, failure.clazzId)

            // 反向：**存在**的班级即使没有任何任教段也答空清单（两条路径必须分得开）
            assertTrue(clazzTeachingQueries.teachingsOf(clazzId).isEmpty(), "存在但没有任教段 ⇒ 空清单")
        }
    }

    // ── 辅助 ────────────────────────────────────────────────────────────────

    /** 一次被计数的调用：语句条数 + 执行过的查询（后者用来把条数拆开归因）。 */
    private data class Measured(val sqlStatements: Long, val jpql: List<String>)

    /**
     * 进行一次被计数的调用（清空统计 → 执行 → 读次数），并把执行过的查询打出来当证据。
     *
     * ⚠️ 打印是**证据的一部分**，不是调试残留：数字变了的时候，"多出来的是哪一句"
     * 才是排障的起点（本用例第一次跑出 5 而不是设计稿假设的 2，正是靠这份清单定位到
     * "被复用的 `ClazzQueryPort.clazzBriefs` 自己就要 4 条语句"）。
     */
    private fun measure(call: () -> Any): Measured {
        val statistics = entityManagerFactory.unwrap(SessionFactoryImplementor::class.java).statistics
        statistics.clear()
        call()
        val measured = Measured(
            sqlStatements = statistics.prepareStatementCount,
            jpql = statistics.queries.map { it.replace(Regex("\\s+"), " ") },
        )
        println("[E2E 语句清单] 本次调用执行过的查询（共 ${measured.sqlStatements} 条语句）：")
        measured.jpql.forEach { println("  - ${it.take(220)}") }
        return measured
    }

    /** 建总部（走真实订阅入口）、一个幼儿园校区与一个升级制学期，返回校区 id。 */
    private fun seedOrgTree(): Long {
        orgTenantListener.on(
            TenantRegisteredEvt(
                tenantId = tenantId,
                name = "任教名单查询计数临时机构",
                // 本模块的订阅方不消费创建者（员工档案由入驻链路另建），取一个合法的雪花量级字面量
                creatorAccountId = 7_700_000_000_001L,
                registeredAt = Instant.parse("2026-03-01T00:00:00Z"),
            ),
        )
        campusId = TenantContext.runWith(tenantId) {
            orgNodeCommands.handle(
                OpenCampusCmd(name = "总园", stage = SchoolStage.KINDERGARTEN.name),
            ).aggregateId.toLong()
        }
        TenantContext.runWith(tenantId) {
            // ⚠️ 学期的写入**必须有自己的事务**（`save` 要一个活动事务，而本类刻意不加 `@Transactional`：
            // 测试级事务会让读侧命中一级缓存，SQL 条数就不再是"每次真打库几次"了）。
            // 因此用一个一次性事务把学期写进去并提交，之后的被测调用全在事务外跑。
            transactionTemplate.executeWithoutResult {
                academicTerms.save(
                    AcademicTerm.define(
                        termId = termId,
                        tenantId = tenantId,
                        campusId = campusId,
                        termType = AcademicTermType.PROMOTION,
                        name = "2026 秋季学期",
                        fromDate = september1,
                        toDate = LocalDate.of(2027, 2, 24),
                        year = 2026,
                        ordinalInYear = 1,
                        schemeVersion = 1,
                        definedAt = Instant.parse("2026-08-01T00:00:00Z"),
                    ),
                )
                entityManager.flush()
            }
        }
        return campusId
    }

    /** 走真实命令处理器开一个升级制班级，返回 clazzId。 */
    private fun openClazz(campusId: Long, name: String): Long = TenantContext.runWith(tenantId) {
        clazzCommands.handle(
            OpenClazzCmd(
                meta = ClazzCommandMeta(
                    commandId = UUID.randomUUID(),
                    tenantId = tenantId,
                    actorId = 1L,
                    requestedAt = Instant.parse("2026-08-20T00:00:00Z"),
                ),
                campusId = campusId,
                clazzType = ClazzType.PROMOTION,
                name = name,
                startTermId = termId,
                startGradeLevel = "K2",
                capacity = 30,
            ),
        ).aggregateId.toLong()
    }

    /** 建档（挂在校区下）：走真实命令处理器与真实端口。 */
    private fun onboard(name: String): Long = TenantContext.runWith(tenantId) {
        employeeCommands.handle(
            OnboardEmployeeCmd(
                profile = EmployeeProfile(
                    name = name,
                    phone = "1399999${(phoneSequence++).toString().padStart(4, '0')}",
                    onboardedAt = Instant.parse("2026-09-01T00:00:00Z"),
                ),
                unitId = campusId,
            ),
        ).aggregateId.toLong()
    }

    /**
     * 本用例要克隆/清理的全部模版表：org（校区/学期/班级）+ **identity**（`t_role`/`t_role_resource`）
     * + staffing + 发件箱。
     *
     * ⚠️ identity 那两张是必需的：分配任教会走 `ensureTeacherRoles`（三个教师角色的最小集校验），
     * 缺了它会以 `Table 't_role_9199999' doesn't exist` 炸在**造数据**这一步
     * （第一次就是这么红的），而不是被测的读侧。
     */
    private fun templateNames(): List<String> =
        TestTables.ORG_TEMPLATES + TestTables.IDENTITY_TEMPLATES +
            TestTables.STAFFING_TEMPLATES + TestTables.OUTBOX_TENANT_TEMPLATES

    private companion object {
        /**
         * 一次班级任教名单调用的 SQL 预算：**实测 5 条**（见类 KDoc 的逐条归因）。
         *
         * ⚠️ 这个数字**不是**设计稿 §4.8 写的"设计预算 2 条"——设计稿假设
         * "`ClazzQueryPort.clazzBriefs` 恒 1 条 SQL"，实测真实适配器是 **4 条**
         * （学期 + 班级行 + 组织节点 ×2）。多出来的三条属**被复用的班级读侧**，
         * 不是本读侧的取数；本读侧自己那条恒为 1（[PAIR_TEACHING_QUERY_COUNT]）。
         */
        const val CLAZZ_TEACHINGS_E2E_SQL_BUDGET = 5L

        /** 本读侧的取数语句条数（元组投影）。 */
        const val PAIR_TEACHING_QUERY_COUNT = 1
    }
}
