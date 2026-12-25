package com.kmpc.kmp3

import com.kmpc.contracts.event.TenantRegisteredEvt
import com.kmpc.contracts.port.EnrollmentPort
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.vo.ClazzType
import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.enrollment.application.command.AssignStudentCmd
import com.kmpc.enrollment.application.command.ClazzMembershipCommandHandler
import com.kmpc.enrollment.application.command.EnrollmentCommandMeta
import com.kmpc.enrollment.application.command.ExpireMembershipsCmd
import com.kmpc.enrollment.application.command.NewGuardianContact
import com.kmpc.enrollment.application.command.RegisterStudentCmd
import com.kmpc.enrollment.application.command.StudentCommandHandler
import com.kmpc.enrollment.application.query.ClazzRosterQueryService
import com.kmpc.enrollment.domain.membership.MembershipEffectiveStatus
import com.kmpc.enrollment.domain.membership.MembershipType
import com.kmpc.enrollment.infrastructure.supplier.EnrollmentSupplierAdapter
import com.kmpc.orgstructure.application.clazz.ClazzCommandHandler
import com.kmpc.orgstructure.application.clazz.ClazzCommandMeta
import com.kmpc.orgstructure.application.clazz.CloseClazzCmd
import com.kmpc.orgstructure.application.clazz.OpenClazzCmd
import com.kmpc.orgstructure.application.clazz.ReviseClazzCmd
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
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.transaction.support.TransactionTemplate

/**
 * `EnrollmentPort` 真实接线（[EnrollmentSupplierAdapter]）的组合根护栏（租户号 `9199998`）。
 * 验证 Bean 唯一性、D8 死锁不回退（学期结束后开放行按 `0` 计），以及人数与名册同口径；
 * 详情见 `docs/backend/design-notes/platform-and-app.md` §4.6。
 */
@SpringBootTest
class EnrollmentWiringE2EIT {

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var applicationContext: ApplicationContext

    @Autowired private lateinit var entityManager: EntityManager

    @Autowired private lateinit var transactionTemplate: TransactionTemplate

    @Autowired private lateinit var enrollmentPort: EnrollmentPort

    @Autowired private lateinit var studentCommands: StudentCommandHandler

    @Autowired private lateinit var membershipCommands: ClazzMembershipCommandHandler

    @Autowired private lateinit var rosterQueries: ClazzRosterQueryService

    @Autowired private lateinit var clazzCommands: ClazzCommandHandler

    @Autowired private lateinit var orgNodeCommands: OrgNodeCommandHandler

    @Autowired private lateinit var orgTenantListener: OrgStructureTenantEventListener

    @Autowired private lateinit var academicTerms: AcademicTermRepository

    /** 本类专用租户（app 号段内、避开 `ClazzTeachingE2EIT` 的上界，见类 KDoc）。 */
    private val tenantId: Long = 9_199_998L

    private val termId: Long = 8_199_998_000_001L

    private val september1: LocalDate = LocalDate.of(2026, 9, 1)

    private val termEnd: LocalDate = LocalDate.of(2027, 2, 24)

    private var campusId: Long = 0L

    /** 命令元数据：本用例不关心 actor，时间固定，保证幂等键可控。 */
    private var commandSequence = 0

    @BeforeEach
    fun prepareSchema() {
        MySqlTestSupport.ensureTenantClones(dataSource, templateNames(), listOf(tenantId))
        MySqlTestSupport.deleteAll(dataSource, templateNames().map { "${it}_$tenantId" })
        MySqlTestSupport.deleteOrgSequences(dataSource, listOf(tenantId))
        MySqlTestSupport.deleteEnrollmentSequences(dataSource, listOf(tenantId))
        commandSequence = 0
    }

    @AfterEach
    fun cleanUp() {
        TenantContext.clear()
        MySqlTestSupport.execute(
            dataSource,
            "DELETE FROM ${TestTables.TENANT_HINT} WHERE tenant_id = '$tenantId'",
        )
        MySqlTestSupport.dropTables(dataSource, templateNames().map { "${it}_$tenantId" })
        MySqlTestSupport.deleteOrgSequences(dataSource, listOf(tenantId))
        MySqlTestSupport.deleteEnrollmentSequences(dataSource, listOf(tenantId))
    }

