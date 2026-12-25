package com.kmpc.enrollment.it

import com.kmpc.contracts.response.ErrorCode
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
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import java.time.Clock
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * api 层端到端测试：HTTP → EC2/EC3/EC4 命令 → 分表（端点 49 / 50 / 51）。
 *
 * 这一层证明的是**接线与对外形状**，不是业务规则（后者由 `ClazzMembershipTest` 与
 * `MembershipIntegrationTest` 覆盖）：
 * 1. 控制器把请求翻译成命令：`commandId` 从请求体进来、租户从上下文进来、
 *    路径上的 `membershipId` 进命令的两个锚点之一；
 * 2. 返回体就是 `docs/API.md` §3.10 写的那个：`{code,data,msg}` 外壳、
 *    `membershipId` 等 `Long` **序列化成字符串**、`validTo` 开放态是 `null`；
 * 3. 请求里的 `Long` 允许以字符串提交（契约全局约定：前端可照抄示例里的引号写法）；
 * 4. 用户能修的错都是 `400 + 错误码`（不是 500、也不是 404）：`20002` / `50001` /
 *    `50002` / `50003` / `50004` / `90001` 各自对应契约里的守卫。
 * 5. ⚠️ **两个幂等语义不同**：端点 50 重放返回首次回执；端点 51 对已闭合关系一律
 *    `50004`（终态检查在幂等块外，Q4 派生要求）——这里在 HTTP 层把它钉住。
 *
 * 租户上下文与鉴权边界同 `StudentApiTest`（`TenantContext.runWith` 建立上下文；
 * `@PreAuthorize` 由组合根的 `@EnableMethodSecurity` 生效，本模块刻意不引 security starter）。
 */
@SpringBootTest(classes = [MembershipApiTest.TestApplication::class])
@AutoConfigureMockMvc
class MembershipApiTest {

    @SpringBootApplication
    @EntityScan("com.kmpc")
    @org.springframework.context.annotation.Import(AttendanceTransferTestConfiguration::class)
    class TestApplication {

        /** 固定时钟：`validFrom` 的在读期断言要可复现。 */
        @Bean
        fun itClock(): Clock = Clock.fixed(Instant.parse("2026-10-10T00:00:00Z"), ZoneOffset.UTC)

        /** 班级查询端口替身（S2 起是必需外部依赖，理由见 `StudentApiTest`）。 */
        @Bean
        fun itClazzQueryPort(): InMemoryClazzQueryPort = InMemoryClazzQueryPort()
    }

    @Autowired private lateinit var dataSource: DataSource

    @Autowired private lateinit var mockMvc: MockMvc

    @Autowired private lateinit var clazzes: InMemoryClazzQueryPort

    private val tenantA: Long = TestTenants.ENROLLMENT_A

    private val clazzA: Long = 7401002L

    private val clazzB: Long = 7401003L

