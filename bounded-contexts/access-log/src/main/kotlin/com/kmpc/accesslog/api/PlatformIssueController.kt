package com.kmpc.accesslog.api

import com.kmpc.accesslog.application.issue.AccessLogIssueMatchResult
import com.kmpc.accesslog.application.issue.AccessLogIssueService
import com.kmpc.accesslog.application.issue.CreateIssueFromLogCommand
import com.kmpc.accesslog.application.issue.CreateManualIssueCommand
import com.kmpc.accesslog.application.issue.GitHubIssueFeatureConfig
import com.kmpc.accesslog.application.port.AccessLogIssuePageResult
import com.kmpc.accesslog.application.port.AccessLogIssueSearchCriteria
import com.kmpc.accesslog.domain.AccessLogIssueRecord
import com.kmpc.accesslog.domain.AccessLogPermissions
import com.kmpc.accesslog.domain.IssueSourceType
import com.kmpc.accesslog.domain.IssueState
import com.kmpc.accesslog.domain.LogIssueActionMode
import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.security.AccountPrincipal
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

data class AccessLogIssueItemDto(
    val id: String?,
    val sourceType: String,
    val fingerprint: String?,
    val accessLogId: String?,
    val requestId: String?,
    val repoFullName: String,
    val issueNumber: Int,
    val issueUrl: String,
    val issueTitle: String,
    val issueState: String,
    val issueType: String,
    val priority: String?,
    val labels: List<String>,
    val occurrenceCount: Int,
    val createdByAccountId: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val lastSyncedAt: Instant?,
) {
    companion object {
        fun from(r: AccessLogIssueRecord): AccessLogIssueItemDto = AccessLogIssueItemDto(
            id = r.id?.toString(),
            sourceType = r.sourceType.name,
            fingerprint = r.fingerprint,
            accessLogId = r.accessLogId?.toString(),
            requestId = r.requestId,
            repoFullName = r.repoFullName,
            issueNumber = r.issueNumber,
            issueUrl = r.issueUrl,
            issueTitle = r.issueTitle,
            issueState = r.issueState.name,
            issueType = r.issueType,
            priority = r.priority,
            labels = r.labels,
            occurrenceCount = r.occurrenceCount,
            createdByAccountId = r.createdByAccountId?.toString(),
            createdAt = r.createdAt,
            updatedAt = r.updatedAt,
            lastSyncedAt = r.lastSyncedAt,
        )
    }
}

data class AccessLogIssuePageDto(
    val items: List<AccessLogIssueItemDto>,
    val total: Long,
    val page: Int,
    val size: Int,
) {
    companion object {
        fun from(page: AccessLogIssuePageResult): AccessLogIssuePageDto = AccessLogIssuePageDto(
            items = page.items.map(AccessLogIssueItemDto::from),
            total = page.total,
            page = page.page,
            size = page.size,
        )
    }
}

data class AccessLogIssueMatchDto(
    val accessLogId: String,
    val fingerprint: String,
    val suggestedTitle: String,
    val existingOpenIssue: AccessLogIssueItemDto?,
    val logBoundIssue: AccessLogIssueItemDto?,
) {
    companion object {
        fun from(m: AccessLogIssueMatchResult): AccessLogIssueMatchDto = AccessLogIssueMatchDto(
            accessLogId = m.accessLogId.toString(),
            fingerprint = m.fingerprint,
            suggestedTitle = m.suggestedTitle,
            existingOpenIssue = m.existingOpenIssue?.let(AccessLogIssueItemDto::from),
            logBoundIssue = m.logBoundIssue?.let(AccessLogIssueItemDto::from),
        )
    }
}

data class CreateIssueFromLogRequestDto(
    val repoFullName: String? = null,
    val title: String? = null,
    val note: String? = null,
    val issueType: String = "bug",
    val priority: String? = null,
    val labels: List<String> = emptyList(),
    val actionMode: LogIssueActionMode = LogIssueActionMode.CREATE_NEW,
    val targetIssueRecordId: Long? = null,
)

data class CreateManualIssueRequestDto(
    val repoFullName: String? = null,
    val title: String,
    val description: String,
    val issueType: String = "bug",
    val priority: String? = null,
    val labels: List<String> = emptyList(),
    val requestId: String? = null,
)