    /**
     * S6 的**核心护栏**：结班守卫按 `closeDate` 提问，而它拿到的答案来自真实 `EnrollmentPort`。
     *
     * 步骤与每一步的"为什么在这里断言"：
     * 1. 学期内结班 ⇒ 被拒（`90001`）：守卫终于拦得住人了（S6 之前这一步会成功结班）。
     * 2. 同一条**开放**关系、换一个**学期之后**的日期问 ⇒ `0`：D8 不回退。
     * 3. 学期之后结班 ⇒ 成功。此时归属行**仍是开放的**（本用例刻意不跑 E9）：
     *    结班不强求"事实已补齐"，它只问"结班那天还有没有人在读"。
     */
    @Test
    fun `真实 EnrollmentPort 接线：学期内结班被拒 学期结束后即便归属仍开放也能结班`() {
        seedOrgTree()
        val clazzId = openClazz("太阳班")
        val studentId = registerStudent("李小明")
        assign(studentId, clazzId)

        // ① 学期内：班里坐着 1 个人 ⇒ 结班必须被拒（S6 之前这里是"放行"）
        assertEquals(
            1L,
            activeAt(clazzId, LocalDate.of(2026, 10, 1)),
            "真实供应方必须看到这条归属：若这里得到 0，说明装的是宽松桩（结班守卫等于没有）",
        )
        val refusal = TenantContext.runWith(tenantId) {
            assertFailsWith<BizException> {
                clazzCommands.handle(
                    CloseClazzCmd(
                        meta = clazzMeta(),
                        clazzId = clazzId,
                        closeDate = LocalDate.of(2026, 12, 1),
                        reason = "学期中不该能结班",
                    ),
                )
            }
        }
        assertEquals(90001, refusal.errorCode.code, "结班守卫失败是参数类业务码（与其它组合非法同一口径）")

        // ② 设 endTermId ⇒ 班级生效结束日 = 学期最后一天；同一条开放关系，两个日期两个答案
        TenantContext.runWith(tenantId) {
            clazzCommands.handle(
                ReviseClazzCmd(
                    meta = clazzMeta(),
                    clazzId = clazzId,
                    endTermId = termId,
                    reason = "按计划本班到本学期结束",
                ),
            )
        }
        assertEquals(
            1L,
            activeAt(clazzId, LocalDate.of(2026, 10, 1)),
            "学期内仍然是 1（只有“学期之后”才该变成 0）",
        )
        assertEquals(
            0L,
            activeAt(clazzId, LocalDate.of(2027, 3, 1)),
            "班级的时间容器已结束 ⇒ 那天没有人在读。答 1 就是 D8 死锁：结班等收口、收口等结班，两边都推不动",
        )
        assertEquals(
            "null",
            membershipValidTo(tenantId, studentId),
            "前置自检：本用例刻意**不跑** E9，归属行到这一步仍是开放的",
        )

        // ③ 学期之后结班 ⇒ 成功（归属行依旧开放，事实补齐不是结班的前置条件）
        TenantContext.runWith(tenantId) {
            clazzCommands.handle(
                CloseClazzCmd(
                    meta = clazzMeta(),
                    clazzId = clazzId,
                    closeDate = LocalDate.of(2027, 3, 1),
                    reason = "学期结束，按计划结班",
                ),
            )
        }
        assertEquals(
            "null",
            membershipValidTo(tenantId, studentId),
            "结班只读人数、不改归属：关系行没有被结班顺手收口（收口是 E9 的职责）",
        )
        val secondClose = TenantContext.runWith(tenantId) {
            assertFailsWith<BizException> {
                clazzCommands.handle(
                    CloseClazzCmd(
                        meta = clazzMeta(),
                        clazzId = clazzId,
                        closeDate = LocalDate.of(2027, 3, 2),
                        reason = "重复结班",
                    ),
                )
            }
        }
        assertEquals(90001, secondClose.errorCode.code, "上一步真的结班了（再结一次就是“已结班”冲突）")
    }

