package com.kmpc.enrollment.it

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.enrollment.application.command.AddGuardianContactCmd
import com.kmpc.enrollment.application.command.AddGuardianContactResult
import com.kmpc.enrollment.application.command.EnrollmentCommandMeta
import com.kmpc.enrollment.application.command.GuardianCommandHandler
import com.kmpc.enrollment.application.command.NewGuardianContact
import com.kmpc.enrollment.application.command.RegisterStudentCmd
import com.kmpc.enrollment.application.command.RegisterStudentResult
import com.kmpc.enrollment.application.command.RemoveGuardianContactCmd
import com.kmpc.enrollment.application.command.ReviseGuardianContactCmd
import com.kmpc.enrollment.application.command.StudentCommandHandler
import com.kmpc.enrollment.application.query.GuardianQueryService
import com.kmpc.enrollment.application.query.GuardianSearchRequest
import com.kmpc.enrollment.application.query.StudentPageRequest
import com.kmpc.enrollment.domain.port.GuardianContactRepository
import com.kmpc.enrollment.infrastructure.outbox.EnrollmentEventTypeRegistrar
import com.kmpc.platform.persistence.tenant.TenantContext
import com.kmpc.platform.testing.MySqlTestSupport
import com.kmpc.platform.testing.TestTables
import com.kmpc.platform.testing.TestTenants
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * enrollment 家长联系人（端点 57~61 / EC8~EC10）的真实 MySQL 集成测试。
 *
 * 只覆盖**非真库证伪不了**的性质（计划 §11 的 S2 验收）：
 *
 * 1. 逻辑删除写的是 `opt_deleted = 该行 id`（物理行保留、墓碑仍占号段水位）；
 * 2. 同一学生同一号码的**并发**新增恰一个成功——赢家可能靠预检，输家可能靠唯一键，
 *    两条路径都必须翻成同一个 `400 + 90001`（不能让完整性违例以 500 漏给前端）；
 * 3. 发号器**自愈**：库里的 `max(id)` 比计数器大时（手工订正/恢复事故）从水位继续；
 * 4. 同一 `commandId` 重放返回首次回执，且不新增第二行；
 * 5. `LEFT` 学生仍可新增/更正/删除联系人（D6）；
 * 6. 反查跨学生计数与分页一致；号码非法在**构造请求时**就被拒（不是查完再报错）。
 *
 * 本类**不加 `@Transactional`**（清场走 `@BeforeEach` 的 DELETE，与同目录其他 IT 一致）。
 */
@SpringBootTest(classes = [GuardianContactIntegrationTest.TestApplication::class])
class GuardianContactIntegrationTest {

    @SpringBootApplication
    @EntityScan("com.kmpc")
    @org.springframework.context.annotation.Import(AttendanceTransferTestConfiguration::class)
    class TestApplication {

        /** 固定时钟：业务今天恒为 2026-10-15。 */
        @Bean
        fun itClock(): Clock = Clock.fixed(Instant.parse("2026-10-15T00:00:00Z"), ZoneOffset.UTC)

        /** 班级/学期事实的替身（`ClazzQueryPort` 是必需外部依赖，缺了启动失败）。 */
        @Bean
        fun itClazzQueryPort(): InMemoryClazzQueryPort = InMemoryClazzQueryPort()
    }

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var studentCommands: StudentCommandHandler

    @Autowired private lateinit var guardianCommands: GuardianCommandHandler

    @Autowired private lateinit var queries: GuardianQueryService

    @Autowired private lateinit var guardians: GuardianContactRepository

    private val tenantA: Long = TestTenants.ENROLLMENT_A

    private val requestedAt: Instant = Instant.parse("2026-10-15T02:00:00Z")

