package com.kmpc.accesslog.infrastructure

import com.kmpc.accesslog.application.port.AccessLogIssueSearchCriteria
import com.kmpc.accesslog.domain.AccessLogIssueRecord
import com.kmpc.accesslog.domain.IssueSourceType
import com.kmpc.accesslog.domain.IssueState
import com.kmpc.accesslog.infrastructure.github.GitHubAppIssueClient
import com.kmpc.accesslog.infrastructure.github.GitHubAppProperties
import com.kmpc.accesslog.infrastructure.persistence.JdbcAccessLogIssueRepository
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.springframework.core.io.DefaultResourceLoader
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.Properties
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 真实 MySQL `p_access_log_issue` 集成测试 + GitHub App 客户端本地 HTTP 端到端测试。
 */
class AccessLogIssueJdbcAndHttpIT {

    private lateinit var jdbc: JdbcTemplate
    private lateinit var issueRepository: JdbcAccessLogIssueRepository
    private val runRepo = "penweizgx/kmp3-it-${UUID.randomUUID().toString().take(8)}"

    @BeforeEach
    fun setUp() {
        val props = Properties().apply {
            ClassPathResource("kmp3-test-datasource.properties").inputStream.use { load(it) }
        }
        val url = resolvePlaceholder(props.getProperty("spring.datasource.url"), "DB_URL")
        val username = resolvePlaceholder(props.getProperty("spring.datasource.username"), "DB_USERNAME")
        val password = resolvePlaceholder(props.getProperty("spring.datasource.password"), "DB_PASSWORD")

        val ds = DriverManagerDataSource(url, username, password).apply {
            setDriverClassName("com.mysql.cj.jdbc.Driver")
        }
        // 先用测试基座脚本保证 p_access_log 存在，再连续两次执行真实的 Flyway V007 脚本验证幂等重入
        ResourceDatabasePopulator(ClassPathResource("kmp3-context-schema/access-log-schema.sql")).execute(ds)
        val v007File = java.io.File("../../app/kmp3-app/src/main/resources/db/platform/V007__access_log_issue.sql")
        assertTrue(v007File.isFile, "缺少 Flyway 迁移脚本：${v007File.absolutePath}")
        val v007Resource = org.springframework.core.io.FileSystemResource(v007File)
        ResourceDatabasePopulator(v007Resource).execute(ds)
        ResourceDatabasePopulator(v007Resource).execute(ds)

        jdbc = JdbcTemplate(ds)
        issueRepository = JdbcAccessLogIssueRepository(jdbc)
    }

    @AfterEach
    fun tearDown() {
        jdbc.update("DELETE FROM p_access_log_issue WHERE repo_full_name = ?", runRepo)
    }

    @Test
    fun `JdbcAccessLogIssueRepository 在真实 MySQL 上完成插入、指纹查重、自增计数、状态更新与分页检索`() {
        val now = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val fp = "fp-${UUID.randomUUID().toString().replace("-", "")}"

        val inserted = issueRepository.insert(
            AccessLogIssueRecord(
                sourceType = IssueSourceType.ACCESS_LOG,
                fingerprint = fp,
                accessLogId = 999001L,
                requestId = "req-it-issue-1",
                repoFullName = runRepo,
                issueNumber = 42,
                issueUrl = "https://github.com/$runRepo/issues/42",
                issueTitle = "[HTTP 500] POST /api/students - NullPointerException",
                issueState = IssueState.OPEN,
                issueType = "bug",
                priority = "P0",
                labels = listOf("bug", "P0", "from-access-log"),
                occurrenceCount = 1,
                createdByAccountId = 1001L,
                createdAt = now,
                updatedAt = now,
                lastSyncedAt = now,
            ),
        )
        assertNotNull(inserted.id)

        val matchedOpen = issueRepository.findOpenByFingerprint(fp)
        assertNotNull(matchedOpen)
        assertEquals(42, matchedOpen.issueNumber)
        assertEquals(listOf("bug", "P0", "from-access-log"), matchedOpen.labels)

        val byLog = issueRepository.findLatestByAccessLogId(999001L)
        assertNotNull(byLog)
        assertEquals(inserted.id, byLog.id)

        issueRepository.incrementOccurrence(inserted.id, now.plusSeconds(30))
        assertEquals(2, issueRepository.findById(inserted.id)?.occurrenceCount)

        val searchPage = issueRepository.search(
            AccessLogIssueSearchCriteria(
                sourceType = IssueSourceType.ACCESS_LOG,
                repoFullName = runRepo,
                issueState = IssueState.OPEN,
                keyword = "NullPointerException",
                page = 1,
                size = 10,
            ),
        )
        assertEquals(1L, searchPage.total)
        assertEquals(42, searchPage.items.single().issueNumber)

        issueRepository.updateState(inserted.id, IssueState.CLOSED, "已修复：补充空值判断", now.plusSeconds(60))
        val synced = issueRepository.findById(inserted.id)
        assertNotNull(synced)
        assertEquals(IssueState.CLOSED, synced.issueState)
        assertEquals("已修复：补充空值判断", synced.issueTitle)
        assertNull(issueRepository.findOpenByFingerprint(fp))
    }

