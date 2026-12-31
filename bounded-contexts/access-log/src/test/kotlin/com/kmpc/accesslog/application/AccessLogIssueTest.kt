package com.kmpc.accesslog.application

import com.kmpc.accesslog.application.issue.AccessLogIssueService
import com.kmpc.accesslog.application.issue.CreateIssueFromLogCommand
import com.kmpc.accesslog.application.issue.CreateManualIssueCommand
import com.kmpc.accesslog.application.port.AccessLogIssuePageResult
import com.kmpc.accesslog.application.port.AccessLogIssueRepositoryPort
import com.kmpc.accesslog.application.port.AccessLogIssueSearchCriteria
import com.kmpc.accesslog.application.port.AccessLogOverview
import com.kmpc.accesslog.application.port.AccessLogPageResult
import com.kmpc.accesslog.application.port.AccessLogQueryCriteria
import com.kmpc.accesslog.application.port.AccessLogQueryPort
import com.kmpc.accesslog.application.port.ApiMetricItem
import com.kmpc.accesslog.application.port.ApiMetricSortBy
import com.kmpc.accesslog.application.port.CreatedGitHubIssue
import com.kmpc.accesslog.application.port.GitHubIssueClientPort
import com.kmpc.accesslog.application.port.RemoteGitHubIssueStatus
import com.kmpc.accesslog.application.port.SecurityAlertsSummary
import com.kmpc.accesslog.domain.AccessLogEntry
import com.kmpc.accesslog.domain.AccessLogIssueRecord
import com.kmpc.accesslog.domain.AccessScope
import com.kmpc.accesslog.domain.ExceptionFingerprintCalculator
import com.kmpc.accesslog.domain.GitHubIssueMarkdownBuilder
import com.kmpc.accesslog.domain.IpRegion
import com.kmpc.accesslog.domain.IssueSourceType
import com.kmpc.accesslog.domain.IssueState
import com.kmpc.accesslog.domain.LogIssueActionMode
import com.kmpc.accesslog.infrastructure.github.GitHubAppIssueClient
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AccessLogIssueTest {

    private val sampleLog = AccessLogEntry(
        id = 101L,
        requestId = "req-500-abc",
        occurredAt = Instant.parse("2026-12-31T06:00:00Z"),
        clientIp = "171.88.163.173",
        region = IpRegion("中国", "四川省", "成都市", "电信"),
        accessScope = AccessScope.CAMPUS,
        accountId = 888L,
        employeeId = 777L,
        employeeName = "敏感员工姓名不应出现",
        resolvedTenantId = 1000001L,
        campusId = 10010L,
        httpMethod = "POST",
        requestUri = "/api/students/999",
        routePattern = "/api/students/{id}",
        queryParams = "token=***",
        requestBody = """{"name":"x","password":"***"}""",
        httpStatus = 500,
        errorCode = "500",
        exceptionClass = "java.lang.NullPointerException",
        exceptionMessage = "student is null",
        exceptionStack = "java.lang.NullPointerException: student is null\n\tat com.kmpc.enrollment.StudentService.get(StudentService.kt:42)",
        durationMs = 123,
    )

    @Test
    fun `异常指纹稳定且 Markdown 脱敏隐藏员工真实姓名并保留精简堆栈`() {
        val fp1 = ExceptionFingerprintCalculator.compute(sampleLog)
        val fp2 = ExceptionFingerprintCalculator.compute(sampleLog.copy(id = 102L, requestId = "req-other"))
        assertEquals(fp1, fp2)
        assertEquals(64, fp1.length)

        val title = GitHubIssueMarkdownBuilder.defaultTitleForLog(sampleLog)
        assertEquals("[HTTP 500] POST /api/students/{id} - NullPointerException", title)

        val body = GitHubIssueMarkdownBuilder.buildBodyForLog(sampleLog, fp1, "线上偶发 500")
        assertFalse(body.contains("敏感员工姓名不应出现"))
        assertTrue(body.contains("req-500-abc"))
        assertTrue(body.contains("StudentService.kt:42"))
        assertTrue(body.contains("线上偶发 500"))
    }

    @Test
    fun `GitHub App RS256 JWT 签发与 PEM 解析可用公钥验签通过`() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pkcs8Pem = "-----BEGIN PRIVATE KEY-----\n" +
            Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(kp.private.encoded) +
            "\n-----END PRIVATE KEY-----"

        val parsedKey = GitHubAppIssueClient.parseRsaPrivateKey(pkcs8Pem)
        val jwt = GitHubAppIssueClient.signAppJwt("123456", parsedKey, Instant.parse("2026-12-31T06:00:00Z"))
        val parts = jwt.split('.')
        assertEquals(3, parts.size)

        val verified = Signature.getInstance("SHA256withRSA").apply {
            initVerify(kp.public)
            update("${parts[0]}.${parts[1]}".toByteArray())
        }.verify(Base64.getUrlDecoder().decode(parts[2]))
        assertTrue(verified)
    }

    @Test
    fun `异常日志转 Issue 支持指纹查重、追加复现评论、独立录入与状态刷新`() {
        val repo = InMemoryIssueRepo()
        val github = FakeGitHubClient()
        val service = AccessLogIssueService(
            accessLogQueryPort = SingleLogQueryPort(sampleLog),
            issueRepository = repo,
            githubClient = github,
            enabled = true,
            allowedRepos = listOf("penweizgx/kmp3", "penweizgx/kmp-admin-vue"),
            clock = Clock.fixed(Instant.parse("2026-12-31T06:10:00Z"), ZoneOffset.UTC),
        )

        // 1. 首次从异常日志创建 Issue
        val created = service.submitFromAccessLog(
            accessLogId = 101L,
            cmd = CreateIssueFromLogCommand(
                repoFullName = "penweizgx/kmp3",
                title = null,
                note = "首次发现",
                priority = "P0",
            ),
            operatorAccountId = 1L,
        )
        assertEquals(1, created.issueNumber)
        assertEquals(IssueSourceType.ACCESS_LOG, created.sourceType)
        assertTrue("from-access-log" in created.labels)
        assertTrue("P0" in created.labels)

        // 2. 再次匹配应命中 OPEN Issue
        val match = service.matchByAccessLog(101L)
        assertNotNull(match.existingOpenIssue)
        assertEquals(1, match.existingOpenIssue.issueNumber)

        // 3. 往已有 OPEN Issue 追加评论
        val commented = service.submitFromAccessLog(
            accessLogId = 101L,
            cmd = CreateIssueFromLogCommand(
                repoFullName = "penweizgx/kmp3",
                title = null,
                note = "再次复现",
                actionMode = LogIssueActionMode.COMMENT_EXISTING,
            ),
            operatorAccountId = 1L,
        )
        assertEquals(2, commented.occurrenceCount)
        assertEquals(1, github.commentCount)

        // 4. 人工独立录入（关联 requestId 自动附带日志摘要）
        val manual = service.submitManualIssue(
            cmd = CreateManualIssueCommand(
                repoFullName = "penweizgx/kmp-admin-vue",
                title = "前端导出按钮点击无响应",
                description = "1. 进入列表\n2. 点击导出",
                issueType = "enhancement",
                priority = "P1",
                requestId = "req-500-abc",
            ),
            operatorAccountId = 1L,
        )
        assertEquals(IssueSourceType.MANUAL, manual.sourceType)
        assertEquals(101L, manual.accessLogId)
        assertEquals("penweizgx/kmp-admin-vue", manual.repoFullName)

        // 5. 白名单外仓库拒绝
        val ex = assertFailsWith<BizException> {
            service.submitManualIssue(
                CreateManualIssueCommand(
                    repoFullName = "other/evil-repo",
                    title = "t",
                    description = "d",
                ),
                1L,
            )
        }
        assertEquals(ErrorCode.PARAM_INVALID, ex.errorCode)

        // 6. 按需刷新状态同步为 CLOSED
        github.remoteState = IssueState.CLOSED
        val synced = service.syncIssueState(created.id!!)
        assertEquals(IssueState.CLOSED, synced.issueState)
    }

    private class FakeGitHubClient : GitHubIssueClientPort {
        private var seq = 0
        var commentCount = 0
        var remoteState = IssueState.OPEN

        override fun createIssue(repoFullName: String, title: String, body: String, labels: List<String>): CreatedGitHubIssue {
            val num = ++seq
            return CreatedGitHubIssue(num, "https://github.com/$repoFullName/issues/$num", IssueState.OPEN, title)
        }

        override fun addComment(repoFullName: String, issueNumber: Int, body: String) {
            commentCount++
        }

        override fun getIssueStatus(repoFullName: String, issueNumber: Int): RemoteGitHubIssueStatus =
            RemoteGitHubIssueStatus(issueNumber, "https://github.com/$repoFullName/issues/$issueNumber", remoteState, "updated title")
    }

    private class InMemoryIssueRepo : AccessLogIssueRepositoryPort {
        private var idSeq = 0L
        private val store = mutableListOf<AccessLogIssueRecord>()

        override fun insert(record: AccessLogIssueRecord): AccessLogIssueRecord {
            val saved = record.copy(id = ++idSeq)
            store += saved
            return saved
        }

        override fun findById(id: Long): AccessLogIssueRecord? = store.firstOrNull { it.id == id }

        override fun findOpenByFingerprint(fingerprint: String): AccessLogIssueRecord? =
            store.lastOrNull { it.fingerprint == fingerprint && it.issueState == IssueState.OPEN }

        override fun findLatestByAccessLogId(accessLogId: Long): AccessLogIssueRecord? =
            store.lastOrNull { it.accessLogId == accessLogId }

        override fun incrementOccurrence(id: Long, updatedAt: Instant) {
            val idx = store.indexOfFirst { it.id == id }
            if (idx >= 0) store[idx] = store[idx].copy(occurrenceCount = store[idx].occurrenceCount + 1, updatedAt = updatedAt)
        }

        override fun updateState(id: Long, state: IssueState, title: String, syncedAt: Instant) {
            val idx = store.indexOfFirst { it.id == id }
            if (idx >= 0) store[idx] = store[idx].copy(issueState = state, issueTitle = title, updatedAt = syncedAt, lastSyncedAt = syncedAt)
        }

        override fun search(criteria: AccessLogIssueSearchCriteria): AccessLogIssuePageResult =
            AccessLogIssuePageResult(store.toList(), store.size.toLong(), criteria.page, criteria.size)
    }

    private class SingleLogQueryPort(private val entry: AccessLogEntry) : AccessLogQueryPort {
        override fun search(criteria: AccessLogQueryCriteria): AccessLogPageResult =
            AccessLogPageResult(listOf(entry), 1, 1, 20)

        override fun findById(id: Long): AccessLogEntry? = entry.takeIf { it.id == id }
        override fun findByRequestId(requestId: String): AccessLogEntry? = entry.takeIf { it.requestId == requestId }
        override fun overview(criteria: AccessLogQueryCriteria): AccessLogOverview =
            AccessLogOverview(0, 0, 0, 0, 0, 0, 0, 0, 0, emptyList(), emptyList(), emptyList())

        override fun apiMetrics(criteria: AccessLogQueryCriteria, sortBy: ApiMetricSortBy, limit: Int): List<ApiMetricItem> = emptyList()
        override fun securityAlerts(startTime: Instant?, endTime: Instant?, limit: Int): SecurityAlertsSummary =
            SecurityAlertsSummary(0, 0, 0, 0, 0, 0, emptyList())
    }
}
