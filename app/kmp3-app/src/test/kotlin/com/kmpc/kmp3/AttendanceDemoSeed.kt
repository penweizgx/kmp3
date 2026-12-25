package com.kmpc.kmp3

import com.kmpc.kmp3.support.AttendanceHttpWorld
import com.kmpc.kmp3.support.AttendanceSeedCleanupPolicy
import com.kmpc.kmp3.support.AttendanceSeedTenant
import com.kmpc.kmp3.support.expectStatus
import com.kmpc.kmp3.support.jsonInt
import com.kmpc.kmp3.support.jsonList
import com.kmpc.platform.testing.MySqlTestSupport
import java.nio.file.Files
import java.nio.file.Path
import javax.sql.DataSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc

/**
 * 浏览器联调用的持久化演示种子（不清理现场，默认跳过，需 `ATTENDANCE_SEED=true` 触发）。
 * 通过 [DynamicPropertySource] 使用独立租户号段（9080001~9089999），支持幂等重建；
 * 触发命令与落库内容见 `docs/backend/design-notes/platform-and-app.md` §4.2。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AttendanceDemoSeed {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var dataSource: DataSource

    @Test
    fun `落库考勤 D2 演示租户`() {
        Assumptions.assumeTrue(
            TRIGGERED,
            "演示种子默认不执行：设置 ATTENDANCE_SEED=true 后再跑本类（见类注释）。",
        )

        val world = AttendanceHttpWorld(mockMvc, dataSource)
        purgePreviousSeed(world)

        world.provision(
            tenantName = SEED_TENANT_NAME,
            campusName = SEED_CAMPUS_NAME,
            otherCampusName = SEED_OTHER_CAMPUS_NAME,
            clazzDisplayName = SEED_CLAZZ_NAME,
            studentNames = SEED_STUDENT_NAMES,
            operatorPhone = OPERATOR_PHONE,
            campusAdminPhone = CAMPUS_ADMIN_PHONE,
            noPermissionPhone = NO_PERMISSION_PHONE,
            password = SEED_PASSWORD,
        )

        // 演示日事实：今天 2 人到校（可测取消/修正），上一应考勤日 1 人补录（可测补录/撤销）。
        world.change(world.studentIds[0], "SIGN_IN", remark = "演示：今日已到校").expectStatus(200)
        world.change(world.studentIds[1], "SIGN_IN", remark = "演示：今日已到校").expectStatus(200)
        world.change(
            world.studentIds[2],
            "SUPPLEMENT",
            reason = "演示：补录上一应考勤日到校",
            date = world.pastAttendanceDay,
        ).expectStatus(200)

        // 落完立刻用 HTTP 自检：名册里今天必须是"2 到校 + 3 待签到"，否则演示会误导前端。
        val roster = world.roster().expectStatus(200)
        val items = roster.jsonList("$.data.items")
        assertEquals(SEED_STUDENT_NAMES.size, items.size, "名册人数应与种子学生数一致")
        assertEquals(2, roster.jsonInt("$.data.summary.presentCount"))
        assertEquals(3, roster.jsonInt("$.data.summary.pendingCount"))

        val report = buildString {
            appendLine("[ATTENDANCE-SEED] 考勤 D2 演示数据已落库（kmp5，保留号段，可重复执行）")
            appendLine("tenantName = $SEED_TENANT_NAME")
            appendLine("tenantId = ${world.tenantId}")
            appendLine("campusId = ${world.campusId}")
            appendLine("otherCampusId = ${world.otherCampusId}")
            appendLine("clazzId = ${world.clazzId}")
            appendLine("termId = ${world.termId}")
            appendLine("campusAdminEmployeeId = ${world.campusAdminEmployeeId}")
            appendLine("studentIds = ${world.studentIds.joinToString(",")}")
            appendLine("today = ${world.today}")
            appendLine("pastAttendanceDay = ${world.pastAttendanceDay}")
            appendLine("loginPhone = $CAMPUS_ADMIN_PHONE")
            appendLine("loginPassword = $SEED_PASSWORD")
            appendLine("operatorPhone = $OPERATOR_PHONE")
            appendLine("noPermissionPhone = $NO_PERMISSION_PHONE")
            appendLine("frontendLogin = 打开 http://localhost:5999 → 用 loginPhone/loginPassword 登录 → 考勤日页（默认今日）")
        }
        print(report)
        val file = Path.of("build", "attendance-demo-seed.txt").toAbsolutePath()
        Files.createDirectories(file.parent)
        Files.writeString(file, report)
        println("[ATTENDANCE-SEED] 上述信息已写入 $file")
    }

    /**
     * 清掉上一次的演示现场。
     *
     * 顺序与 [AttendanceHttpWorld.cleanup] 一致：先删分表（否则 200ms 的发件箱投递器会读到不存在的分表刷 ERROR），
     * 再删平台行、入驻案、账号（先 `p_platform_operator` 再 `p_account`）、最后按租户收窄删序号计数器。
     */
    private fun purgePreviousSeed(world: AttendanceHttpWorld) {
        val tenants = dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT id, name, creator_account_id FROM p_tenant WHERE name = ?").use { query ->
                query.setString(1, SEED_TENANT_NAME)
                query.executeQuery().use { rows -> buildList {
                    while (rows.next()) add(AttendanceSeedTenant(rows.getLong(1), rows.getString(2), rows.getLong(3)))
                } }
            }
        }
        if (tenants.isEmpty()) return
        val phones = listOf(OPERATOR_PHONE, CAMPUS_ADMIN_PHONE, NO_PERMISSION_PHONE)
        val accounts = dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT id, phone FROM p_account WHERE phone IN (?,?,?)").use { query ->
                phones.forEachIndexed { index, phone -> query.setString(index + 1, phone) }
                query.executeQuery().use { rows -> buildMap {
                    while (rows.next()) put(rows.getString(2), rows.getLong(1))
                } }
            }
        }
        val accountIds = accounts.values.toSet()
        fun tenantUsage(sql: String): Set<Long> = if (accountIds.isEmpty()) emptySet() else {
            dataSource.connection.use { connection ->
                connection.prepareStatement(sql.replace(":accounts", accountIds.joinToString(",") { "?" })).use { query ->
                    accountIds.forEachIndexed { index, id -> query.setLong(index + 1, id) }
                    query.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getLong(1)) } }
                }
            }
        }
        val linked = tenantUsage("SELECT tenant_id FROM p_employee_account_link WHERE account_id IN (:accounts)")
        val owned = tenantUsage("SELECT id FROM p_tenant WHERE creator_account_id IN (:accounts)")
        AttendanceSeedCleanupPolicy.clean(tenants, SEED_TENANT_NAME, accounts[OPERATOR_PHONE], accountIds, linked, owned) { tenantIds ->
            val caseIds = MySqlTestSupport.queryStrings(dataSource,
                "SELECT id FROM p_onboarding_case WHERE tenant_id IN (${tenantIds.joinToString(",")})").map(String::toLong)
            world.cleanupTenants(tenantIds)
            world.cleanupCases(caseIds)
            world.cleanupAccounts(phones)
            world.cleanupSequences(tenantIds)
            println("[ATTENDANCE-SEED] 已清理经号段与归属核验的演示租户 $tenantIds")
        }
    }

    companion object {
        /** 演示租户口令：仅用于本机联调，不是任何环境的真实凭据。 */
        const val SEED_PASSWORD = "Kmp3@2026"
        const val SEED_TENANT_NAME = "考勤 D2 演示租户"
        const val SEED_CAMPUS_NAME = "演示主校区"
        const val SEED_OTHER_CAMPUS_NAME = "演示分校区"
        const val SEED_CLAZZ_NAME = "太阳班"
        val SEED_STUDENT_NAMES = listOf("王小明", "李思远", "张可欣", "陈子墨", "赵一诺")

        /** 保留号段 1399999xxxx 内固定的演示手机号（不随机，方便反复登录）。 */
        const val OPERATOR_PHONE = "13999990800"
        const val CAMPUS_ADMIN_PHONE = "13999990801"
        const val NO_PERMISSION_PHONE = "13999990802"

        private val TRIGGERED =
            System.getenv("ATTENDANCE_SEED") == "true" || System.getProperty("attendance.seed") == "true"

        @JvmStatic
        @DynamicPropertySource
        fun seedSequence(registry: DynamicPropertyRegistry) {
            registry.add("kmpc.tenant.sequence.counter-name") { "platform-tenant:tenant-id-attendance-seed" }
            registry.add("kmpc.tenant.sequence.start-code") { AttendanceSeedCleanupPolicy.FIRST_TENANT }
            registry.add("kmpc.tenant.sequence.max-code") { AttendanceSeedCleanupPolicy.LAST_TENANT }
        }
    }
}
