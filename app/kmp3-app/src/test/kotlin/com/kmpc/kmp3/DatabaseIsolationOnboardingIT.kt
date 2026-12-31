package com.kmpc.kmp3

import com.jayway.jsonpath.JsonPath
import com.kmpc.platform.outbox.OutboxDispatcher
import java.sql.Connection
import java.sql.DriverManager
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post

@SpringBootTest(properties = [
    "spring.sql.init.mode=never",
    "kmpc.persistence.database-isolation.enabled=true",
    "kmpc.persistence.database-isolation.auto-migrate-tenants-on-startup=false",
    "kmpc.persistence.database-isolation.platform-database=kmp_platform_test_9299301",
    "spring.datasource.druid.initial-size=1",
    "spring.datasource.druid.min-idle=1",
    "spring.datasource.druid.max-active=1",
    "spring.datasource.druid.max-wait=1500",
    "kmpc.tenant.sequence.start-code=9299301",
    "kmpc.tenant.sequence.max-code=9299399",
    "kmpc.outbox.dispatch.enabled=false",
    "kmpc.outbox.dispatch.base-backoff=0",
    "kmp.calendar.v2.enabled=true",
    "kmp.calendar.national-publication.enabled=true",
])
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatabaseIsolationOnboardingIT {
    @Autowired
    private lateinit var mockMvc: MockMvc

    @Autowired
    private lateinit var dispatcher: OutboxDispatcher

    @Autowired
    @Qualifier("platformJdbcTemplate")
    private lateinit var platform: JdbcTemplate

    @Value("\${spring.datasource.url}")
    private lateinit var primaryUrl: String

    @Value("\${spring.datasource.username}")
    private lateinit var username: String

    @Value("\${spring.datasource.password}")
    private lateinit var password: String

    private val databases = mutableListOf<Pair<String, String>>()
    private var nextPhoneSuffix = 9200

    @Test
    fun `单连接池完成开户、租户鉴权与物理库隔离`() {
        assertEquals("UP", request("/actuator/health").expect(200).text("$.status"))
        val operator = registerAccount(platformOperator = true)
        val tenantId = openTenant(operator, "单池机构", primaryUrl)
        val campusId = assertTenantDatabase(operator, tenantId, primaryUrl, "单池机构")
        assertNationalPublicationInvalidatesPreview(operator, tenantId, campusId)
        assertResignationImmediatelyDeniesAccess(operator, tenantId, campusId)
    }

    @Test
    fun `指定第二台 MySQL 后开户、投递和租户请求都路由到该实例`() {
        assumeTrue(secondaryUrl != null, "配置 KMPC_TEST_SECOND_MYSQL_URL 以验证独立 MySQL 实例")
        val mysql = checkNotNull(secondaryUrl)
        val operator = registerAccount(platformOperator = true)
        val tenantId = openTenant(operator, "第二实例机构", mysql, "secondary")
        assertTenantDatabase(operator, tenantId, mysql, "第二实例机构")
        assertFalse(databaseExists(primaryUrl, "kmp_tenant_$tenantId"), "租户库只能创建在登记指定的实例")
        assertFalse(databaseExists(mysql, PLATFORM_DB), "第二台实例上的租户请求不需要平台库副本")
    }

    private fun registerAccount(platformOperator: Boolean = false): TestAccount {
        val phone = "1399999${nextPhoneSuffix++}"
        val joined = request(
            "/api/auth/register",
            body = """{"phone":"$phone","verificationCode":"000000","password":"$TEST_PASSWORD"}""",
        ).expect(200)
        val account = joined.text("$.data.accountId").toLong()
        if (platformOperator) {
            val now = System.currentTimeMillis()
            platform.update(
                """
                insert into p_platform_operator
                  (id, account_id, role_code, enabled, granted_at, opt_created_at, opt_modified_at, opt_version, opt_deleted)
                values (?, ?, 'platform-admin', b'1', UTC_TIMESTAMP(), ?, ?, 0, 0)
                """.trimIndent(),
                account, account, now, now,
            )
        }
        val login = request("/api/auth/login", body = """{"phone":"$phone","password":"$TEST_PASSWORD"}""").expect(200)
        return TestAccount(account, phone, login.text("$.data.accessToken"))
    }

    private fun openTenant(operator: TestAccount, name: String, url: String, key: String? = null): Long {
        val body = if (key == null) """{"name":"$name"}""" else """{"name":"$name","instanceKey":"$key"}"""
        val result = request("/api/onboarding", operator.token, body = body).expect(201)
        val tenantId = result.text("$.data.tenantId").toLong()
        require(tenantId in 9299301L..9299399L)
        databases += url to "kmp_tenant_$tenantId"
        val expectedKey = key ?: if (secondaryUrl == null) "default" else "primary"
        assertEquals(expectedKey, platform.queryForObject("select instance_key from p_tenant where id = ?", String::class.java, tenantId))

        repeat(12) {
            dispatcher.dispatchPending()
            if (platform.queryForObject("select status from p_tenant where id = ?", String::class.java, tenantId) == "ACTIVE") {
                return tenantId
            }
        }
        val onboarding = request("/api/onboarding/${result.text("$.data.caseId")}", operator.token).expect(200)
        error("租户 $tenantId 未激活，入驻案：${onboarding.contentAsString}")
    }

    private fun assertTenantDatabase(operator: TestAccount, tenantId: Long, url: String, name: String): Long {
        platform.update("update p_platform_operator set enabled = b'0' where account_id = ?", operator.account)
        val me = request("/api/identity/me", operator.token, tenantId).expect(200)
        assertEquals("false", me.text("$.data.platformAdmin"))
        request("/api/staffing/employees", operator.token, tenantId).expect(200)
        val campus = request(
            "/api/org/nodes/campuses", operator.token, tenantId,
            """{"name":"联调校区","stage":"KINDERGARTEN"}""",
        ).expect(200)

        val tenantDatabase = "kmp_tenant_$tenantId"
        val platformTables = tables(primaryUrl, PLATFORM_DB)
        val tenantTables = tables(url, tenantDatabase)
        assertTrue("flyway_schema_history" in platformTables, platformTables.toString())
        assertTrue("flyway_schema_history" in tenantTables, tenantTables.toString())
        val platformBusinessTables = platformTables.filterNot { it == "flyway_schema_history" }
        val tenantBusinessTables = tenantTables.filterNot { it == "flyway_schema_history" }
        assertTrue("p_employee_account_link" in platformBusinessTables && platformBusinessTables.all { it.startsWith("p_") }, platformTables.toString())
        assertTrue(setOf("t_employee", "t_org_node", "t_seq_counter", "t_outbox_event").all { it in tenantBusinessTables })
        assertTrue(tenantBusinessTables.all { it.startsWith("t_") && !it.endsWith("_$tenantId") }, tenantTables.toString())
        connect(url).use { connection ->
            connection.catalog = tenantDatabase
            connection.createStatement().use { statement ->
                statement.executeQuery("select node_name from t_org_node where org_node_type = 'HQ'").use { rows ->
                    assertTrue(rows.next())
                    assertEquals(name, rows.getString(1))
                    assertFalse(rows.next())
                }
                statement.executeQuery("select count(*) from t_employee").use { rows ->
                    assertTrue(rows.next())
                    assertEquals(1, rows.getInt(1))
                }
            }
        }
        return campus.text("$.data.aggregateId").toLong()
    }

    private fun assertNationalPublicationInvalidatesPreview(operator: TestAccount, tenantId: Long, campusId: Long) {
        val year = 9876
        val date = "$year-01-01"
        val campusChanges = "/api/org/calendar/v2/campuses/$campusId/changes"
        val preview = request(
            "$campusChanges/preview", operator.token, tenantId,
            """{"action":"SET","selection":{"dates":["$date"]},"definition":{"type":"WINTER_BREAK"}}""",
        ).expect(200)
        val previewToken = preview.text("$.data.previewToken")
        platform.update("update p_platform_operator set enabled = b'1' where account_id = ?", operator.account)
        val nationalYear = "/api/platform/calendar/national/years/$year"
        request(
            "$nationalYear/draft", operator.token,
            body = """{"expectedRevision":null,"days":[{"date":"$date","type":"NATIONAL_MAKEUP_WORKDAY","holidayName":"联调补班"}]}""",
        ).expect(200)
        val publication = request(
            "$nationalYear/publication/preview", operator.token, body = """{"expectedRevision":"1"}""",
        ).expect(200)
        val publicationToken = publication.text("$.data.previewToken")
        request(
            "$nationalYear/publication/confirm", operator.token,
            body = """{"previewToken":"$publicationToken","publishConfirmed":true}""",
        ).expect(200)
        assertEquals("PENDING", platform.queryForObject(
            "select status from p_outbox_event where event_type = 'NationalCalendarYearPublishedEvt'",
            String::class.java,
        ))

        platform.update("update p_platform_operator set enabled = b'0' where account_id = ?", operator.account)
        val stale = request(
            "$campusChanges/confirm", operator.token, tenantId,
            """{"previewToken":"$previewToken","overwriteConfirmed":true}""",
        ).expect(400)
        assertEquals("PREVIEW_STALE", stale.text("$.data.reason"))
    }

    private fun assertResignationImmediatelyDeniesAccess(operator: TestAccount, tenantId: Long, campusId: Long) {
        val account = registerAccount()
        val employees = "/api/staffing/employees"
        val employeeId = request(
            employees, operator.token, tenantId,
            """{"name":"离职联调","phone":"${account.phone}","unitId":"$campusId"}""",
        ).expect(200).text("$.data.aggregateId")
        request("$employees/$employeeId/account-link", operator.token, tenantId, "{}").expect(200)
        request("/api/identity/me", account.token, tenantId).expect(200)
        request("$employees/$employeeId/resign", operator.token, tenantId, "{}").expect(200)

        fun linkStatus(): String? = platform.queryForObject(
            "select status from p_employee_account_link where tenant_id = ? and account_id = ?",
            String::class.java, tenantId, account.account,
        )
        assertEquals("ACTIVE", linkStatus(), "投递关闭时平台关联尚未撤销")
        val rejected = request("/api/identity/me", account.token, tenantId).expect(400)
        assertEquals("10005", rejected.text("$.code"))
        repeat(6) {
            dispatcher.dispatchPending()
            if (linkStatus() == "REVOKED") return
        }
        assertEquals("REVOKED", linkStatus())
    }

    @AfterAll
    fun cleanDatabases() {
        for ((url, database) in databases) {
            require(TEST_TENANT_DATABASE.matches(database))
            drop(url, database)
        }
        drop(primaryUrl, PLATFORM_DB)
    }

    private fun tables(url: String, database: String): List<String> = connect(url).use { connection ->
        connection.metaData.getTables(database, null, "%", arrayOf("TABLE")).use { rows ->
            buildList { while (rows.next()) add(rows.getString("TABLE_NAME")) }
        }
    }

    private fun databaseExists(url: String, database: String): Boolean = connect(url).use { connection ->
        connection.metaData.catalogs.use { rows ->
            generateSequence { if (rows.next()) rows.getString(1) else null }.any { it == database }
        }
    }

    private fun drop(url: String, database: String) = connect(url).use { connection ->
        connection.createStatement().use { it.executeUpdate("DROP DATABASE IF EXISTS `$database`") }
    }

    private fun connect(url: String): Connection {
        val authority = url.removePrefix("jdbc:mysql://").substringBefore('?').substringBefore('/')
        val settings = url.substringAfter('?', "")
        return DriverManager.getConnection("jdbc:mysql://$authority/information_schema?$settings", username, password)
    }

    private fun request(
        path: String,
        token: String? = null,
        tenant: Long? = null,
        body: String? = null,
    ): MockHttpServletResponse {
        val request = if (body == null) get(path) else post(path).contentType(MediaType.APPLICATION_JSON).content(body)
        if (token != null) request.header("Authorization", "Bearer $token")
        if (tenant != null) request.header("X-Tenant-Id", tenant)
        return mockMvc.perform(request).andReturn().response
    }

    private fun MockHttpServletResponse.expect(expected: Int): MockHttpServletResponse = apply {
        assertEquals(expected, status, contentAsString)
    }

    private fun MockHttpServletResponse.text(path: String): String =
        JsonPath.read<Any>(contentAsString, path).toString()

    private data class TestAccount(val account: Long, val phone: String, val token: String)

    companion object {
        private const val PLATFORM_DB = "kmp_platform_test_9299301"
        private const val TEST_PASSWORD = "kmp3-it-pass-000"
        private val TEST_TENANT_DATABASE = Regex("kmp_tenant_92993(?:0[1-9]|[1-9][0-9])")
        private val secondaryUrl = System.getenv("KMPC_TEST_SECOND_MYSQL_URL")?.takeIf(String::isNotBlank)

        @JvmStatic
        @DynamicPropertySource
        fun instances(registry: DynamicPropertyRegistry) {
            val secondary = secondaryUrl ?: return
            val prefix = "kmpc.persistence.database-isolation"
            registry.add("$prefix.platform-instance") { "primary" }
            registry.add("$prefix.default-tenant-instance") { "primary" }
            registry.add("$prefix.instances.primary.url") { "\${spring.datasource.url}" }
            registry.add("$prefix.instances.secondary.url") { secondary }
            for (instance in listOf("primary", "secondary")) {
                registry.add("$prefix.instances.$instance.username") { "\${spring.datasource.username}" }
                registry.add("$prefix.instances.$instance.password") { "\${spring.datasource.password}" }
            }
        }
    }
}
