package com.kmpc.accesslog.infrastructure.persistence

import com.kmpc.accesslog.application.port.AccessLogOverview
import com.kmpc.accesslog.application.port.AccessLogPageResult
import com.kmpc.accesslog.application.port.AccessLogQueryCriteria
import com.kmpc.accesslog.application.port.AccessLogQueryPort
import com.kmpc.accesslog.application.port.AccessLogWriterPort
import com.kmpc.accesslog.application.port.ApiMetricItem
import com.kmpc.accesslog.application.port.ApiMetricSortBy
import com.kmpc.accesslog.application.port.ClientTypeCountItem
import com.kmpc.accesslog.application.port.HourlyTrendItem
import com.kmpc.accesslog.application.port.RegionCountItem
import com.kmpc.accesslog.application.port.SecurityAlertsSummary
import com.kmpc.accesslog.application.port.SuspiciousIpItem
import com.kmpc.accesslog.domain.AccessLogEntry
import com.kmpc.accesslog.domain.AccessScope
import com.kmpc.accesslog.domain.ClientType
import com.kmpc.accesslog.domain.IpRegion
import org.springframework.jdbc.core.BatchPreparedStatementSetter
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * 基于平台库 `platformJdbcTemplate` 的访问日志仓库实现。
 *
 * 写路径走 `batchUpdate` 高吞吐落库；读路径按权限裁决后的条件拼接参数化 SQL（零字符串拼接注入风险）。
 */
