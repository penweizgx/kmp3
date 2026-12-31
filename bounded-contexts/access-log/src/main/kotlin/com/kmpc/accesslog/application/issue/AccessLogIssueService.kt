package com.kmpc.accesslog.application.issue

import com.kmpc.accesslog.application.port.AccessLogIssuePageResult
import com.kmpc.accesslog.application.port.AccessLogIssueRepositoryPort
import com.kmpc.accesslog.application.port.AccessLogIssueSearchCriteria
import com.kmpc.accesslog.application.port.AccessLogQueryCriteria
import com.kmpc.accesslog.application.port.AccessLogQueryPort
import com.kmpc.accesslog.application.port.GitHubIssueClientPort
import com.kmpc.accesslog.domain.AccessLogIssueRecord
import com.kmpc.accesslog.domain.ExceptionFingerprintCalculator
import com.kmpc.accesslog.domain.GitHubIssueMarkdownBuilder
import com.kmpc.accesslog.domain.IssueSourceType
import com.kmpc.accesslog.domain.IssueState
import com.kmpc.accesslog.domain.LogIssueActionMode
import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import java.time.Clock

data class GitHubIssueFeatureConfig(
    val enabled: Boolean,
    val defaultRepo: String,
    val allowedRepos: List<String>,
)

data class AccessLogIssueMatchResult(
    val accessLogId: Long,
    val fingerprint: String,
    val suggestedTitle: String,
    val existingOpenIssue: AccessLogIssueRecord?,
    val logBoundIssue: AccessLogIssueRecord?,
)

data class CreateIssueFromLogCommand(
    val repoFullName: String?,
    val title: String?,
    val note: String?,
    val issueType: String = "bug",
    val priority: String? = null,
    val labels: List<String> = emptyList(),
    val actionMode: LogIssueActionMode = LogIssueActionMode.CREATE_NEW,
    val targetIssueRecordId: Long? = null,
)

data class CreateManualIssueCommand(
    val repoFullName: String?,
    val title: String,
    val description: String,
    val issueType: String = "bug",
    val priority: String? = null,
    val labels: List<String> = emptyList(),
    val requestId: String? = null,
)

/**
 * 异常日志转 GitHub Issue 与人工独立反馈应用服务（仅运营平台权限使用）。
 */