    @BeforeEach
    fun prepareSchema() {
        MySqlTestSupport.ensureTenantClones(dataSource, TestTables.ENROLLMENT_TEMPLATES, TestTables.enrollmentTenantIds())
        MySqlTestSupport.ensureTenantClones(
            dataSource,
            TestTables.OUTBOX_TENANT_TEMPLATES,
            TestTables.enrollmentTenantIds(),
        )
        MySqlTestSupport.deleteAll(dataSource, TestTables.enrollmentAllTables())
        MySqlTestSupport.deleteAll(dataSource, outboxTables())
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))
        MySqlTestSupport.deleteEnrollmentSequences(dataSource, TestTables.enrollmentTenantIds())
    }

    @AfterEach
    fun assertTemplatesEmpty() {
        TenantContext.clear()
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TestTables.ENROLLMENT_TEMPLATES)
        MySqlTestSupport.deleteAll(dataSource, outboxTables())
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))
    }

    @Test
    fun `新增联系人写入库行与计数器 只推进一步`() {
        val studentId = register("小明")

        val added = add(studentId, name = "  王女士  ", phone = " 13800000001 ", relation = "妈妈")

        // 序号 1 被建档必带的那条占掉 ⇒ 本条从 2 开始
        assertEquals(9_000_801_00002L, added.contactId)
        // 行要点：姓名/号码都去掉了首尾空白；opt_deleted 仍是 0
        assertEquals("王女士|13800000001|妈妈|0", guardianRow(tenantA, added.contactId))
        // 建档必带 1 行 + 本条 1 行
        assertEquals(2L, guardianRows())
        // 计数器指向下一个号（不是当前号）：建档 1 + 本条 1 ⇒ 3
        assertEquals(3, counterValue())
        // 建档必带的那条也发 EE8 ⇒ 1 + 1
        assertEquals(
            2,
            outboxPayloads(EnrollmentEventTypeRegistrar.NAME_GUARDIAN_CONTACT_ADDED).size,
        )
    }

    @Test
    fun `逻辑删除写该行 id 墓碑不进清单与反查 但计入发号水位`() {
        val studentId = register("小明")
        val contactId = add(studentId, name = "王女士", phone = "13800000001", relation = "妈妈").contactId

        remove(contactId)

        // 逻辑删除：物理行保留，opt_deleted 存**该行自己的 id**
        assertEquals("王女士|13800000001|妈妈|$contactId", guardianRow(tenantA, contactId))
        asTenant(tenantA) {
            // 清单里只剩**建档必带**的那条，被删的这条不再出现
            val remaining = guardians.findActiveByStudent(studentId).map { it.contactId }
            assertEquals(1, remaining.size, "实际：$remaining")
            assertTrue(remaining.none { it == contactId })
            // `@SQLRestriction("opt_deleted = 0")` 对普通读同样成立 ⇒ 删除后按 id 也读不到
            assertNull(guardians.findById(contactId))
            // 反查也看不到已删除的那条
            assertEquals(
                0L,
                queries.searchByPhone(GuardianSearchRequest(phone = "13800000001")).total,
            )
        }
        // 墓碑仍占号段水位：下一个号继续涨，不复用 00001；同一号码**允许重新登记**（D8）
        val again = add(studentId, name = "王女士", phone = "13800000001", relation = "妈妈")
        // 建档必带占 1、首次登记占 2、本条占 3；墓碑的 2 号不被复用
        assertEquals(9_000_801_00003L, again.contactId)
        assertEquals(
            1L,
            asTenant(tenantA) { queries.searchByPhone(GuardianSearchRequest(phone = "13800000001")) }.total,
        )
        // 建档必带 1 + 首次登记 2 + 重录 3 ⇒ 计数器停在 4
        assertEquals(4, counterValue())
    }

    @Test
    fun `同学生同电话并发新增 恰一成功恰一行恰一条事件`() {
        val studentId = register("小明")

        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures = (1..2).map {
                pool.submit<Any> {
                    start.await()
                    asTenant(tenantA) {
                        try {
                            add(studentId, name = "王女士", phone = "13800000001", relation = "妈妈")
                        } catch (e: BizException) {
                            e.errorCode
                        }
                    }
                }
            }
            start.countDown()
            val outcomes = futures.map { it.get(60, TimeUnit.SECONDS) }

            val successes = outcomes.filterIsInstance<AddGuardianContactResult>()
            assertEquals(1, successes.size, "恰一个成功，实际：$outcomes")
            // 输家无论是被"唯一性预检"挡住还是被唯一键挡住，对外都必须是 90001（不是 500）
            outcomes.filterIsInstance<ErrorCode>().forEach {
                assertEquals(ErrorCode.PARAM_INVALID, it)
            }
            // 建档必带 1 行 + 赢家 1 行；输家不能留下第 3 行
            assertEquals(2L, guardianRows())
            // 建档必带的那条 1 条 EE8 + 赢家 1 条
            assertEquals(
                2,
                outboxPayloads(EnrollmentEventTypeRegistrar.NAME_GUARDIAN_CONTACT_ADDED).size,
            )
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `同一 commandId 重放返回首次回执且不新增行`() {
        val studentId = register("小明")
        val commandId = UUID.randomUUID()

        val first = add(studentId, name = "王女士", phone = "13800000001", relation = "妈妈", commandId = commandId)
        val replay = add(studentId, name = "王女士", phone = "13800000001", relation = "妈妈", commandId = commandId)

        assertEquals(first.contactId, replay.contactId)
        assertEquals(first.version, replay.version)
        // 建档必带 1 行 + 本条 1 行；重放不再落行
        assertEquals(2L, guardianRows())
        // 建档 1 + 本条 1 = 2 ⇒ 计数器停在 3（重放不再发号）
        assertEquals(3, counterValue())
    }

    @Test
    fun `发号器自愈 库内已有更大 id 时从水位继续`() {
        val studentId = register("小明")
        // 手工订正/恢复事故：库里已有一行 id 序号 = 50，但计数器可能已经在它后面、也可能没有
        insertRawGuardianRow(id = 9_000_801_00050L, studentId = studentId, phone = "13800000050")

        val added = add(studentId, name = "王女士", phone = "13800000001", relation = "妈妈")

        // 兜底水位 = max(id) + 1 ⇒ 新的号是 00051，绝不与既存行撞车
        assertEquals(9_000_801_00051L, added.contactId)
        // 建档必带占 1（计数器已推进到 2）、手工行占 50、本条从 51 起 ⇒ 计数器停在 52
        assertEquals(52, counterValue())
    }

    @Test
    fun `学生不存在 50001 且不发号`() {
        val error = assertFailsWith<BizException> { add(9_999_999_999L, name = "王女士", phone = "13800000001") }

        assertEquals(ErrorCode.STUDENT_NOT_FOUND, error.errorCode)
        assertEquals(0L, guardianRows())
        // 号没被消耗：计数器行还不存在（发号发生在锁定学籍行**之后**）
        assertEquals(0, counterRowOrZero())
    }

    @Test
    fun `LEFT 学生仍可新增 更正 删除联系人`() {
        val studentId = register("小明")
        asTenant(tenantA) {
            studentCommands.handle(
                com.kmpc.enrollment.application.command.LeaveSchoolCmd(
                    meta = metaOf(UUID.randomUUID(), tenantA),
                    studentId = studentId,
                    leftDate = LocalDate.of(2026, 10, 15),
                    reason = "随家迁出",
                ),
            )
        }

        val contactId = add(studentId, name = "王女士", phone = "13800000001", relation = "妈妈").contactId
        val revised = asTenant(tenantA) {
            guardianCommands.handle(
                ReviseGuardianContactCmd(
                    meta = metaOf(UUID.randomUUID(), tenantA),
                    contactId = contactId,
                    relation = "母亲",
                    clearRelation = false,
                ),
            )
        }
        assertEquals(listOf("relation"), revised.changedFields)
        assertEquals("王女士|13800000001|母亲|0", guardianRow(tenantA, contactId))
        // 不存在的联系人：50005（与"已删除"同一口径，刻意不分开报）
        val missing = assertFailsWith<BizException> {
            asTenant(tenantA) {
                guardianCommands.handle(
                    RemoveGuardianContactCmd(meta = metaOf(UUID.randomUUID(), tenantA), contactId = 9_000_801_00099L),
                )
            }
        }
        assertEquals(ErrorCode.GUARDIAN_CONTACT_NOT_FOUND, missing.errorCode)
        asTenant(tenantA) {
            guardianCommands.handle(RemoveGuardianContactCmd(meta = metaOf(UUID.randomUUID(), tenantA), contactId = contactId))
            // 删掉本条后，只剩建档必带的那条
            val remaining = guardians.findActiveByStudent(studentId).map { it.contactId }
            assertEquals(1, remaining.size, "实际：$remaining")
            assertTrue(remaining.none { it == contactId })
        }
    }

    @Test
    fun `反查跨学生计数与分页一致 号码非法在构造请求时就被拒`() {
        val first = register("小明")
        val second = register("小华")
        add(first, name = "王女士", phone = "13800000001", relation = "妈妈")
        add(second, name = "王女士", phone = "13800000001", relation = "妈妈")
        add(second, name = "李先生", phone = "13900000002", relation = "爸爸")

        val page = asTenant(tenantA) { queries.searchByPhone(GuardianSearchRequest(phone = "13800000001")) }
        assertEquals(2L, page.total)
        assertEquals(2, page.items.size)
        assertEquals(LocalDate.of(2026, 10, 15), page.asOfDate)
        // 排序 studentId 升序：先建档的孩子在前
        assertEquals(first, page.items[0].studentId)
        assertEquals(second, page.items[1].studentId)
        // 没分班 ⇒ 主班字段为 null（不是编一个空班级）
        assertNull(page.items[0].primaryClazzId)
        assertNull(page.items[0].primaryClazzDisplayName)

        val sizeOne = asTenant(tenantA) {
            queries.searchByPhone(GuardianSearchRequest(phone = "13800000001", page = StudentPageRequest(page = 1, size = 1)))
        }
        assertEquals(2L, sizeOne.total)
        assertEquals(2, sizeOne.totalPages)
        assertEquals(1, sizeOne.items.size)
        assertEquals(first, sizeOne.items[0].studentId)

        // 号码非法在构造请求时就抛（不是"查完发现没有"）——反查必须显式给合法号码
        val bad = assertFailsWith<BizException> { GuardianSearchRequest(phone = "0512-12345678") }
        assertEquals(ErrorCode.PARAM_INVALID, bad.errorCode)
    }

    // ── 增量二：建档必带联系人（R11 / D16）─────────────────────────────────

    @Test
    fun `建档带两位联系人 学生与联系人同事务落库并发 EE8`() {
        val result = registerWith(
            "小明",
            listOf(
                NewGuardianContact(name = "王女士", phone = "13800000001", relation = "妈妈"),
                NewGuardianContact(name = null, phone = "13900000002", relation = null),
            ),
        )

        // 学籍行与学生号都在；两位联系人各占一个联系人号（姓名/关系未填就是 NULL）
        assertEquals(1L, studentRows())
        assertEquals(2, result.guardians.size)
        assertEquals(listOf(9_000_801_00001L, 9_000_801_00002L), result.guardians.map { it.contactId })
        assertEquals("王女士|13800000001|妈妈|0", guardianRow(tenantA, result.guardians[0].contactId))
        assertEquals("null|13900000002|null|0", guardianRow(tenantA, result.guardians[1].contactId))

        // 事件：EE1 一条 + EE8 两条，全在同一租户发件箱（同一事务）
        assertEquals(1, outboxPayloads(EnrollmentEventTypeRegistrar.NAME_STUDENT_REGISTERED).size)
        assertEquals(2, outboxPayloads(EnrollmentEventTypeRegistrar.NAME_GUARDIAN_CONTACT_ADDED).size)

        // 端点 57 的读模型立刻查得到（不需要等任何投影）
        val list = asTenant(tenantA) { queries.listByStudent(result.studentId) }
        assertEquals(listOf(9_000_801_00001L, 9_000_801_00002L), list.items.map { it.contactId })

        // 联系人计数器指向下一个号：发了 1、2 ⇒ 停在 3
        assertEquals(3, counterValue())
    }

    @Test
    fun `建档时任一条联系人非法 整个命令回滚 学生与发号都不留痕`() {
        val error = assertFailsWith<BizException> {
            registerWith(
                "小明",
                listOf(
                    NewGuardianContact(phone = "13800000001"),
                    // 固话：合法格式要求 1[3-9]\d{9}
                    NewGuardianContact(phone = "0512-12345678"),
                ),
            )
        }

        assertEquals(ErrorCode.PARAM_INVALID, error.errorCode)
        // 原子性（D16 的核心收益）：校验先于任何写入 ⇒ 学生不落库、联系人一行没有、
        // 发号计数器还没被建出来、事件一条都没发
        assertEquals(0L, studentRows())
        assertEquals(0L, guardianRows())
        assertEquals(0, counterRowOrZero())
        assertEquals(0, outboxPayloads(EnrollmentEventTypeRegistrar.NAME_STUDENT_REGISTERED).size)
        assertEquals(0, outboxPayloads(EnrollmentEventTypeRegistrar.NAME_GUARDIAN_CONTACT_ADDED).size)
    }

    @Test
    fun `建档缺联系人 空清单 请求内同号 超上限都是 90001`() {
        val empty = assertFailsWith<BizException> { registerWith("小明", emptyList()) }
        assertEquals(ErrorCode.PARAM_INVALID, empty.errorCode)
        assertTrue(
            empty.message.orEmpty().contains("至少录入一位家长联系人"),
            "msg 要指回字段：${empty.message}",
        )

        val duplicated = assertFailsWith<BizException> {
            registerWith(
                "小明",
                listOf(NewGuardianContact(phone = "13800000001"), NewGuardianContact(phone = "13800000001")),
            )
        }
        assertEquals(ErrorCode.PARAM_INVALID, duplicated.errorCode)

        val tooMany = assertFailsWith<BizException> {
            registerWith("小明", (1..6).map { NewGuardianContact(phone = "1380000000$it") })
        }
        assertEquals(ErrorCode.PARAM_INVALID, tooMany.errorCode)

        // 三种被拒都没有留下半成品
        assertEquals(0L, studentRows())
        assertEquals(0L, guardianRows())
    }

    @Test
    fun `建档后允许删掉唯一一条联系人 R11 只约束建档`() {
        val result = registerWith("小明", testGuardians)

        remove(result.guardians.single().contactId)

        asTenant(tenantA) {
            assertTrue(guardians.findActiveByStudent(result.studentId).isEmpty())
        }
        // 删除是逻辑删除：联系人物理行还在（墓碑）、学籍行不受影响
        assertEquals(1L, guardianRows())
        assertEquals(1L, studentRows())
    }

    @Test
    fun `同一 commandId 重放 回执里的联系人摘要逐字一致且不新增行`() {
        val commandId = UUID.randomUUID()
        val contacts = listOf(
            NewGuardianContact(name = "王女士", phone = "13800000001", relation = "妈妈"),
            NewGuardianContact(phone = "13900000002"),
        )

        val first = registerWith("小明", contacts, commandId = commandId)
        val replay = registerWith("小明", contacts, commandId = commandId)

        // 首次回执里的联系人摘要随命令记录落库（D20）⇒ 重放拿到的必须逐字一致
        assertEquals(first.studentId, replay.studentId)
        assertEquals(first.guardians, replay.guardians)
        assertEquals(first.eventTypes, replay.eventTypes)
        assertEquals(1L, studentRows())
        assertEquals(2L, guardianRows())
        assertEquals(3, counterValue())
    }

    // ── 夹具 ───────────────────────────────────────────────────────────────

    private fun <T> asTenant(tenantId: Long, block: () -> T): T = TenantContext.runWith(tenantId) { block() }

    private fun metaOf(commandId: UUID, tenantId: Long): EnrollmentCommandMeta = EnrollmentCommandMeta(
        commandId = commandId,
        tenantId = tenantId,
        actorId = 0L,
        requestedAt = requestedAt,
    )

    /**
     * 建档（EC1）——**必须**带一位联系人（R11，增量二）。于是每个 `register()` 都会：
     * 多落一行 `t_guardian_contact`（号码 [TEST_GUARDIAN_PHONE]）、多消耗一个联系人序号、
     * 多推一条 `GuardianContactAddedEvt`。本文件所有行数 / 计数器 / 事件数断言都要
     * 把这条"建档必带"算进去——否则它们会以"联系人凭空多了一条"的形式失败。
     */
    private fun register(name: String, tenantId: Long = tenantA): Long =
        registerWith(name, testGuardians, tenantId = tenantId).studentId

    /** 建档并拿到**完整回执**（增量二要断言 `guardians` 摘要与 `eventTypes`）。 */
    private fun registerWith(
        name: String,
        guardians: List<NewGuardianContact>,
        commandId: UUID = UUID.randomUUID(),
        tenantId: Long = tenantA,
    ): RegisterStudentResult = asTenant(tenantId) {
        studentCommands.handle(
            RegisterStudentCmd(
                meta = metaOf(commandId, tenantId),
                name = name,
                birthDate = LocalDate.of(2020, 3, 1),
                guardians = guardians,
            ),
        )
    }

    private fun add(
        studentId: Long,
        name: String? = null,
        phone: String,
        relation: String? = null,
        tenantId: Long = tenantA,
        commandId: UUID = UUID.randomUUID(),
    ): AddGuardianContactResult = asTenant(tenantId) {
        guardianCommands.handle(
            AddGuardianContactCmd(
                meta = metaOf(commandId, tenantId),
                studentId = studentId,
                name = name,
                phone = phone,
                relation = relation,
            ),
        )
    }

    private fun remove(contactId: Long, tenantId: Long = tenantA) = asTenant(tenantId) {
        guardianCommands.handle(RemoveGuardianContactCmd(meta = metaOf(UUID.randomUUID(), tenantId), contactId = contactId))
    }

    private fun guardianRows(): Long = MySqlTestSupport.count(dataSource, "t_guardian_contact_$tenantA")

    private fun studentRows(): Long = MySqlTestSupport.count(dataSource, "t_student_$tenantA")

    /** 一行联系人的**关键列**：`姓名|号码|关系|opt_deleted`（一条断言覆盖整行）。 */
    private fun guardianRow(tenantId: Long, contactId: Long): String? =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT CONCAT_WS('|', COALESCE(name, 'null'), phone, COALESCE(relation, 'null'), opt_deleted) " +
                "FROM t_guardian_contact_$tenantId WHERE id = $contactId",
        ).firstOrNull()

    private fun counterValue(): Int =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT next_val FROM p_seq_counter WHERE name = 'enrollment:guardian:$tenantA'",
        ).single().toInt()

    private fun counterRowOrZero(): Int =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT next_val FROM p_seq_counter WHERE name = 'enrollment:guardian:$tenantA'",
        ).firstOrNull()?.toInt() ?: 0

    private fun insertRawGuardianRow(id: Long, studentId: Long, phone: String) {
        MySqlTestSupport.execute(
            dataSource,
            "INSERT INTO t_guardian_contact_$tenantA " +
                "(id, tenant_id, student_id, name, phone, relation, " +
                "opt_created_at, opt_modified_at, opt_version, opt_deleted) " +
                "VALUES ($id, $tenantA, $studentId, NULL, '$phone', NULL, 0, 0, 0, 0)",
        )
    }

    private fun outboxPayloads(eventType: String): List<String> =
        MySqlTestSupport.queryStrings(
            dataSource,
            "SELECT payload FROM t_outbox_event_$tenantA WHERE event_type = '$eventType'",
        )

    private fun outboxTables(): List<String> =
        TestTables.templatesWithClones(TestTables.OUTBOX_TENANT_TEMPLATES, TestTables.enrollmentTenantIds())
}