/**
 * 运营平台异常日志转 GitHub Issue 与独立问题反馈端点（平台级，不带 `X-Tenant-Id`）。
 */
@RestController
class PlatformIssueController(
    private val issueService: AccessLogIssueService,
) {
    @GetMapping("/api/platform/issues/config")
    @PreAuthorize("hasAuthority('${AccessLogPermissions.PLATFORM_READ}')")
    fun config(): ApiResponse<GitHubIssueFeatureConfig> =
        ApiResponse.ok(issueService.getConfig())

    @GetMapping("/api/platform/issues")
    @PreAuthorize("hasAuthority('${AccessLogPermissions.PLATFORM_READ}')")
    fun list(
        @RequestParam(required = false) sourceType: IssueSourceType?,
        @RequestParam(required = false) repoFullName: String?,
        @RequestParam(required = false) issueState: IssueState?,
        @RequestParam(required = false) keyword: String?,
        @RequestParam(defaultValue = "1") page: Int,
        @RequestParam(defaultValue = "20") size: Int,
    ): ApiResponse<AccessLogIssuePageDto> =
        ApiResponse.ok(
            AccessLogIssuePageDto.from(
                issueService.searchIssues(
                    AccessLogIssueSearchCriteria(
                        sourceType = sourceType,
                        repoFullName = repoFullName,
                        issueState = issueState,
                        keyword = keyword,
                        page = page,
                        size = size,
                    ),
                ),
            ),
        )

    @GetMapping("/api/platform/access-logs/{id}/issue-match")
    @PreAuthorize("hasAuthority('${AccessLogPermissions.PLATFORM_READ}')")
    fun matchByAccessLog(@PathVariable id: Long): ApiResponse<AccessLogIssueMatchDto> =
        ApiResponse.ok(AccessLogIssueMatchDto.from(issueService.matchByAccessLog(id)))

    @PostMapping("/api/platform/access-logs/{id}/issue")
    @PreAuthorize("hasAuthority('${AccessLogPermissions.PLATFORM_ISSUE_CREATE}')")
    fun createFromAccessLog(
        @PathVariable id: Long,
        @RequestBody body: CreateIssueFromLogRequestDto,
    ): ApiResponse<AccessLogIssueItemDto> =
        ApiResponse.ok(
            AccessLogIssueItemDto.from(
                issueService.submitFromAccessLog(
                    accessLogId = id,
                    cmd = CreateIssueFromLogCommand(
                        repoFullName = body.repoFullName,
                        title = body.title,
                        note = body.note,
                        issueType = body.issueType,
                        priority = body.priority,
                        labels = body.labels,
                        actionMode = body.actionMode,
                        targetIssueRecordId = body.targetIssueRecordId,
                    ),
                    operatorAccountId = currentAccountId(),
                ),
            ),
        )

    @PostMapping("/api/platform/issues")
    @PreAuthorize("hasAuthority('${AccessLogPermissions.PLATFORM_ISSUE_CREATE}')")
    fun createManual(
        @RequestBody body: CreateManualIssueRequestDto,
    ): ApiResponse<AccessLogIssueItemDto> =
        ApiResponse.ok(
            AccessLogIssueItemDto.from(
                issueService.submitManualIssue(
                    cmd = CreateManualIssueCommand(
                        repoFullName = body.repoFullName,
                        title = body.title,
                        description = body.description,
                        issueType = body.issueType,
                        priority = body.priority,
                        labels = body.labels,
                        requestId = body.requestId,
                    ),
                    operatorAccountId = currentAccountId(),
                ),
            ),
        )

    @PostMapping("/api/platform/issues/{id}/sync")
    @PreAuthorize("hasAuthority('${AccessLogPermissions.PLATFORM_ISSUE_CREATE}')")
    fun syncState(@PathVariable id: Long): ApiResponse<AccessLogIssueItemDto> =
        ApiResponse.ok(AccessLogIssueItemDto.from(issueService.syncIssueState(id)))

    private fun currentAccountId(): Long? =
        (SecurityContextHolder.getContext().authentication?.principal as? AccountPrincipal)?.accountId
}