class AccessLogIssueService(
    private val accessLogQueryPort: AccessLogQueryPort,
    private val issueRepository: AccessLogIssueRepositoryPort,
    private val githubClient: GitHubIssueClientPort,
    private val enabled: Boolean,
    private val allowedRepos: List<String>,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val defaultRepo: String = allowedRepos.firstOrNull().orEmpty()

    fun getConfig(): GitHubIssueFeatureConfig = GitHubIssueFeatureConfig(
        enabled = enabled && allowedRepos.isNotEmpty(),
        defaultRepo = defaultRepo,
        allowedRepos = allowedRepos,
    )

    fun searchIssues(criteria: AccessLogIssueSearchCriteria): AccessLogIssuePageResult =
        issueRepository.search(
            criteria.copy(
                page = criteria.page.coerceAtLeast(1),
                size = criteria.size.coerceIn(1, 100),
            ),
        )

    fun matchByAccessLog(accessLogId: Long): AccessLogIssueMatchResult {
        val entry = accessLogQueryPort.findById(accessLogId)
            ?: throw BizException(ErrorCode.PARAM_INVALID, "访问日志不存在")
        val fingerprint = ExceptionFingerprintCalculator.compute(entry)
        return AccessLogIssueMatchResult(
            accessLogId = accessLogId,
            fingerprint = fingerprint,
            suggestedTitle = GitHubIssueMarkdownBuilder.defaultTitleForLog(entry),
            existingOpenIssue = issueRepository.findOpenByFingerprint(fingerprint),
            logBoundIssue = issueRepository.findLatestByAccessLogId(accessLogId),
        )
    }

    fun submitFromAccessLog(
        accessLogId: Long,
        cmd: CreateIssueFromLogCommand,
        operatorAccountId: Long?,
    ): AccessLogIssueRecord {
        ensureEnabled()
        val entry = accessLogQueryPort.findById(accessLogId)
            ?: throw BizException(ErrorCode.PARAM_INVALID, "访问日志不存在")
        val fingerprint = ExceptionFingerprintCalculator.compute(entry)
        val now = clock.instant()

        if (cmd.actionMode == LogIssueActionMode.COMMENT_EXISTING) {
            val target = cmd.targetIssueRecordId?.let { issueRepository.findById(it) }
                ?: issueRepository.findOpenByFingerprint(fingerprint)
                ?: throw BizException(ErrorCode.PARAM_INVALID, "未找到可追加评论的 OPEN 状态 Issue")
            if (target.issueState != IssueState.OPEN) {
                throw BizException(ErrorCode.PARAM_INVALID, "目标 Issue 已关闭，请改为新建 Issue")
            }
            val commentBody = GitHubIssueMarkdownBuilder.buildCommentForLog(entry, cmd.note)
            githubClient.addComment(target.repoFullName, target.issueNumber, commentBody)
            issueRepository.incrementOccurrence(target.id!!, now)
            return target.copy(occurrenceCount = target.occurrenceCount + 1, updatedAt = now)
        }

        val repo = resolveAndValidateRepo(cmd.repoFullName)
        val title = cmd.title?.trim()?.takeIf { it.isNotEmpty() }
            ?: GitHubIssueMarkdownBuilder.defaultTitleForLog(entry)
        val labels = normalizeLabels(cmd.issueType, cmd.priority, cmd.labels + "from-access-log")
        val body = GitHubIssueMarkdownBuilder.buildBodyForLog(entry, fingerprint, cmd.note)

        val created = githubClient.createIssue(repo, title.take(255), body, labels)
        val record = AccessLogIssueRecord(
            sourceType = IssueSourceType.ACCESS_LOG,
            fingerprint = fingerprint,
            accessLogId = accessLogId,
            requestId = entry.requestId,
            repoFullName = repo,
            issueNumber = created.number,
            issueUrl = created.htmlUrl,
            issueTitle = created.title.take(255),
            issueState = created.state,
            issueType = normalizeIssueType(cmd.issueType),
            priority = normalizePriority(cmd.priority),
            labels = labels,
            occurrenceCount = 1,
            createdByAccountId = operatorAccountId,
            createdAt = now,
            updatedAt = now,
            lastSyncedAt = now,
        )
        return issueRepository.insert(record)
    }

    fun submitManualIssue(
        cmd: CreateManualIssueCommand,
        operatorAccountId: Long?,
    ): AccessLogIssueRecord {
        ensureEnabled()
        val repo = resolveAndValidateRepo(cmd.repoFullName)
        val title = cmd.title.trim()
        if (title.isEmpty()) throw BizException(ErrorCode.PARAM_INVALID, "Issue 标题不能为空")
        val description = cmd.description.trim()
        if (description.isEmpty()) throw BizException(ErrorCode.PARAM_INVALID, "问题描述不能为空")

        val issueType = normalizeIssueType(cmd.issueType)
        val priority = normalizePriority(cmd.priority)
        val labels = normalizeLabels(issueType, priority, cmd.labels + "manual-feedback")

        val normalizedReqId = cmd.requestId?.trim()?.takeIf { it.isNotEmpty() }
        val linkedEntry = normalizedReqId?.let { accessLogQueryPort.findByRequestId(it) }

        val body = GitHubIssueMarkdownBuilder.buildBodyForManual(
            description = description,
            issueType = issueType,
            priority = priority,
            requestId = normalizedReqId,
            linkedEntry = linkedEntry,
        )
        val created = githubClient.createIssue(repo, title.take(255), body, labels)
        val now = clock.instant()
        val record = AccessLogIssueRecord(
            sourceType = IssueSourceType.MANUAL,
            fingerprint = null,
            accessLogId = linkedEntry?.id,
            requestId = normalizedReqId,
            repoFullName = repo,
            issueNumber = created.number,
            issueUrl = created.htmlUrl,
            issueTitle = created.title.take(255),
            issueState = created.state,
            issueType = issueType,
            priority = priority,
            labels = labels,
            occurrenceCount = 1,
            createdByAccountId = operatorAccountId,
            createdAt = now,
            updatedAt = now,
            lastSyncedAt = now,
        )
        return issueRepository.insert(record)
    }

    fun syncIssueState(recordId: Long): AccessLogIssueRecord {
        ensureEnabled()
        val record = issueRepository.findById(recordId)
            ?: throw BizException(ErrorCode.PARAM_INVALID, "Issue 台账记录不存在")
        val remote = githubClient.getIssueStatus(record.repoFullName, record.issueNumber)
        val now = clock.instant()
        issueRepository.updateState(recordId, remote.state, remote.title.take(255), now)
        return record.copy(
            issueState = remote.state,
            issueTitle = remote.title.take(255),
            updatedAt = now,
            lastSyncedAt = now,
        )
    }

    private fun ensureEnabled() {
        if (!enabled) {
            throw BizException(
                ErrorCode.PARAM_INVALID,
                "GitHub Issue 对接尚未开启，请配置 KMPC_GITHUB_ISSUE_ENABLED=true 及 GitHub App 凭据",
            )
        }
    }

    private fun resolveAndValidateRepo(requested: String?): String {
        val candidate = requested?.trim()?.takeIf { it.isNotEmpty() } ?: defaultRepo
        if (candidate.isEmpty() || candidate !in allowedRepos) {
            throw BizException(ErrorCode.PARAM_INVALID, "目标仓库不在白名单内：$candidate")
        }
        return candidate
    }

    private fun normalizeIssueType(raw: String?): String =
        when (raw?.trim()?.lowercase()) {
            "enhancement", "feature" -> "enhancement"
            "question", "feedback" -> "question"
            else -> "bug"
        }

    private fun normalizePriority(raw: String?): String? =
        when (raw?.trim()?.uppercase()) {
            "P0", "P1", "P2" -> raw.trim().uppercase()
            else -> null
        }

    private fun normalizeLabels(issueType: String, priority: String?, extra: List<String>): List<String> =
        buildList {
            add(normalizeIssueType(issueType))
            normalizePriority(priority)?.let { add(it) }
            extra.map { it.trim() }.filter { it.isNotEmpty() && it.length <= 40 }.forEach { add(it) }
        }.distinct().take(8)
}
