package com.kmpc.accesslog.domain

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant

/** Issue 来源类型。 */
enum class IssueSourceType {
    ACCESS_LOG,
    MANUAL,
}

/** GitHub Issue 状态。 */
enum class IssueState {
    OPEN,
    CLOSED,
}

/** 异常转单提交动作。 */
enum class LogIssueActionMode {
    CREATE_NEW,
    COMMENT_EXISTING,
}

/** 平台库 `p_access_log_issue` 持久化的 Issue 关联与反馈台账记录。 */
data class AccessLogIssueRecord(
    val id: Long? = null,
    val sourceType: IssueSourceType,
    val fingerprint: String? = null,
    val accessLogId: Long? = null,
    val requestId: String? = null,
    val repoFullName: String,
    val issueNumber: Int,
    val issueUrl: String,
    val issueTitle: String,
    val issueState: IssueState = IssueState.OPEN,
    val issueType: String = "bug",
    val priority: String? = null,
    val labels: List<String> = emptyList(),
    val occurrenceCount: Int = 1,
    val createdByAccountId: Long? = null,
    val createdAt: Instant,
    val updatedAt: Instant,
    val lastSyncedAt: Instant? = null,
)

/**
 * 异常指纹计算器（纯领域逻辑）。
 *
 * 维度：`httpMethod | normalizedRoute | httpStatus | errorCode | exceptionClass` 的 SHA-256 十六进制摘要。
 */
object ExceptionFingerprintCalculator {
    fun compute(entry: AccessLogEntry): String {
        val route = entry.routePattern?.trim()?.takeIf { it.isNotEmpty() }
            ?: normalizeUri(entry.requestUri)
        val raw = listOf(
            entry.httpMethod.uppercase(),
            route,
            entry.httpStatus.toString(),
            entry.errorCode.orEmpty().trim(),
            entry.exceptionClass.orEmpty().trim(),
        ).joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun normalizeUri(uri: String): String =
        uri.trim()
            .replace(NUMERIC_SEGMENT_REGEX, "/{id}")
            .replace(UUID_SEGMENT_REGEX, "/{uuid}")

    private val NUMERIC_SEGMENT_REGEX = Regex("/\\d+(?=/|$)")
    private val UUID_SEGMENT_REGEX = Regex("/[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}(?=/|$)")
}

/**
 * GitHub Issue Markdown 内容组装器（私有仓脱敏口径：不含员工真实姓名、手机号与密钥）。
 */
object GitHubIssueMarkdownBuilder {

    fun defaultTitleForLog(entry: AccessLogEntry): String {
        val route = entry.routePattern?.takeIf { it.isNotBlank() } ?: entry.requestUri
        val excShort = entry.exceptionClass?.substringAfterLast('.')
        val suffix = when {
            !excShort.isNullOrBlank() -> " - $excShort"
            !entry.errorCode.isNullOrBlank() -> " - code:${entry.errorCode}"
            else -> ""
        }
        return "[HTTP ${entry.httpStatus}] ${entry.httpMethod} $route$suffix".take(200)
    }

    fun buildBodyForLog(entry: AccessLogEntry, fingerprint: String, note: String?): String = buildString {
        if (!note.isNullOrBlank()) {
            appendLine("## 补充说明")
            appendLine()
            appendLine(note.trim())
            appendLine()
        }
        appendLine("## 请求上下文（来自平台访问日志）")
        appendLine()
        appendLine("| 字段 | 值 |")
        appendLine("| :--- | :--- |")
        appendLine("| Access Log ID | `${entry.id ?: "-"}` |")
        appendLine("| Request ID | `${entry.requestId}` |")
        appendLine("| 异常指纹 | `${fingerprint.take(16)}` |")
        appendLine("| 发生时间 (UTC) | `${entry.occurredAt}` |")
        appendLine("| 请求接口 | `${entry.httpMethod} ${entry.requestUri}` |")
        if (!entry.routePattern.isNullOrBlank() && entry.routePattern != entry.requestUri) {
            appendLine("| 路由模板 | `${entry.routePattern}` |")
        }
        appendLine("| HTTP 状态 / 业务码 | `${entry.httpStatus}` / `${entry.errorCode ?: "-"}` |")
        appendLine("| 耗时 | `${entry.durationMs} ms`${if (entry.isSlow) " (慢请求)" else ""} |")
        appendLine("| 租户 / 校区 | `${entry.resolvedTenantId ?: "-"}` / `${entry.campusId ?: "-"}` |")
        appendLine("| 账号 / 员工 ID | `${entry.accountId ?: "-"}` / `${entry.employeeId ?: "-"}` |")
        appendLine("| 来源 IP / 地域 | `${entry.clientIp}` (${formatRegion(entry.region)}) |")
        appendLine("| 终端类型 | `${entry.clientType}` |")

        if (!entry.queryParams.isNullOrBlank()) {
            appendLine()
            appendLine("### Query 参数（已脱敏）")
            appendLine("```text")
            appendLine(entry.queryParams)
            appendLine("```")
        }
        if (!entry.requestBody.isNullOrBlank()) {
            appendLine()
            appendLine("### 请求体（已脱敏截断）")
            appendLine("```json")
            appendLine(entry.requestBody)
            appendLine("```")
        }
        if (!entry.exceptionClass.isNullOrBlank() || !entry.exceptionMessage.isNullOrBlank() || !entry.exceptionStack.isNullOrBlank()) {
            appendLine()
            appendLine("### 异常与精简堆栈")
            appendLine("```text")
            if (!entry.exceptionClass.isNullOrBlank()) {
                append(entry.exceptionClass)
                if (!entry.exceptionMessage.isNullOrBlank()) {
                    append(": ").append(entry.exceptionMessage)
                }
                appendLine()
            } else if (!entry.exceptionMessage.isNullOrBlank()) {
                appendLine(entry.exceptionMessage)
            }
            if (!entry.exceptionStack.isNullOrBlank()) {
                appendLine(entry.exceptionStack)
            }
            appendLine("```")
        }
        appendLine()
        appendLine("---")
        appendLine("_由 KMP 访问日志平台自动生成，敏感凭据、手机号与员工姓名已脱敏。_")
    }