class JdbcAccessLogRepository(
    private val jdbc: JdbcTemplate,
) : AccessLogWriterPort, AccessLogQueryPort {

    override fun insertBatch(entries: List<AccessLogEntry>) {
        if (entries.isEmpty()) return
        jdbc.batchUpdate(
            INSERT_SQL,
            object : BatchPreparedStatementSetter {
                override fun setValues(ps: PreparedStatement, i: Int) {
                    val e = entries[i]
                    ps.setString(1, e.requestId.take(64))
                    ps.setObject(2, toUtcDateTime(e.occurredAt))
                    ps.setString(3, e.clientIp.take(45))
                    setNullableString(ps, 4, e.region.country?.take(64))
                    setNullableString(ps, 5, e.region.province?.take(64))
                    setNullableString(ps, 6, e.region.city?.take(64))
                    setNullableString(ps, 7, e.region.isp?.take(64))
                    ps.setString(8, e.accessScope.name)
                    setNullableLong(ps, 9, e.accountId)
                    setNullableLong(ps, 10, e.employeeId)
                    setNullableString(ps, 11, e.employeeName?.take(64))
                    ps.setBoolean(12, e.platformAdmin)
                    setNullableString(ps, 13, e.requestedTenantId?.take(64))
                    setNullableLong(ps, 14, e.resolvedTenantId)
                    setNullableLong(ps, 15, e.campusId)
                    ps.setString(16, e.httpMethod.take(10))
                    setNullableString(ps, 17, e.host?.take(128))
                    ps.setString(18, e.requestUri.take(512))
                    setNullableString(ps, 19, e.routePattern?.take(255))
                    setNullableString(ps, 20, e.queryParams?.take(1024))
                    setNullableString(ps, 21, e.requestBody?.take(2048))
                    ps.setLong(22, e.requestBytes)
                    setNullableString(ps, 23, e.userAgent?.take(512))
                    ps.setString(24, e.clientType.name)
                    setNullableString(ps, 25, e.referer?.take(512))
                    ps.setInt(26, e.httpStatus)
                    setNullableString(ps, 27, e.errorCode?.take(64))
                    setNullableString(ps, 28, e.exceptionClass?.take(128))
                    setNullableString(ps, 29, e.exceptionMessage?.take(512))
                    setNullableString(ps, 30, e.exceptionStack?.take(4000))
                    ps.setInt(31, e.durationMs)
                    ps.setLong(32, e.responseBytes)
                    ps.setBoolean(33, e.isSlow)
                }

                override fun getBatchSize(): Int = entries.size
            },
        )
    }

    override fun deleteBefore(cutoff: Instant, batchLimit: Int): Int {
        val safeLimit = batchLimit.coerceIn(1, 50_000)
        return jdbc.update(
            "DELETE FROM p_access_log WHERE occurred_at < ? ORDER BY occurred_at ASC LIMIT ?",
        ) { ps ->
            ps.setObject(1, toUtcDateTime(cutoff))
            ps.setInt(2, safeLimit)
        }
    }

    override fun search(criteria: AccessLogQueryCriteria): AccessLogPageResult {
        val where = buildWhere(criteria)
        val total = jdbc.queryForObject(
            "SELECT COUNT(*) FROM p_access_log ${where.clause}",
            Long::class.java,
            *where.args.toTypedArray(),
        ) ?: 0L

        if (total == 0L) {
            return AccessLogPageResult(items = emptyList(), total = 0, page = criteria.page, size = criteria.size)
        }

        val offset = (criteria.page - 1) * criteria.size
        val queryArgs = where.args + listOf(criteria.size, offset)
        val items = jdbc.query(
            """
            SELECT $SELECT_COLUMNS
            FROM p_access_log
            ${where.clause}
            ORDER BY occurred_at DESC, id DESC
            LIMIT ? OFFSET ?
            """.trimIndent(),
            ENTRY_ROW_MAPPER,
            *queryArgs.toTypedArray(),
        )
        return AccessLogPageResult(items = items, total = total, page = criteria.page, size = criteria.size)
    }

    override fun findById(id: Long): AccessLogEntry? =
        jdbc.query(
            "SELECT $SELECT_COLUMNS FROM p_access_log WHERE id = ?",
            ENTRY_ROW_MAPPER,
            id,
        ).firstOrNull()

    override fun findByRequestId(requestId: String): AccessLogEntry? =
        jdbc.query(
            "SELECT $SELECT_COLUMNS FROM p_access_log WHERE request_id = ? ORDER BY occurred_at DESC, id DESC LIMIT 1",
            ENTRY_ROW_MAPPER,
            requestId,
        ).firstOrNull()

    override fun overview(criteria: AccessLogQueryCriteria): AccessLogOverview {
        val where = buildWhere(criteria)
        val args = where.args.toTypedArray()

        val summary = jdbc.queryForObject(
            """
            SELECT
                COUNT(*) AS total_requests,
                COUNT(DISTINCT client_ip) AS unique_ips,
                COUNT(DISTINCT account_id) AS unique_accounts,
                COUNT(DISTINCT resolved_tenant_id) AS active_tenants,
                COALESCE(SUM(CASE WHEN http_status BETWEEN 400 AND 499 THEN 1 ELSE 0 END), 0) AS err_4xx,
                COALESCE(SUM(CASE WHEN http_status >= 500 THEN 1 ELSE 0 END), 0) AS err_5xx,
                COALESCE(SUM(CASE WHEN is_slow = 1 THEN 1 ELSE 0 END), 0) AS slow_cnt,
                COALESCE(ROUND(AVG(duration_ms)), 0) AS avg_ms,
                COALESCE(MAX(duration_ms), 0) AS max_ms
            FROM p_access_log
            ${where.clause}
            """.trimIndent(),
            { rs, _ ->
                OverviewTotals(
                    totalRequests = rs.getLong("total_requests"),
                    uniqueIps = rs.getLong("unique_ips"),
                    uniqueAccounts = rs.getLong("unique_accounts"),
                    activeTenants = rs.getLong("active_tenants"),
                    error4xxCount = rs.getLong("err_4xx"),
                    error5xxCount = rs.getLong("err_5xx"),
                    slowCount = rs.getLong("slow_cnt"),
                    avgDurationMs = rs.getLong("avg_ms"),
                    maxDurationMs = rs.getInt("max_ms"),
                )
            },
            *args,
        )

        val topRegions = jdbc.query(
            """
            SELECT COALESCE(ip_province, '未知') AS province, ip_city AS city, COUNT(*) AS cnt
            FROM p_access_log
            ${where.clause}
            GROUP BY COALESCE(ip_province, '未知'), ip_city
            ORDER BY cnt DESC
            LIMIT 10
            """.trimIndent(),
            { rs, _ ->
                RegionCountItem(
                    province = rs.getString("province"),
                    city = rs.getString("city"),
                    count = rs.getLong("cnt"),
                )
            },
            *args,
        )

        val clientTypes = jdbc.query(
            """
            SELECT client_type, COUNT(*) AS cnt
            FROM p_access_log
            ${where.clause}
            GROUP BY client_type
            ORDER BY cnt DESC
            """.trimIndent(),
            { rs, _ ->
                ClientTypeCountItem(
                    clientType = rs.getString("client_type"),
                    count = rs.getLong("cnt"),
                )
            },
            *args,
        )

        val hourlyTrend = jdbc.query(
            """
            SELECT
                DATE_FORMAT(occurred_at, '%Y-%m-%d %H:00') AS hour_bucket,
                COUNT(*) AS total_requests,
                COALESCE(SUM(CASE WHEN http_status >= 400 THEN 1 ELSE 0 END), 0) AS err_requests,
                COALESCE(SUM(CASE WHEN is_slow = 1 THEN 1 ELSE 0 END), 0) AS slow_requests,
                COALESCE(ROUND(AVG(duration_ms)), 0) AS avg_ms
            FROM p_access_log
            ${where.clause}
            GROUP BY hour_bucket
            ORDER BY hour_bucket ASC
            LIMIT 168
            """.trimIndent(),
            { rs, _ ->
                HourlyTrendItem(
                    hourBucket = rs.getString("hour_bucket"),
                    totalRequests = rs.getLong("total_requests"),
                    errorRequests = rs.getLong("err_requests"),
                    slowRequests = rs.getLong("slow_requests"),
                    avgDurationMs = rs.getLong("avg_ms"),
                )
            },
            *args,
        )

        return AccessLogOverview(
            totalRequests = summary.totalRequests,
            uniqueIps = summary.uniqueIps,
            uniqueAccounts = summary.uniqueAccounts,
            activeTenants = summary.activeTenants,
            error4xxCount = summary.error4xxCount,
            error5xxCount = summary.error5xxCount,
            slowCount = summary.slowCount,
            avgDurationMs = summary.avgDurationMs,
            maxDurationMs = summary.maxDurationMs,
            topRegions = topRegions,
            clientTypes = clientTypes,
            hourlyTrend = hourlyTrend,
        )
    }

    override fun apiMetrics(criteria: AccessLogQueryCriteria, sortBy: ApiMetricSortBy, limit: Int): List<ApiMetricItem> {
        val where = buildWhere(criteria)
        val orderBy = when (sortBy) {
            ApiMetricSortBy.COUNT -> "total_requests DESC"
            ApiMetricSortBy.AVG_DURATION -> "avg_ms DESC"
            ApiMetricSortBy.SLOW_COUNT -> "slow_cnt DESC, avg_ms DESC"
            ApiMetricSortBy.ERROR_RATE -> "(err_4xx + err_5xx) / GREATEST(total_requests, 1) DESC, total_requests DESC"
        }
        val args = where.args + listOf(limit)
        return jdbc.query(
            """
            SELECT
                http_method,
                COALESCE(route_pattern, request_uri) AS route_key,
                COUNT(*) AS total_requests,
                COALESCE(SUM(CASE WHEN http_status BETWEEN 400 AND 499 THEN 1 ELSE 0 END), 0) AS err_4xx,
                COALESCE(SUM(CASE WHEN http_status >= 500 THEN 1 ELSE 0 END), 0) AS err_5xx,
                COALESCE(SUM(CASE WHEN is_slow = 1 THEN 1 ELSE 0 END), 0) AS slow_cnt,
                COALESCE(ROUND(AVG(duration_ms)), 0) AS avg_ms,
                COALESCE(MAX(duration_ms), 0) AS max_ms,
                COALESCE(ROUND(AVG(response_bytes)), 0) AS avg_resp_bytes
            FROM p_access_log
            ${where.clause}
            GROUP BY http_method, route_key
            ORDER BY $orderBy
            LIMIT ?
            """.trimIndent(),
            { rs, _ ->
                ApiMetricItem(
                    httpMethod = rs.getString("http_method"),
                    routePattern = rs.getString("route_key"),
                    totalRequests = rs.getLong("total_requests"),
                    error4xxCount = rs.getLong("err_4xx"),
                    error5xxCount = rs.getLong("err_5xx"),
                    slowCount = rs.getLong("slow_cnt"),
                    avgDurationMs = rs.getLong("avg_ms"),
                    maxDurationMs = rs.getInt("max_ms"),
                    avgResponseBytes = rs.getLong("avg_resp_bytes"),
                )
            },
            *args.toTypedArray(),
        )
    }

    override fun securityAlerts(startTime: Instant?, endTime: Instant?, limit: Int): SecurityAlertsSummary {
        val base = buildWhere(AccessLogQueryCriteria(startTime = startTime, endTime = endTime))
        val args = base.args.toTypedArray()

        val totals = jdbc.queryForObject(
            """
            SELECT
                COALESCE(SUM(CASE WHEN http_status IN (401, 403, 404)
                    OR (requested_tenant_id IS NOT NULL AND (resolved_tenant_id IS NULL OR CAST(requested_tenant_id AS BINARY) <> CAST(resolved_tenant_id AS BINARY)))
                    THEN 1 ELSE 0 END), 0) AS suspicious_cnt,
                COALESCE(SUM(CASE WHEN http_status = 401 THEN 1 ELSE 0 END), 0) AS s401,
                COALESCE(SUM(CASE WHEN http_status = 403 THEN 1 ELSE 0 END), 0) AS s403,
                COALESCE(SUM(CASE WHEN http_status = 404 THEN 1 ELSE 0 END), 0) AS s404,
                COALESCE(SUM(CASE WHEN requested_tenant_id IS NOT NULL
                    AND (resolved_tenant_id IS NULL OR CAST(requested_tenant_id AS BINARY) <> CAST(resolved_tenant_id AS BINARY))
                    THEN 1 ELSE 0 END), 0) AS cross_tenant_cnt,
                COALESCE(SUM(CASE WHEN ip_country IS NOT NULL AND ip_country NOT IN ('中国', '内网IP') THEN 1 ELSE 0 END), 0) AS overseas_cnt
            FROM p_access_log
            ${base.clause}
            """.trimIndent(),
            { rs, _ ->
                SecurityTotals(
                    totalSuspicious = rs.getLong("suspicious_cnt"),
                    s401 = rs.getLong("s401"),
                    s403 = rs.getLong("s403"),
                    s404 = rs.getLong("s404"),
                    crossTenant = rs.getLong("cross_tenant_cnt"),
                    overseas = rs.getLong("overseas_cnt"),
                )
            },
            *args,
        )

        val ipArgs = base.args + listOf(limit)
        val topIps = jdbc.query(
            """
            SELECT
                client_ip,
                MAX(ip_country) AS country,
                MAX(ip_province) AS province,
                MAX(ip_city) AS city,
                COUNT(*) AS total_requests,
                COALESCE(SUM(CASE WHEN http_status = 401 THEN 1 ELSE 0 END), 0) AS s401,
                COALESCE(SUM(CASE WHEN http_status = 403 THEN 1 ELSE 0 END), 0) AS s403,
                COALESCE(SUM(CASE WHEN http_status = 404 THEN 1 ELSE 0 END), 0) AS s404,
                COALESCE(SUM(CASE WHEN http_status >= 500 THEN 1 ELSE 0 END), 0) AS s5xx,
                COALESCE(SUM(CASE WHEN http_status IN (401, 403, 404) THEN 1 ELSE 0 END), 0) AS suspicious_cnt,
                COUNT(DISTINCT requested_tenant_id) AS distinct_tenants
            FROM p_access_log
            ${base.clause}
            GROUP BY client_ip
            HAVING suspicious_cnt > 0 OR distinct_tenants > 1
            ORDER BY suspicious_cnt DESC, total_requests DESC
            LIMIT ?
            """.trimIndent(),
            { rs, _ ->
                SuspiciousIpItem(
                    clientIp = rs.getString("client_ip"),
                    country = rs.getString("country"),
                    province = rs.getString("province"),
                    city = rs.getString("city"),
                    totalRequests = rs.getLong("total_requests"),
                    status401Count = rs.getLong("s401"),
                    status403Count = rs.getLong("s403"),
                    status404Count = rs.getLong("s404"),
                    status5xxCount = rs.getLong("s5xx"),
                    distinctRequestedTenants = rs.getLong("distinct_tenants"),
                )
            },
            *ipArgs.toTypedArray(),
        )

        return SecurityAlertsSummary(
            totalSuspiciousRequests = totals.totalSuspicious,
            status401Count = totals.s401,
            status403Count = totals.s403,
            status404Count = totals.s404,
            crossTenantProbeCount = totals.crossTenant,
            overseasRequestCount = totals.overseas,
            topSuspiciousIps = topIps,
        )
    }

    private fun buildWhere(criteria: AccessLogQueryCriteria): WhereClause {
        val clauses = mutableListOf<String>()
        val args = mutableListOf<Any>()

        criteria.startTime?.let {
            clauses += "occurred_at >= ?"
            args += toUtcDateTime(it)
        }
        criteria.endTime?.let {
            clauses += "occurred_at <= ?"
            args += toUtcDateTime(it)
        }
        criteria.tenantId?.let {
            clauses += "resolved_tenant_id = ?"
            args += it
        }
        criteria.campusId?.let {
            clauses += "campus_id = ?"
            args += it
        }
        criteria.accountId?.let {
            clauses += "account_id = ?"
            args += it
        }
        criteria.clientIp?.let {
            clauses += "client_ip = ?"
            args += it
        }
        criteria.province?.let {
            clauses += "ip_province = ?"
            args += it
        }
        criteria.city?.let {
            clauses += "ip_city = ?"
            args += it
        }
        criteria.routePattern?.let {
            clauses += "(route_pattern LIKE ? OR request_uri LIKE ?)"
            val like = "%$it%"
            args += like
            args += like
        }
        criteria.httpStatus?.let {
            clauses += "http_status = ?"
            args += it
        }
        criteria.errorCode?.let {
            clauses += "error_code = ?"
            args += it
        }
        criteria.accessScopes?.takeIf { it.isNotEmpty() }?.let { scopes ->
            val placeholders = scopes.joinToString(",") { "?" }
            clauses += "access_scope IN ($placeholders)"
            scopes.forEach { args += it.name }
        }
        criteria.isSlow?.let {
            clauses += "is_slow = ?"
            args += if (it) 1 else 0
        }
        if (criteria.onlySuspicious) {
            clauses += "(http_status IN (401, 403, 404) OR (requested_tenant_id IS NOT NULL AND (resolved_tenant_id IS NULL OR CAST(requested_tenant_id AS BINARY) <> CAST(resolved_tenant_id AS BINARY))))"
        }
        if (criteria.excludePlatformAdmin) {
            clauses += "platform_admin = 0"
        }

        val sql = if (clauses.isEmpty()) "" else "WHERE " + clauses.joinToString(" AND ")
        return WhereClause(sql, args)
    }

    private data class WhereClause(val clause: String, val args: List<Any>)

    private data class OverviewTotals(
        val totalRequests: Long = 0,
        val uniqueIps: Long = 0,
        val uniqueAccounts: Long = 0,
        val activeTenants: Long = 0,
        val error4xxCount: Long = 0,
        val error5xxCount: Long = 0,
        val slowCount: Long = 0,
        val avgDurationMs: Long = 0,
        val maxDurationMs: Int = 0,
    )

    private data class SecurityTotals(
        val totalSuspicious: Long = 0,
        val s401: Long = 0,
        val s403: Long = 0,
        val s404: Long = 0,
        val crossTenant: Long = 0,
        val overseas: Long = 0,
    )

    private companion object {
        fun toUtcDateTime(instant: Instant): LocalDateTime =
            LocalDateTime.ofInstant(instant, ZoneOffset.UTC)

        fun setNullableString(ps: PreparedStatement, index: Int, value: String?) {
            if (value == null) ps.setNull(index, Types.VARCHAR) else ps.setString(index, value)
        }

        fun setNullableLong(ps: PreparedStatement, index: Int, value: Long?) {
            if (value == null) ps.setNull(index, Types.BIGINT) else ps.setLong(index, value)
        }

        fun ResultSet.getNullableLong(column: String): Long? {
            val v = getLong(column)
            return if (wasNull()) null else v
        }

        const val SELECT_COLUMNS = """
            id, request_id, occurred_at, client_ip, ip_country, ip_province, ip_city, ip_isp,
            access_scope, account_id, employee_id, employee_name, platform_admin,
            requested_tenant_id, resolved_tenant_id, campus_id,
            http_method, host, request_uri, route_pattern, query_params, request_body, request_bytes,
            user_agent, client_type, referer,
            http_status, error_code, exception_class, exception_message, exception_stack,
            duration_ms, response_bytes, is_slow
        """

        const val INSERT_SQL = """
            INSERT INTO p_access_log (
                request_id, occurred_at, client_ip, ip_country, ip_province, ip_city, ip_isp,
                access_scope, account_id, employee_id, employee_name, platform_admin,
                requested_tenant_id, resolved_tenant_id, campus_id,
                http_method, host, request_uri, route_pattern, query_params, request_body, request_bytes,
                user_agent, client_type, referer,
                http_status, error_code, exception_class, exception_message, exception_stack,
                duration_ms, response_bytes, is_slow
            ) VALUES (
                ?, ?, ?, ?, ?, ?, ?,
                ?, ?, ?, ?, ?,
                ?, ?, ?,
                ?, ?, ?, ?, ?, ?, ?,
                ?, ?, ?,
                ?, ?, ?, ?, ?,
                ?, ?, ?
            )
        """

        val ENTRY_ROW_MAPPER = RowMapper { rs, _ ->
            AccessLogEntry(
                id = rs.getLong("id"),
                requestId = rs.getString("request_id"),
                occurredAt = rs.getObject("occurred_at", LocalDateTime::class.java).toInstant(ZoneOffset.UTC),
                clientIp = rs.getString("client_ip"),
                region = IpRegion(
                    country = rs.getString("ip_country"),
                    province = rs.getString("ip_province"),
                    city = rs.getString("ip_city"),
                    isp = rs.getString("ip_isp"),
                ),
                accessScope = runCatching { AccessScope.valueOf(rs.getString("access_scope")) }
                    .getOrDefault(AccessScope.ANONYMOUS),
                accountId = rs.getNullableLong("account_id"),
                employeeId = rs.getNullableLong("employee_id"),
                employeeName = rs.getString("employee_name"),
                platformAdmin = rs.getBoolean("platform_admin"),
                requestedTenantId = rs.getString("requested_tenant_id"),
                resolvedTenantId = rs.getNullableLong("resolved_tenant_id"),
                campusId = rs.getNullableLong("campus_id"),
                httpMethod = rs.getString("http_method"),
                host = rs.getString("host"),
                requestUri = rs.getString("request_uri"),
                routePattern = rs.getString("route_pattern"),
                queryParams = rs.getString("query_params"),
                requestBody = rs.getString("request_body"),
                requestBytes = rs.getLong("request_bytes"),
                userAgent = rs.getString("user_agent"),
                clientType = runCatching { ClientType.valueOf(rs.getString("client_type")) }
                    .getOrDefault(ClientType.OTHER),
                referer = rs.getString("referer"),
                httpStatus = rs.getInt("http_status"),
                errorCode = rs.getString("error_code"),
                exceptionClass = rs.getString("exception_class"),
                exceptionMessage = rs.getString("exception_message"),
                exceptionStack = rs.getString("exception_stack"),
                durationMs = rs.getInt("duration_ms"),
                responseBytes = rs.getLong("response_bytes"),
                isSlow = rs.getBoolean("is_slow"),
            )
        }
    }
}
