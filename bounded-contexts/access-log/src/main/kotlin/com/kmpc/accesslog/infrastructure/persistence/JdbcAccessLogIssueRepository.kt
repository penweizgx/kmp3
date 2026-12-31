package com.kmpc.accesslog.infrastructure.persistence

import com.kmpc.accesslog.application.port.AccessLogIssuePageResult
import com.kmpc.accesslog.application.port.AccessLogIssueRepositoryPort
import com.kmpc.accesslog.application.port.AccessLogIssueSearchCriteria
import com.kmpc.accesslog.domain.AccessLogIssueRecord
import com.kmpc.accesslog.domain.IssueSourceType
import com.kmpc.accesslog.domain.IssueState
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.support.GeneratedKeyHolder
import java.sql.ResultSet
import java.sql.Statement
import java.sql.Types
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * 平台库 `p_access_log_issue` JDBC 仓库实现。
 */
class JdbcAccessLogIssueRepository(
    private val jdbc: JdbcTemplate,
) : AccessLogIssueRepositoryPort {

    override fun insert(record: AccessLogIssueRecord): AccessLogIssueRecord {
        val keyHolder = GeneratedKeyHolder()
        jdbc.update({ conn ->
            val ps = conn.prepareStatement(INSERT_SQL, Statement.RETURN_GENERATED_KEYS)
            ps.setString(1, record.sourceType.name)
            if (record.fingerprint == null) ps.setNull(2, Types.VARCHAR) else ps.setString(2, record.fingerprint.take(64))
            if (record.accessLogId == null) ps.setNull(3, Types.BIGINT) else ps.setLong(3, record.accessLogId)
            if (record.requestId == null) ps.setNull(4, Types.VARCHAR) else ps.setString(4, record.requestId.take(64))
            ps.setString(5, record.repoFullName.take(128))
            ps.setInt(6, record.issueNumber)
            ps.setString(7, record.issueUrl.take(512))
            ps.setString(8, record.issueTitle.take(255))
            ps.setString(9, record.issueState.name)
            ps.setString(10, record.issueType.take(32))
            if (record.priority == null) ps.setNull(11, Types.VARCHAR) else ps.setString(11, record.priority.take(16))
            val labelsJoined = record.labels.takeIf { it.isNotEmpty() }?.joinToString(",")?.take(255)
            if (labelsJoined == null) ps.setNull(12, Types.VARCHAR) else ps.setString(12, labelsJoined)
            ps.setInt(13, record.occurrenceCount)
            if (record.createdByAccountId == null) ps.setNull(14, Types.BIGINT) else ps.setLong(14, record.createdByAccountId)
            ps.setObject(15, toUtc(record.createdAt))
            ps.setObject(16, toUtc(record.updatedAt))
            if (record.lastSyncedAt == null) ps.setNull(17, Types.TIMESTAMP) else ps.setObject(17, toUtc(record.lastSyncedAt))
            ps
        }, keyHolder)
        val generatedId = keyHolder.key?.toLong()
        return record.copy(id = generatedId)
    }

    override fun findById(id: Long): AccessLogIssueRecord? =
        jdbc.query("SELECT $SELECT_COLUMNS FROM p_access_log_issue WHERE id = ?", ROW_MAPPER, id).firstOrNull()

    override fun findOpenByFingerprint(fingerprint: String): AccessLogIssueRecord? =
        jdbc.query(
            """
            SELECT $SELECT_COLUMNS
            FROM p_access_log_issue
            WHERE fingerprint = ? AND issue_state = 'OPEN'
            ORDER BY created_at DESC, id DESC
            LIMIT 1
            """.trimIndent(),
            ROW_MAPPER,
            fingerprint,
        ).firstOrNull()

    override fun findLatestByAccessLogId(accessLogId: Long): AccessLogIssueRecord? =
        jdbc.query(
            """
            SELECT $SELECT_COLUMNS
            FROM p_access_log_issue
            WHERE access_log_id = ?
            ORDER BY created_at DESC, id DESC
            LIMIT 1
            """.trimIndent(),
            ROW_MAPPER,
            accessLogId,
        ).firstOrNull()

    override fun incrementOccurrence(id: Long, updatedAt: Instant) {
        jdbc.update(
            "UPDATE p_access_log_issue SET occurrence_count = occurrence_count + 1, updated_at = ? WHERE id = ?",
            toUtc(updatedAt),
            id,
        )
    }

    override fun updateState(id: Long, state: IssueState, title: String, syncedAt: Instant) {
        jdbc.update(
            "UPDATE p_access_log_issue SET issue_state = ?, issue_title = ?, updated_at = ?, last_synced_at = ? WHERE id = ?",
            state.name,
            title.take(255),
            toUtc(syncedAt),
            toUtc(syncedAt),
            id,
        )
    }

    override fun search(criteria: AccessLogIssueSearchCriteria): AccessLogIssuePageResult {
        val clauses = mutableListOf<String>()
        val args = mutableListOf<Any>()

        criteria.sourceType?.let {
            clauses += "source_type = ?"
            args += it.name
        }
        criteria.repoFullName?.trim()?.takeIf { it.isNotEmpty() }?.let {
            clauses += "repo_full_name = ?"
            args += it
        }
        criteria.issueState?.let {
            clauses += "issue_state = ?"
            args += it.name
        }
        criteria.keyword?.trim()?.takeIf { it.isNotEmpty() }?.let { kw ->
            clauses += "(issue_title LIKE ? OR request_id LIKE ? OR labels LIKE ?)"
            val like = "%$kw%"
            args += like
            args += like
            args += like
        }

        val whereSql = if (clauses.isEmpty()) "" else "WHERE " + clauses.joinToString(" AND ")
        val total = jdbc.queryForObject(
            "SELECT COUNT(*) FROM p_access_log_issue $whereSql",
            Long::class.java,
            *args.toTypedArray(),
        ) ?: 0L

        if (total == 0L) {
            return AccessLogIssuePageResult(emptyList(), 0, criteria.page, criteria.size)
        }

        val offset = (criteria.page - 1) * criteria.size
        val queryArgs = args + listOf(criteria.size, offset)
        val items = jdbc.query(
            """
            SELECT $SELECT_COLUMNS
            FROM p_access_log_issue
            $whereSql
            ORDER BY created_at DESC, id DESC
            LIMIT ? OFFSET ?
            """.trimIndent(),
            ROW_MAPPER,
            *queryArgs.toTypedArray(),
        )
        return AccessLogIssuePageResult(items, total, criteria.page, criteria.size)
    }

    private companion object {
        fun toUtc(instant: Instant): LocalDateTime = LocalDateTime.ofInstant(instant, ZoneOffset.UTC)

        fun ResultSet.getNullableLong(col: String): Long? {
            val v = getLong(col)
            return if (wasNull()) null else v
        }

        fun ResultSet.getNullableInstant(col: String): Instant? =
            getObject(col, LocalDateTime::class.java)?.toInstant(ZoneOffset.UTC)

        const val SELECT_COLUMNS = """
            id, source_type, fingerprint, access_log_id, request_id,
            repo_full_name, issue_number, issue_url, issue_title, issue_state,
            issue_type, priority, labels, occurrence_count, created_by_account_id,
            created_at, updated_at, last_synced_at
        """

        const val INSERT_SQL = """
            INSERT INTO p_access_log_issue (
                source_type, fingerprint, access_log_id, request_id,
                repo_full_name, issue_number, issue_url, issue_title, issue_state,
                issue_type, priority, labels, occurrence_count, created_by_account_id,
                created_at, updated_at, last_synced_at
            ) VALUES (
                ?, ?, ?, ?,
                ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?,
                ?, ?, ?
            )
        """

        val ROW_MAPPER = RowMapper { rs, _ ->
            AccessLogIssueRecord(
                id = rs.getLong("id"),
                sourceType = runCatching { IssueSourceType.valueOf(rs.getString("source_type")) }
                    .getOrDefault(IssueSourceType.MANUAL),
                fingerprint = rs.getString("fingerprint"),
                accessLogId = rs.getNullableLong("access_log_id"),
                requestId = rs.getString("request_id"),
                repoFullName = rs.getString("repo_full_name"),
                issueNumber = rs.getInt("issue_number"),
                issueUrl = rs.getString("issue_url"),
                issueTitle = rs.getString("issue_title"),
                issueState = runCatching { IssueState.valueOf(rs.getString("issue_state")) }
                    .getOrDefault(IssueState.OPEN),
                issueType = rs.getString("issue_type"),
                priority = rs.getString("priority"),
                labels = rs.getString("labels")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty(),
                occurrenceCount = rs.getInt("occurrence_count"),
                createdByAccountId = rs.getNullableLong("created_by_account_id"),
                createdAt = rs.getObject("created_at", LocalDateTime::class.java).toInstant(ZoneOffset.UTC),
                updatedAt = rs.getObject("updated_at", LocalDateTime::class.java).toInstant(ZoneOffset.UTC),
                lastSyncedAt = rs.getNullableInstant("last_synced_at"),
            )
        }
    }
}