    private val campusId: Long = 7401001L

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
        clazzes.clear()
    }

    @AfterEach
    fun assertTemplatesEmpty() {
        TenantContext.clear()
        MySqlTestSupport.assertTemplatesEmpty(dataSource, TestTables.ENROLLMENT_TEMPLATES)
        MySqlTestSupport.deleteAll(dataSource, outboxTables())
        MySqlTestSupport.deleteAll(dataSource, listOf(TestTables.TENANT_HINT, TestTables.PLATFORM_OUTBOX))
    }

    @Test
    fun `入班返回回执形状 班名取显示名 Long 一律字符串`() {
        TenantContext.runWith(tenantA) {
            clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班", displayName = "2026秋·太阳班")
            val studentId = register("小明")

            // 请求里的 Long 用**字符串**（契约允许，前端照抄 §3.10 的示例写法）
            mockMvc.post("/api/enrollment/clazz-memberships") {
                contentType = MediaType.APPLICATION_JSON
                content =
                    """{"studentId":"$studentId","clazzId":"$clazzA","membershipType":"PRIMARY",""" +
                        """"validFrom":"2026-09-01","commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                jsonPath("$.data.membershipId") { value("900080100001") }
                jsonPath("$.data.studentId") { value("$studentId") }
                jsonPath("$.data.clazzId") { value("$clazzA") }
                jsonPath("$.data.clazzName") { value("2026秋·太阳班") }
                jsonPath("$.data.campusId") { value("$campusId") }
                jsonPath("$.data.membershipType") { value("PRIMARY") }
                jsonPath("$.data.validFrom") { value("2026-09-01") }
                // 开放态：结束日必须是 null（不是空串、不是 9999-12-31 哨兵）
                jsonPath("$.data.validTo") { doesNotExist() }
                jsonPath("$.data.version") { value(0) }
                jsonPath("$.data.eventTypes[0]") { value("ClazzMembershipOpenedEvt") }
            }
        }
    }

    @Test
    fun `班级不存在 20002 已结班 90001`() {
        TenantContext.runWith(tenantA) {
            val studentId = register("小明")
            clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")

            // 班级快照取不到 ⇒ 复用 org 的 20002（同一事实对前端必须是同一个码）
            postAssign(studentId, clazzId = 7409999L)
                .andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(ErrorCode.CLAZZ_NOT_FOUND.code) }
                }

            clazzes.closeClazz(clazzA)
            postAssign(studentId, clazzId = clazzA)
                .andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
                }
        }
    }

    @Test
    fun `学生不存在或已离校 50001 主班冲突 50003`() {
        TenantContext.runWith(tenantA) {
            clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")

            // 学籍不存在 ⇒ 50001
            postAssign(studentId = 9_000_801_000_999L, clazzId = clazzA)
                .andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(ErrorCode.STUDENT_NOT_FOUND.code) }
                }

            // 已离校（LEFT）不得新入班：契约把"不存在"与"已离校"合并成同一个 50001
            // （学籍号由服务端发号，故先走建档端点再裸 SQL 置 LEFT——不要手写 id：编号是
            //  `<tenantId><5 位序号>`，乱写会被 `StudentNumbering` 判非法 90008）
            val leftId = register("已离校")
            markLeft(tenantA, leftId)
            postAssign(studentId = leftId, clazzId = clazzA)
                .andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(ErrorCode.STUDENT_NOT_FOUND.code) }
                }

            // 同一学生同时段再来一条主班：50003
            val studentId = register("小明")
            postAssign(studentId, clazzId = clazzA).andExpect { status { isOk() } }
            clazzes.putClazz(clazzId = 7401003L, campusId = campusId, name = "月亮班")
            postAssign(studentId, clazzId = 7401003L)
                .andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(ErrorCode.PRIMARY_MEMBERSHIP_CONFLICT.code) }
                }
        }
    }

    @Test
    fun `validFrom 早于在读期 400 加 90001`() {
        TenantContext.runWith(tenantA) {
            clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
            val studentId = register("小明")

            mockMvc.post("/api/enrollment/clazz-memberships") {
                contentType = MediaType.APPLICATION_JSON
                content =
                    """{"studentId":"$studentId","clazzId":"$clazzA","membershipType":"PRIMARY",""" +
                        """"validFrom":"2026-08-31","commandId":"${UUID.randomUUID()}"}"""
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value(ErrorCode.PARAM_INVALID.code) }
            }
        }
    }

    @Test
    fun `同一 commandId 重复提交返回同一条归属 不重复发号`() {
        TenantContext.runWith(tenantA) {
            clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
            val studentId = register("小明")
            val commandId = UUID.randomUUID()

            repeat(2) {
                mockMvc.post("/api/enrollment/clazz-memberships") {
                    contentType = MediaType.APPLICATION_JSON
                    content =
                        """{"studentId":"$studentId","clazzId":"$clazzA","membershipType":"PRIMARY",""" +
                            """"validFrom":"2026-09-01","commandId":"$commandId"}"""
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.data.membershipId") { value("900080100001") }
                }
            }
        }
    }

    // ── 端点 50：调班 ────────────────────────────────────────────────────

    @Test
    fun `调班返回回执形状 源结束日为生效日减一天 Long 一律字符串`() {
        TenantContext.runWith(tenantA) {
            clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
            clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "月亮班")
            val studentId = register("小明")
            val membershipId = assignAndReadId(studentId, clazzA)

            postTransfer(
                membershipId = membershipId,
                studentId = studentId,
                fromClazzId = clazzA,
                toClazzId = clazzB,
            ).andExpect {
                status { isOk() }
                jsonPath("$.code") { value(0) }
                jsonPath("$.data.sourceMembershipId") { value("$membershipId") }
                jsonPath("$.data.sourceValidTo") { value("2026-09-30") }
                jsonPath("$.data.targetMembershipId") { value("900080100002") }
                jsonPath("$.data.targetValidFrom") { value("2026-10-01") }
                jsonPath("$.data.membershipType") { value("PRIMARY") }
                // 新建行的回执版本是 0（与端点 49 一致；`docs/API.md` 端点 50 的示例写 1 是笔误）
                jsonPath("$.data.version") { value(0) }
                jsonPath("$.data.eventTypes[0]") { value("ClazzMembershipTransferredEvt") }
            }
        }
    }

    @Test
    fun `调班锚点不一致 50002 源已闭合 50004`() {
        TenantContext.runWith(tenantA) {
            clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
            clazzes.putClazz(clazzId = clazzB, campusId = campusId, name = "月亮班")
            val studentId = register("小明")
            val membershipId = assignAndReadId(studentId, clazzA)

            // 路径上的归属确实是该学生的，但请求体里的 fromClazzId 指的是另一个班 ⇒ 50002
            postTransfer(membershipId, studentId, fromClazzId = clazzB, toClazzId = clazzA)
                .andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(ErrorCode.CLAZZ_MEMBERSHIP_NOT_FOUND.code) }
                }

            // 先合法移出（关掉源关系），再调班 ⇒ 源已闭合 ⇒ 50004
            postRemove(membershipId).andExpect { status { isOk() } }
            postTransfer(membershipId, studentId, fromClazzId = clazzA, toClazzId = clazzB)
                .andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(ErrorCode.MEMBERSHIP_ALREADY_CLOSED.code) }
                }
        }
    }

    // ── 端点 51：移出 ────────────────────────────────────────────────────

    @Test
    fun `移出返回业务结束日与操作日 已闭合重复提交 400 加 50004`() {
        TenantContext.runWith(tenantA) {
            clazzes.putClazz(clazzId = clazzA, campusId = campusId, name = "太阳班")
            val studentId = register("小明")
            val membershipId = assignAndReadId(studentId, clazzA)
            val commandId = UUID.randomUUID()

            postRemove(membershipId, validTo = "2026-12-31", commandId = commandId)
                .andExpect {
                    status { isOk() }
                    jsonPath("$.code") { value(0) }
                    jsonPath("$.data.membershipId") { value("$membershipId") }
                    jsonPath("$.data.validTo") { value("2026-12-31") }
                    // 业务今天固定 2026-10-10（TestApplication 的 itClock）
                    jsonPath("$.data.closeDate") { value("2026-10-10") }
                    jsonPath("$.data.version") { value(1) }
                    jsonPath("$.data.eventTypes[0]") { value("ClazzMembershipClosedEvt") }
                }

            // ⚠️ 同一个 commandId 重放也是 400 + 50004（不是返回首次结果）——与端点 50 不同
            postRemove(membershipId, validTo = "2026-12-31", commandId = commandId)
                .andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(ErrorCode.MEMBERSHIP_ALREADY_CLOSED.code) }
                }

            // 换结束日也拒绝，且既有 validTo 不被覆盖
            postRemove(membershipId, validTo = "2026-11-30")
                .andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value(ErrorCode.MEMBERSHIP_ALREADY_CLOSED.code) }
                }

            val rows = MySqlTestSupport.queryStrings(
                dataSource,
                "SELECT valid_to FROM t_clazz_membership_$tenantA WHERE id = $membershipId",
            )
            kotlin.test.assertEquals(listOf("2026-12-31"), rows)
        }
    }

    // ── 端点 55

    @Test
    fun `到期收口逐条回候选 dryRun 不写库 真跑之后写入班级结束日`() {
        TenantContext.runWith(tenantA) {
            // 班级结束学期已设定：结束日 2027-02-05
            clazzes.putClazz(
                clazzId = clazzA,
                campusId = campusId,
                name = "太阳班",
                endTermId = 9_000_000_200L,
                effectiveFromDate = LocalDate.of(2026, 9, 1),
                effectiveToDate = LocalDate.of(2027, 2, 5),
            )
            val studentId = register("小明")
            val membershipId = assignAndReadId(studentId, clazzA)

            // dryRun：只回候选集，一行都不写
            postExpire(asOfDate = "2027-03-01", dryRun = true)
                .andExpect {
                    status { isOk() }
                    jsonPath("$.code") { value(0) }
                    jsonPath("$.data.asOfDate") { value("2027-03-01") }
                    jsonPath("$.data.dryRun") { value(true) }
                    jsonPath("$.data.expiredCount") { value(1) }
                    jsonPath("$.data.skippedCount") { value(0) }
                    jsonPath("$.data.expired[0].membershipId") { value("$membershipId") }
                    jsonPath("$.data.expired[0].studentId") { value("$studentId") }
                    jsonPath("$.data.expired[0].clazzId") { value("$clazzA") }
                    jsonPath("$.data.expired[0].validTo") { value("2027-02-05") }
                }
            // dryRun 不得写库：`queryStrings` 读不了 NULL，用 count 判据
            assertEquals(
                1L,
                MySqlTestSupport.count(
                    dataSource,
                    "t_clazz_membership_$tenantA",
                    "id = $membershipId AND valid_to IS NULL",
                ),
                "dryRun 不得写库",
            )

            // 真跑：写上班级生效结束日
            postExpire(asOfDate = "2027-03-01")
                .andExpect {
                    status { isOk() }
                    jsonPath("$.data.dryRun") { value(false) }
                    jsonPath("$.data.expiredCount") { value(1) }
                    jsonPath("$.data.skippedCount") { value(0) }
                    jsonPath("$.data.expired[0].validTo") { value("2027-02-05") }
                }
            assertEquals(
                listOf("2027-02-05"),
                MySqlTestSupport.queryStrings(
                    dataSource,
                    "SELECT valid_to FROM t_clazz_membership_$tenantA WHERE id = $membershipId",
                ),
            )

            // 再跑一次：关系已闭合，候选为空（收口天然幂等）
            postExpire(asOfDate = "2027-03-01")
                .andExpect {
                    status { isOk() }
                    jsonPath("$.data.expiredCount") { value(0) }
                    jsonPath("$.data.skippedCount") { value(0) }
                }
        }
    }

    private fun postExpire(
        asOfDate: String,
        dryRun: Boolean = false,
        limit: Int? = null,
    ) = mockMvc.post("/api/enrollment/clazz-memberships/expire-due") {
        contentType = MediaType.APPLICATION_JSON
        val limitField = limit?.let { """"limit":$it,""" } ?: ""
        content =
            """{"asOfDate":"$asOfDate",$limitField"dryRun":$dryRun,""" +
                """"commandId":"${UUID.randomUUID()}"}"""
    }

    private fun postAssign(studentId: Long, clazzId: Long) = mockMvc.post("/api/enrollment/clazz-memberships") {
        contentType = MediaType.APPLICATION_JSON
        content =
            """{"studentId":$studentId,"clazzId":$clazzId,"membershipType":"PRIMARY",""" +
                """"validFrom":"2026-09-01","commandId":"${UUID.randomUUID()}"}"""
    }

    /** 入班（端点 49）并回读 `membershipId`：调班/移出的路径要拿它来拼。 */
    private fun assignAndReadId(studentId: Long, clazzId: Long): Long {
        var membershipId = 0L
        TenantContext.runWith(tenantA) {
            val body = mockMvc.post("/api/enrollment/clazz-memberships") {
                contentType = MediaType.APPLICATION_JSON
                content =
                    """{"studentId":"$studentId","clazzId":"$clazzId","membershipType":"PRIMARY",""" +
                        """"validFrom":"2026-09-01","commandId":"${UUID.randomUUID()}"}"""
            }.andExpect { status { isOk() } }.andReturn().response.contentAsString
            membershipId = Regex("\"membershipId\":\"(\\d+)\"").find(body)!!.groupValues[1].toLong()
        }
        return membershipId
    }

    private fun postTransfer(
        membershipId: Long,
        studentId: Long,
        fromClazzId: Long,
        toClazzId: Long,
        effectiveFrom: String = "2026-10-01",
        reason: String = "调班",
        commandId: UUID = UUID.randomUUID(),
    ) = mockMvc.post("/api/enrollment/clazz-memberships/$membershipId/transfer") {
        contentType = MediaType.APPLICATION_JSON
        content =
            """{"studentId":"$studentId","fromClazzId":"$fromClazzId","toClazzId":"$toClazzId",""" +
                """"effectiveFrom":"$effectiveFrom","reason":"$reason","commandId":"$commandId"}"""
    }

    private fun postRemove(
        membershipId: Long,
        validTo: String = "2026-12-31",
        reason: String = "移出",
        commandId: UUID = UUID.randomUUID(),
    ) = mockMvc.post("/api/enrollment/clazz-memberships/$membershipId/remove") {
        contentType = MediaType.APPLICATION_JSON
        content = """{"validTo":"$validTo","reason":"$reason","commandId":"$commandId"}"""
    }

    /** 建档（端点 48）：本类只拿它的 `studentId`，建档规则由 `StudentApiTest` 覆盖。 */
    private fun register(name: String): Long {
        var studentId = 0L
        TenantContext.runWith(tenantA) {
            val body = mockMvc.post("/api/enrollment/students") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"name":"$name","birthDate":"2020-03-01",${guardiansJson()},"commandId":"${UUID.randomUUID()}"}"""
            }.andReturn().response.contentAsString
            studentId = Regex("\"studentId\":\"(\\d+)\"").find(body)!!.groupValues[1].toLong()
        }
        return studentId
    }

    /** 把一条真实学籍置为离职态：本类只关心"已离校不得入班"的拒绝路径。 */
    private fun markLeft(tenantId: Long, studentId: Long) {
        MySqlTestSupport.execute(
            dataSource,
            "UPDATE t_student_$tenantId SET status = 'LEFT' WHERE id = $studentId",
        )
    }

    private fun outboxTables(): List<String> =
        TestTables.templatesWithClones(TestTables.OUTBOX_TENANT_TEMPLATES, TestTables.enrollmentTenantIds())
}