    @Test
    fun `GitHubAppIssueClient 端到端完成 Installation Token 缓存复用与创建、评论、查状态`() {
        val tokenCalls = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/app/installations/999/access_tokens") { ex ->
            tokenCalls.incrementAndGet()
            val auth = ex.requestHeaders.getFirst("Authorization").orEmpty()
            assertTrue(auth.startsWith("Bearer "))
            assertEquals(3, auth.removePrefix("Bearer ").split('.').size)
            val body = """{"token":"ghs_test_cached_token","expires_at":"2099-01-01T00:00:00Z"}"""
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(201, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/repos/penweizgx/kmp3/issues") { ex ->
            val auth = ex.requestHeaders.getFirst("Authorization")
            assertEquals("Bearer ghs_test_cached_token", auth)
            val path = ex.requestURI.path
            val (status, resp) = when {
                ex.requestMethod == "POST" && path == "/repos/penweizgx/kmp3/issues" ->
                    201 to """{"number":128,"html_url":"https://github.com/penweizgx/kmp3/issues/128","state":"open","title":"测试建单"}"""
                ex.requestMethod == "POST" && path == "/repos/penweizgx/kmp3/issues/128/comments" ->
                    201 to """{"id":555}"""
                ex.requestMethod == "GET" && path == "/repos/penweizgx/kmp3/issues/128" ->
                    200 to """{"number":128,"html_url":"https://github.com/penweizgx/kmp3/issues/128","state":"closed","title":"测试建单（已关闭）"}"""
                else -> 404 to """{"message":"not found"}"""
            }
            val bytes = resp.toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val pkcs8Pem = "-----BEGIN PRIVATE KEY-----\n" +
                Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(kp.private.encoded) +
                "\n-----END PRIVATE KEY-----"

            val client = GitHubAppIssueClient(
                properties = GitHubAppProperties(
                    enabled = true,
                    apiBaseUrl = "http://127.0.0.1:${server.address.port}",
                    appId = "12345",
                    installationId = "999",
                    privateKeyPem = pkcs8Pem,
                    timeoutMs = 5_000L,
                ),
                resourceLoader = DefaultResourceLoader(),
            )

            val created = client.createIssue("penweizgx/kmp3", "测试建单", "内容", listOf("bug"))
            assertEquals(128, created.number)
            assertEquals(IssueState.OPEN, created.state)

            client.addComment("penweizgx/kmp3", 128, "复现评论")

            val status = client.getIssueStatus("penweizgx/kmp3", 128)
            assertEquals(IssueState.CLOSED, status.state)
            assertEquals("测试建单（已关闭）", status.title)

            // 连续三次 API 调用，只应换取一次 Installation Token（验证内存缓存生效）
            assertEquals(1, tokenCalls.get())
        } finally {
            server.stop(0)
        }
    }

    private fun resolvePlaceholder(raw: String, envKey: String): String {
        val pattern = Regex("""\$\{$envKey:([^}]+)}""")
        return pattern.replace(raw) { match ->
            System.getenv(envKey)?.takeIf { it.isNotBlank() } ?: match.groupValues[1]
        }
    }
}