    fun buildCommentForLog(entry: AccessLogEntry, note: String?): String = buildString {
        appendLine("### 新增复现记录")
        appendLine()
        if (!note.isNullOrBlank()) {
            appendLine(note.trim())
            appendLine()
        }
        appendLine("- **Request ID**: `${entry.requestId}` (Log ID: `${entry.id ?: "-"}`)")
        appendLine("- **发生时间 (UTC)**: `${entry.occurredAt}`")
        appendLine("- **接口**: `${entry.httpMethod} ${entry.requestUri}`")
        appendLine("- **状态 / 耗时**: `${entry.httpStatus}` / `${entry.errorCode ?: "-"}` / `${entry.durationMs} ms`")
        appendLine("- **租户 / 校区 / 账号**: `${entry.resolvedTenantId ?: "-"}` / `${entry.campusId ?: "-"}` / `${entry.accountId ?: "-"}`")
        appendLine("- **来源 IP**: `${entry.clientIp}` (${formatRegion(entry.region)})")
        if (!entry.queryParams.isNullOrBlank()) {
            appendLine()
            appendLine("**Query（已脱敏）**：")
            appendLine("```text")
            appendLine(entry.queryParams)
            appendLine("```")
        }
        if (!entry.requestBody.isNullOrBlank()) {
            appendLine()
            appendLine("**Body（已脱敏截断）**：")
            appendLine("```json")
            appendLine(entry.requestBody)
            appendLine("```")
        }
    }

    fun buildBodyForManual(
        description: String,
        issueType: String,
        priority: String?,
        requestId: String?,
        linkedEntry: AccessLogEntry?,
    ): String = buildString {
        appendLine(description.trim())
        appendLine()
        appendLine("---")
        appendLine("### 反馈元信息")
        appendLine("- **类型**: `$issueType`")
        if (!priority.isNullOrBlank()) {
            appendLine("- **优先级**: `$priority`")
        }
        if (!requestId.isNullOrBlank()) {
            appendLine("- **关联 Request ID**: `$requestId`")
        }
        if (linkedEntry != null) {
            appendLine("- **关联请求**: `${linkedEntry.httpMethod} ${linkedEntry.requestUri}` (`HTTP ${linkedEntry.httpStatus}`, `${linkedEntry.durationMs} ms`)")
            appendLine("- **租户 / 校区**: `${linkedEntry.resolvedTenantId ?: "-"}` / `${linkedEntry.campusId ?: "-"}`")
            if (!linkedEntry.exceptionClass.isNullOrBlank()) {
                appendLine("- **异常类**: `${linkedEntry.exceptionClass}`")
            }
        }
        appendLine()
        appendLine("_由 KMP 平台管理端人工提交。_")
    }

    private fun formatRegion(region: IpRegion): String {
        val parts = listOfNotNull(region.country, region.province, region.city)
            .filter { it.isNotBlank() }
            .distinct()
        if (parts.isEmpty()) return "未知"
        val base = parts.joinToString(" · ")
        return if (!region.isp.isNullOrBlank() && region.isp != "内网IP") "$base (${region.isp})" else base
    }
}