    /**
     * DEV-PLAN §5/S6 的**端到端旅程**：
     * 建学期 → 建班 → 建档 → 入班 → 设 `endTermId` → 学期结束 → E9 收口 → 结班成功，
     * 并在两个时点交叉验证"人数"与"名册"同口径。
     */
    @Test
    fun `建学期到结班全旅程：E9 收口补齐事实 人数与名册给同一个答案`() {
        seedOrgTree()
        val clazzId = openClazz("月亮班")
        val studentId = registerStudent("王小红")
        assign(studentId, clazzId)
        TenantContext.runWith(tenantId) {
            clazzCommands.handle(
                ReviseClazzCmd(
                    meta = clazzMeta(),
                    clazzId = clazzId,
                    endTermId = termId,
                    reason = "按计划本班到本学期结束",
                ),
            )
        }

        // 学期内：人数 1，名册 1 行、ACTIVE，且生效结束日 = min(开放, 班级生效结束日) = 学期最后一天
        assertEquals(1L, activeAt(clazzId, LocalDate.of(2026, 10, 1)))
        val insideTerm = TenantContext.runWith(tenantId) {
            rosterQueries.roster(clazzId, termId = null, asOfDate = LocalDate.of(2026, 10, 1))
        }
        assertEquals(1, insideTerm.primaryCount, "学期内名册主班计数 = 人数")
        assertEquals(0, insideTerm.auxiliaryCount)
        assertEquals(1, insideTerm.items.size)
        assertEquals(MembershipEffectiveStatus.ACTIVE, insideTerm.items.single().effectiveStatus)
        assertEquals(termEnd, insideTerm.items.single().effectiveEndDate, "未收口的开放关系受班级生效结束日封顶")

        // 学期之后、收口之前：人数已经是 0（D8），但名册**仍列出这一行**——
        // 名册回答的是"这条关系在库里是什么样"（开放就是开放，事实不该被藏起来），
        // 它只按日期派生 effectiveStatus=ENDED 并把计数留在 0；两者不矛盾：
        // "人数"是给结班守卫与容量用的（会看班级生效结束日），"名册明细"是给人核对事实用的。
        assertEquals(
            0L,
            activeAt(clazzId, LocalDate.of(2027, 3, 1)),
            "班级容器结束 ⇒ 收口与否都不该算作有人",
        )
        val afterTerm = TenantContext.runWith(tenantId) {
            rosterQueries.roster(clazzId, termId = null, asOfDate = LocalDate.of(2027, 3, 1))
        }
        assertEquals(1, afterTerm.items.size, "关系尚未收口 ⇒ 明细里仍在（名册不替收口改事实）")
        assertEquals(MembershipEffectiveStatus.ENDED, afterTerm.items.single().effectiveStatus)
        assertEquals(termEnd, afterTerm.items.single().effectiveEndDate)
        assertEquals(0, afterTerm.primaryCount, "只数 ACTIVE ⇒ 与 EnrollmentPort 给的 0 同一个答案")
        assertEquals(0, afterTerm.auxiliaryCount)

        // E9 收口：把事实补齐（validTo = min(asOfDate, 班级生效结束日) = 学期最后一天）
        val expired = TenantContext.runWith(tenantId) {
            membershipCommands.handle(
                ExpireMembershipsCmd(meta = enrollmentMeta(), asOfDate = LocalDate.of(2027, 3, 1)),
            )
        }
        assertEquals(1, expired.expiredCount, "候选集里恰好这一条：开放 + 班级已设 endTermId + 学期已结束")
        assertEquals(0, expired.skippedCount)
        assertEquals(termEnd.toString(), membershipValidTo(tenantId, studentId), "收口写的是班级生效结束日（业务日）")

        // 收口幂等：再来一次不再产生变化（不重复发事件）
        val again = TenantContext.runWith(tenantId) {
            membershipCommands.handle(
                ExpireMembershipsCmd(meta = enrollmentMeta(), asOfDate = LocalDate.of(2027, 3, 1)),
            )
        }
        assertEquals(0, again.expiredCount, "已闭合的关系不再是候选（EC6 幂等）")

        // 结班：此时关系已闭合，守卫与收口不再互相等待
        TenantContext.runWith(tenantId) {
            clazzCommands.handle(
                CloseClazzCmd(
                    meta = clazzMeta(),
                    clazzId = clazzId,
                    closeDate = LocalDate.of(2027, 3, 1),
                    reason = "到期收口已完成，按计划结班",
                ),
            )
        }
        assertEquals(0L, activeAt(clazzId, LocalDate.of(2027, 3, 1)))
    }

    /** 接线自检：容器里 `EnrollmentPort` 只有真实实现一个 Bean（宽松桩没有偷偷开着）。 */
    @Test
    fun `组合根只装配一个 EnrollmentPort 且是真实实现`() {
        val beans = applicationContext.getBeansOfType(EnrollmentPort::class.java)
        assertEquals(1, beans.size, "同一个端口两个 Bean 会让注入点启动失败；能跑起来说明只有一个：${beans.keys}")
        assertTrue(
            beans.values.single() is EnrollmentSupplierAdapter,
            "装上的必须是真实供应方，不是 PermissiveEnrollmentPort：${beans.values.single()::class.qualifiedName}",
        )
    }

