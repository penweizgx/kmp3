package com.kmpc.accesslog.application.port

import com.kmpc.accesslog.domain.AccessLogIssueRecord
import com.kmpc.accesslog.domain.IssueSourceType
import com.kmpc.accesslog.domain.IssueState
import java.time.Instant

data class CreatedGitHubIssue(
    val number: Int,
    val htmlUrl: String,
    val state: IssueState,
    val title: String,
)

data class RemoteGitHubIssueStatus(
    val number: Int,
    val htmlUrl: String,
    val state: IssueState,
    val title: String,
)

/** GitHub App Issue REST API 端口。 */
interface GitHubIssueClientPort {
    fun createIssue(repoFullName: String, title: String, body: String, labels: List<String>): CreatedGitHubIssue
    fun addComment(repoFullName: String, issueNumber: Int, body: String)
    fun getIssueStatus(repoFullName: String, issueNumber: Int): RemoteGitHubIssueStatus
}

data class AccessLogIssueSearchCriteria(
    val sourceType: IssueSourceType? = null,
    val repoFullName: String? = null,
    val issueState: IssueState? = null,
    val keyword: String? = null,
    val page: Int = 1,
    val size: Int = 20,
)

data class AccessLogIssuePageResult(
    val items: List<AccessLogIssueRecord>,
    val total: Long,
    val page: Int,
    val size: Int,
)

/** 平台库 `p_access_log_issue` 读写端口。 */
interface AccessLogIssueRepositoryPort {
    fun insert(record: AccessLogIssueRecord): AccessLogIssueRecord
    fun findById(id: Long): AccessLogIssueRecord?
    fun findOpenByFingerprint(fingerprint: String): AccessLogIssueRecord?
    fun findLatestByAccessLogId(accessLogId: Long): AccessLogIssueRecord?
    fun incrementOccurrence(id: Long, updatedAt: Instant)
    fun updateState(id: Long, state: IssueState, title: String, syncedAt: Instant)
    fun search(criteria: AccessLogIssueSearchCriteria): AccessLogIssuePageResult
}