    // ── 造数据（全部走真实命令处理器，与生产同一条路径） ─────────────────────

    /** 建总部（走真实订阅入口）、一个幼儿园校区与一个升级制学期。 */
    private fun seedOrgTree() {
        orgTenantListener.on(
            TenantRegisteredEvt(
                tenantId = tenantId,
                name = "接线收口临时机构",
                creatorAccountId = 7_700_000_000_002L,
                registeredAt = Instant.parse("2026-03-01T00:00:00Z"),
            ),
        )
        campusId = TenantContext.runWith(tenantId) {
            orgNodeCommands.handle(
                OpenCampusCmd(name = "总园", stage = SchoolStage.KINDERGARTEN.name),
            ).aggregateId.toLong()
        }
        TenantContext.runWith(tenantId) {
            // 学期的写入要自己的事务（`save` 需要活动事务；本类刻意不加 `@Transactional`）
            transactionTemplate.executeWithoutResult {
                academicTerms.save(
                    AcademicTerm.define(
                        termId = termId,
                        tenantId = tenantId,
                        campusId = campusId,
                        termType = AcademicTermType.PROMOTION,
                        name = "2026 秋季学期",
                        fromDate = september1,
                        toDate = termEnd,
                        year = 2026,
                        ordinalInYear = 1,
                        schemeVersion = 1,
                        definedAt = Instant.parse("2026-08-01T00:00:00Z"),
                    ),
                )
                entityManager.flush()
            }
        }
    }

    private fun openClazz(name: String): Long = TenantContext.runWith(tenantId) {
        clazzCommands.handle(
            OpenClazzCmd(
                meta = clazzMeta(),
                campusId = campusId,
                clazzType = ClazzType.PROMOTION,
                name = name,
                startTermId = termId,
                // 升级制班级必须给出起始年级，且要落在校区学段（幼儿园 = K1/K2/K3）的年级域内
                startGradeLevel = "K2",
                capacity = 30,
            ),
        ).aggregateId.toLong()
    }

    private fun registerStudent(name: String): Long = TenantContext.runWith(tenantId) {
        studentCommands.handle(
            RegisterStudentCmd(
                meta = enrollmentMeta(),
                name = name,
                // 增量二（2026-10-15）：建档必须至少带一位家长联系人 ⇒ 组合根这条夹具也要带上
                guardians = listOf(NewGuardianContact(phone = "13800009001")),
            ),
        ).studentId
    }

    private fun assign(studentId: Long, clazzId: Long) {
        TenantContext.runWith(tenantId) {
            membershipCommands.handle(
                AssignStudentCmd(
                    meta = enrollmentMeta(),
                    studentId = studentId,
                    clazzId = clazzId,
                    membershipType = MembershipType.PRIMARY,
                    validFrom = september1,
                ),
            )
        }
    }

    /** 在租户上下文里问一次"那天这个班还有几个人"（跨上下文端口必须带租户上下文）。 */
    private fun activeAt(clazzId: Long, day: LocalDate): Long =
        TenantContext.runWith(tenantId) { enrollmentPort.countActiveStudents(clazzId, day) }

    /** 该学生唯一那条归属的 `valid_to` 原样取值（`null` 用字符串 `"null"` 表达，便于直接断言）。 */
    private fun membershipValidTo(tenantId: Long, studentId: Long): String =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT COALESCE(DATE_FORMAT(valid_to, '%Y-%m-%d'), 'null')" +
                " FROM t_clazz_membership_$tenantId WHERE student_id = $studentId",
        ).single()

    private fun clazzMeta(): ClazzCommandMeta = ClazzCommandMeta(
        commandId = UUID.randomUUID(),
        tenantId = tenantId,
        actorId = 1L,
        requestedAt = Instant.parse("2026-08-20T00:00:00Z"),
    )

    private fun enrollmentMeta(): EnrollmentCommandMeta = EnrollmentCommandMeta(
        commandId = UUID.randomUUID(),
        tenantId = tenantId,
        actorId = 1L,
        requestedAt = Instant.parse("2026-08-20T00:00:00Z").plusSeconds(commandSequence++ * 60L),
    )

    /** 本类要克隆/清理的模版表：org（校区/学期/班级）+ enrollment（学生/归属/命令）+ 发件箱。 */
    private fun templateNames(): List<String> =
        TestTables.ORG_TEMPLATES + TestTables.ENROLLMENT_TEMPLATES + TestTables.OUTBOX_TENANT_TEMPLATES
}
