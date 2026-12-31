package com.kmpc.accesslog.infrastructure.persistence

import com.kmpc.accesslog.application.port.AccessLogHourlyStatPort
import com.kmpc.accesslog.application.port.AccessLogHourlyStatRecord
import com.kmpc.accesslog.application.port.HourlyStatQueryCriteria
import com.kmpc.accesslog.application.port.HourlyStatQueryResult
import com.kmpc.accesslog.application.port.HourlyStatSeriesPoint
import com.kmpc.accesslog.domain.AccessLogRiskEvaluator
import com.kmpc.accesslog.domain.AccessScope
import com.kmpc.accesslog.domain.LatencyWindowBucket
import com.kmpc.accesslog.domain.PercentileCalculator
import com.kmpc.accesslog.domain.RiskAccountSignal
import com.kmpc.accesslog.domain.RiskIpSignal
import org.springframework.jdbc.core.BatchPreparedStatementSetter
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt

/**
 * 基于平台库 `platformJdbcTemplate` 的小时级预聚合与风险采样仓库。
 *
 * - MySQL 8 无内置 `PERCENTILE_CONT`，因此在 Kotlin 层按归一化分组精确计算 P95/P99 后幂等 upsert。
 * - `platform_admin = 1` 的记录在预聚合时强制归入 `PLATFORM` 维度，确保租户视角天然隔离（ACC-DEC-03 / ACC-DEC-04）。
 */
class JdbcAccessLogHourlyStatRepository(
    private val jdbc: JdbcTemplate,
    private val clock: Clock = Clock.systemUTC(),
) : AccessLogHourlyStatPort {

    override fun aggregateHour(hourStart: Instant): Int {
        val bucketHour = hourStart.truncatedTo(ChronoUnit.HOURS)
        val bucketEnd = bucketHour.plus(Duration.ofHours(1))

        val rows = jdbc.query(
            """
            SELECT
                access_scope, platform_admin, resolved_tenant_id, requested_tenant_id, campus_id,
                route_pattern, request_uri, ip_country, ip_province,
                client_ip, account_id, http_status, duration_ms, is_slow
            FROM p_access_log
            WHERE occurred_at >= ? AND occurred_at < ?
            """.trimIndent(),
            RAW_AGGREGATE_ROW_MAPPER,
            toUtcDateTime(bucketHour),
            toUtcDateTime(bucketEnd),
        )

        if (rows.isEmpty()) return 0

        val now = clock.instant()
        val groups = LinkedHashMap<GroupKey, GroupAccumulator>()

        for (row in rows) {
            val effectiveScope = if (row.platformAdmin) AccessScope.PLATFORM else row.accessScope
            val tenantKey = row.resolvedTenantId ?: 0L
            val campusKey = row.campusId ?: 0L
            val routeDisplay = (row.routePattern?.takeIf { it.isNotBlank() } ?: row.requestUri).trim().take(255)
            val countryDisplay = row.ipCountry?.trim().orEmpty().take(64)
            val provinceDisplay = row.ipProvince?.trim().orEmpty().take(64)

            // 与 MySQL utf8mb4_unicode_ci 唯一键大小写不敏感语义保持一致，避免同批内碰撞。
            val key = GroupKey(
                bucketHour = bucketHour,
                accessScope = effectiveScope,
                tenantKey = tenantKey,
                campusKey = campusKey,
                routeNorm = routeDisplay.lowercase(),
                countryNorm = countryDisplay.lowercase(),
                provinceNorm = provinceDisplay.lowercase(),
            )
            val acc = groups.getOrPut(key) {
                GroupAccumulator(
                    bucketHour = bucketHour,
                    accessScope = effectiveScope,
                    tenantKey = tenantKey,
                    campusKey = campusKey,
                    routePattern = routeDisplay,
                    ipCountry = countryDisplay,
                    ipProvince = provinceDisplay,
                    resolvedTenantId = row.resolvedTenantId,
                    campusId = row.campusId,
                )
            }
            acc.add(row)
        }

        val records = groups.values.map { it.toRecord(now) }
        upsertBatch(records)
        return records.size
    }

    override fun query(criteria: HourlyStatQueryCriteria): HourlyStatQueryResult {
        val clauses = mutableListOf<String>()
        val args = mutableListOf<Any>()

        criteria.startTime?.let {
            clauses += "bucket_hour >= ?"
            args += toUtcDateTime(it.truncatedTo(ChronoUnit.HOURS))
        }
        criteria.endTime?.let {
            clauses += "bucket_hour <= ?"
            args += toUtcDateTime(it)
        }
        criteria.tenantId?.let {
            clauses += "tenant_key = ?"
            args += it
        }
        criteria.campusId?.let {
            clauses += "campus_key = ?"
            args += it
        }
        criteria.routePattern?.trim()?.takeIf { it.isNotEmpty() }?.let {
            clauses += "route_pattern LIKE ?"
            args += "%$it%"
        }
        criteria.accessScopes?.takeIf { it.isNotEmpty() }?.let { scopes ->
            val placeholders = scopes.joinToString(",") { "?" }
            clauses += "access_scope IN ($placeholders)"
            scopes.forEach { args += it.name }
        }

        val whereClause = if (clauses.isEmpty()) "" else "WHERE " + clauses.joinToString(" AND ")
        val safeLimit = criteria.limit.coerceIn(1, 2_000)
        val queryArgs = args + safeLimit

        val items = jdbc.query(
            """
            SELECT $SELECT_COLUMNS
            FROM p_access_log_hourly_stat
            $whereClause
            ORDER BY bucket_hour ASC, total_requests DESC, id ASC
            LIMIT ?
            """.trimIndent(),
            HOURLY_STAT_ROW_MAPPER,
            *queryArgs.toTypedArray(),
        )

        if (items.isEmpty()) {
            return HourlyStatQueryResult(
                items = emptyList(),
                series = emptyList(),
                totalRequests = 0L,
                error4xxCount = 0L,
                error5xxCount = 0L,
                slowCount = 0L,
                avgDurationMs = 0,
                p95DurationMs = 0,
                p99DurationMs = 0,
                maxDurationMs = 0,
            )
        }

        val series = items
            .groupBy { it.bucketHour }
            .toSortedMap()
            .map { (bucket, group) ->
                val totalReqs = group.sumOf { it.totalRequests }
                val totalDuration = group.sumOf { it.totalDurationMs }
                HourlyStatSeriesPoint(
                    bucketHour = bucket,
                    totalRequests = totalReqs,
                    error4xxCount = group.sumOf { it.error4xxCount },
                    error5xxCount = group.sumOf { it.error5xxCount },
                    slowCount = group.sumOf { it.slowCount },
                    avgDurationMs = if (totalReqs > 0) (totalDuration.toDouble() / totalReqs).roundToInt() else 0,
                    p95DurationMs = group.maxOf { it.p95DurationMs },
                    p99DurationMs = group.maxOf { it.p99DurationMs },
                    maxDurationMs = group.maxOf { it.maxDurationMs },
                    uniqueIpCount = group.sumOf { it.uniqueIpCount },
                    uniqueAccountCount = group.sumOf { it.uniqueAccountCount },
                    riskAuthFailCount = group.sumOf { it.riskAuthFailCount },
                    riskScan404Count = group.sumOf { it.riskScan404Count },
                    riskForbiddenCount = group.sumOf { it.riskForbiddenCount },
                )
            }

        val totalReqs = items.sumOf { it.totalRequests }
        val totalDuration = items.sumOf { it.totalDurationMs }
        return HourlyStatQueryResult(
            items = items,
            series = series,
            totalRequests = totalReqs,
            error4xxCount = items.sumOf { it.error4xxCount },
            error5xxCount = items.sumOf { it.error5xxCount },
            slowCount = items.sumOf { it.slowCount },
            avgDurationMs = if (totalReqs > 0) (totalDuration.toDouble() / totalReqs).roundToInt() else 0,
            p95DurationMs = items.maxOf { it.p95DurationMs },
            p99DurationMs = items.maxOf { it.p99DurationMs },
            maxDurationMs = items.maxOf { it.maxDurationMs },
        )
    }

    override fun loadRiskIpSignals(startTime: Instant, endTime: Instant, limit: Int): List<RiskIpSignal> {
        val safeLimit = limit.coerceIn(1, 1_000)
        return jdbc.query(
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
                COALESCE(SUM(CASE WHEN requested_tenant_id IS NOT NULL AND TRIM(requested_tenant_id) <> ''
                    AND (resolved_tenant_id IS NULL
                        OR CONVERT(TRIM(requested_tenant_id) USING utf8mb4) COLLATE utf8mb4_bin
                           <> CONVERT(CAST(resolved_tenant_id AS CHAR) USING utf8mb4) COLLATE utf8mb4_bin)
                    THEN 1 ELSE 0 END), 0) AS cross_tenant_cnt,
                COUNT(DISTINCT requested_tenant_id) AS distinct_tenants,
                COUNT(DISTINCT account_id) AS distinct_accounts
            FROM p_access_log
            WHERE occurred_at >= ? AND occurred_at <= ?
            GROUP BY client_ip
            ORDER BY (s401 + s403 + s404 + cross_tenant_cnt) DESC, total_requests DESC
            LIMIT ?
            """.trimIndent(),
            { rs, _ ->
                RiskIpSignal(
                    clientIp = rs.getString("client_ip"),
                    country = rs.getString("country"),
                    province = rs.getString("province"),
                    city = rs.getString("city"),
                    totalRequests = rs.getLong("total_requests"),
                    status401Count = rs.getLong("s401"),
                    status403Count = rs.getLong("s403"),
                    status404Count = rs.getLong("s404"),
                    status5xxCount = rs.getLong("s5xx"),
                    crossTenantProbeCount = rs.getLong("cross_tenant_cnt"),
                    distinctRequestedTenants = rs.getLong("distinct_tenants"),
                    distinctAccounts = rs.getLong("distinct_accounts"),
                )
            },
            toUtcDateTime(startTime),
            toUtcDateTime(endTime),
            safeLimit,
        )
    }

    override fun loadRiskAccountSignals(startTime: Instant, endTime: Instant, limit: Int): List<RiskAccountSignal> {
        val safeLimit = limit.coerceIn(1, 1_000)
        return jdbc.query(
            """
            SELECT
                account_id,
                COUNT(*) AS total_requests,
                COALESCE(SUM(CASE WHEN http_status = 401 THEN 1 ELSE 0 END), 0) AS s401,
                COALESCE(SUM(CASE WHEN http_status = 403 THEN 1 ELSE 0 END), 0) AS s403,
                COUNT(DISTINCT client_ip) AS distinct_ips
            FROM p_access_log
            WHERE account_id IS NOT NULL AND occurred_at >= ? AND occurred_at <= ?
            GROUP BY account_id
            ORDER BY s401 DESC, s403 DESC, total_requests DESC
            LIMIT ?
            """.trimIndent(),
            { rs, _ ->
                RiskAccountSignal(
                    accountId = rs.getLong("account_id"),
                    totalRequests = rs.getLong("total_requests"),
                    status401Count = rs.getLong("s401"),
                    status403Count = rs.getLong("s403"),
                    distinctIps = rs.getLong("distinct_ips"),
                )
            },
            toUtcDateTime(startTime),
            toUtcDateTime(endTime),
            safeLimit,
        )
    }

    override fun loadLatencyWindowBuckets(
        startTime: Instant,
        endTime: Instant,
        windowMinutes: Int,
    ): List<LatencyWindowBucket> {
        val safeMinutes = windowMinutes.coerceIn(1, 60)
        val windowSeconds = safeMinutes * 60L

        val samples = jdbc.query(
            """
            SELECT occurred_at, duration_ms, is_slow
            FROM p_access_log
            WHERE occurred_at >= ? AND occurred_at <= ?
            ORDER BY occurred_at ASC
            LIMIT ?
            """.trimIndent(),
            { rs, _ ->
                LatencySampleRow(
                    occurredAt = rs.getObject("occurred_at", LocalDateTime::class.java).toInstant(ZoneOffset.UTC),
                    durationMs = rs.getInt("duration_ms"),
                    isSlow = rs.getBoolean("is_slow"),
                )
            },
            toUtcDateTime(startTime),
            toUtcDateTime(endTime),
            MAX_LATENCY_SAMPLE_ROWS,
        )

        if (samples.isEmpty()) return emptyList()

        val grouped = LinkedHashMap<Instant, LatencyBucketAccumulator>()
        for (sample in samples) {
            val epochSec = sample.occurredAt.epochSecond
            val bucketEpoch = (epochSec / windowSeconds) * windowSeconds
            val bucketStart = Instant.ofEpochSecond(bucketEpoch)
            val acc = grouped.getOrPut(bucketStart) {
                LatencyBucketAccumulator(
                    windowStart = bucketStart,
                    windowEnd = bucketStart.plusSeconds(windowSeconds),
                )
            }
            acc.totalRequests++
            if (sample.isSlow) acc.slowCount++
            acc.durationsMs += sample.durationMs
        }

        return grouped.values.map {
            LatencyWindowBucket(
                windowStart = it.windowStart,
                windowEnd = it.windowEnd,
                totalRequests = it.totalRequests,
                slowCount = it.slowCount,
                durationsMs = it.durationsMs,
            )
        }
    }

    private fun upsertBatch(records: List<AccessLogHourlyStatRecord>) {
        if (records.isEmpty()) return
        jdbc.batchUpdate(
            UPSERT_SQL,
            object : BatchPreparedStatementSetter {
                override fun setValues(ps: PreparedStatement, i: Int) {
                    val r = records[i]
                    ps.setObject(1, toUtcDateTime(r.bucketHour))
                    ps.setString(2, r.accessScope.name)
                    ps.setLong(3, r.tenantKey)
                    ps.setLong(4, r.campusKey)
                    ps.setString(5, r.routePattern)
                    ps.setString(6, r.ipCountry)
                    ps.setString(7, r.ipProvince)
                    setNullableLong(ps, 8, r.resolvedTenantId)
                    setNullableLong(ps, 9, r.campusId)
                    ps.setLong(10, r.totalRequests)
                    ps.setLong(11, r.error4xxCount)
                    ps.setLong(12, r.error5xxCount)
                    ps.setLong(13, r.slowCount)
                    ps.setLong(14, r.totalDurationMs)
                    ps.setInt(15, r.avgDurationMs)
                    ps.setInt(16, r.p95DurationMs)
                    ps.setInt(17, r.p99DurationMs)
                    ps.setInt(18, r.maxDurationMs)
                    ps.setInt(19, r.uniqueIpCount)
                    ps.setInt(20, r.uniqueAccountCount)
                    ps.setLong(21, r.riskAuthFailCount)
                    ps.setLong(22, r.riskScan404Count)
                    ps.setLong(23, r.riskForbiddenCount)
                    ps.setObject(24, toUtcDateTime(r.updatedAt))
                }

                override fun getBatchSize(): Int = records.size
            },
        )
    }

    private data class RawAggregateRow(
        val accessScope: AccessScope,
        val platformAdmin: Boolean,
        val resolvedTenantId: Long?,
        val requestedTenantId: String?,
        val campusId: Long?,
        val routePattern: String?,
        val requestUri: String,
        val ipCountry: String?,
        val ipProvince: String?,
        val clientIp: String,
        val accountId: Long?,
        val httpStatus: Int,
        val durationMs: Int,
        val isSlow: Boolean,
    )

    private data class GroupKey(
        val bucketHour: Instant,
        val accessScope: AccessScope,
        val tenantKey: Long,
        val campusKey: Long,
        val routeNorm: String,
        val countryNorm: String,
        val provinceNorm: String,
    )

    private class GroupAccumulator(
        val bucketHour: Instant,
        val accessScope: AccessScope,
        val tenantKey: Long,
        val campusKey: Long,
        val routePattern: String,
        val ipCountry: String,
        val ipProvince: String,
        val resolvedTenantId: Long?,
        val campusId: Long?,
    ) {
        private var totalRequests = 0L
        private var error4xxCount = 0L
        private var error5xxCount = 0L
        private var slowCount = 0L
        private var riskAuthFailCount = 0L
        private var riskScan404Count = 0L
        private var riskForbiddenCount = 0L
        private val durations = mutableListOf<Int>()
        private val uniqueIps = HashSet<String>()
        private val uniqueAccounts = HashSet<Long>()

        fun add(row: RawAggregateRow) {
            totalRequests++
            if (row.httpStatus in 400..499) error4xxCount++
            if (row.httpStatus >= 500) error5xxCount++
            if (row.isSlow) slowCount++
            if (row.httpStatus == 401) riskAuthFailCount++
            if (row.httpStatus == 404) riskScan404Count++
            if (row.httpStatus == 403 || AccessLogRiskEvaluator.isCrossTenantProbe(row.requestedTenantId, row.resolvedTenantId)) {
                riskForbiddenCount++
            }
            durations += row.durationMs
            uniqueIps += row.clientIp
            row.accountId?.let { uniqueAccounts += it }
        }

        fun toRecord(updatedAt: Instant): AccessLogHourlyStatRecord {
            val percentiles = PercentileCalculator.summarize(durations)
            return AccessLogHourlyStatRecord(
                bucketHour = bucketHour,
                accessScope = accessScope,
                tenantKey = tenantKey,
                campusKey = campusKey,
                routePattern = routePattern,
                ipCountry = ipCountry,
                ipProvince = ipProvince,
                resolvedTenantId = resolvedTenantId,
                campusId = campusId,
                totalRequests = totalRequests,
                error4xxCount = error4xxCount,
                error5xxCount = error5xxCount,
                slowCount = slowCount,
                totalDurationMs = percentiles.totalMs,
                avgDurationMs = percentiles.avgMs,
                p95DurationMs = percentiles.p95Ms,
                p99DurationMs = percentiles.p99Ms,
                maxDurationMs = percentiles.maxMs,
                uniqueIpCount = uniqueIps.size,
                uniqueAccountCount = uniqueAccounts.size,
                riskAuthFailCount = riskAuthFailCount,
                riskScan404Count = riskScan404Count,
                riskForbiddenCount = riskForbiddenCount,
                updatedAt = updatedAt,
            )
        }
    }

    private data class LatencySampleRow(
        val occurredAt: Instant,
        val durationMs: Int,
        val isSlow: Boolean,
    )

    private class LatencyBucketAccumulator(
        val windowStart: Instant,
        val windowEnd: Instant,
        var totalRequests: Long = 0L,
        var slowCount: Long = 0L,
        val durationsMs: MutableList<Int> = mutableListOf(),
    )

    private companion object {
        const val MAX_LATENCY_SAMPLE_ROWS = 100_000

        fun toUtcDateTime(instant: Instant): LocalDateTime =
            LocalDateTime.ofInstant(instant, ZoneOffset.UTC)

        fun setNullableLong(ps: PreparedStatement, index: Int, value: Long?) {
            if (value == null) ps.setNull(index, Types.BIGINT) else ps.setLong(index, value)
        }

        fun ResultSet.getNullableLong(column: String): Long? {
            val v = getLong(column)
            return if (wasNull()) null else v
        }

        const val SELECT_COLUMNS = """
            bucket_hour, access_scope, tenant_key, campus_key, route_pattern, ip_country, ip_province,
            resolved_tenant_id, campus_id,
            total_requests, error_4xx_count, error_5xx_count, slow_count,
            total_duration_ms, avg_duration_ms, p95_duration_ms, p99_duration_ms, max_duration_ms,
            unique_ip_count, unique_account_count,
            risk_auth_fail_count, risk_scan_404_count, risk_forbidden_count,
            updated_at
        """

        const val UPSERT_SQL = """
            INSERT INTO p_access_log_hourly_stat (
                bucket_hour, access_scope, tenant_key, campus_key, route_pattern, ip_country, ip_province,
                resolved_tenant_id, campus_id,
                total_requests, error_4xx_count, error_5xx_count, slow_count,
                total_duration_ms, avg_duration_ms, p95_duration_ms, p99_duration_ms, max_duration_ms,
                unique_ip_count, unique_account_count,
                risk_auth_fail_count, risk_scan_404_count, risk_forbidden_count,
                updated_at
            ) VALUES (
                ?, ?, ?, ?, ?, ?, ?,
                ?, ?,
                ?, ?, ?, ?,
                ?, ?, ?, ?, ?,
                ?, ?,
                ?, ?, ?,
                ?
            )
            ON DUPLICATE KEY UPDATE
                resolved_tenant_id = VALUES(resolved_tenant_id),
                campus_id = VALUES(campus_id),
                total_requests = VALUES(total_requests),
                error_4xx_count = VALUES(error_4xx_count),
                error_5xx_count = VALUES(error_5xx_count),
                slow_count = VALUES(slow_count),
                total_duration_ms = VALUES(total_duration_ms),
                avg_duration_ms = VALUES(avg_duration_ms),
                p95_duration_ms = VALUES(p95_duration_ms),
                p99_duration_ms = VALUES(p99_duration_ms),
                max_duration_ms = VALUES(max_duration_ms),
                unique_ip_count = VALUES(unique_ip_count),
                unique_account_count = VALUES(unique_account_count),
                risk_auth_fail_count = VALUES(risk_auth_fail_count),
                risk_scan_404_count = VALUES(risk_scan_404_count),
                risk_forbidden_count = VALUES(risk_forbidden_count),
                updated_at = VALUES(updated_at)
        """

        val RAW_AGGREGATE_ROW_MAPPER = RowMapper { rs, _ ->
            RawAggregateRow(
                accessScope = runCatching { AccessScope.valueOf(rs.getString("access_scope")) }
                    .getOrDefault(AccessScope.ANONYMOUS),
                platformAdmin = rs.getBoolean("platform_admin"),
                resolvedTenantId = rs.getNullableLong("resolved_tenant_id"),
                requestedTenantId = rs.getString("requested_tenant_id"),
                campusId = rs.getNullableLong("campus_id"),
                routePattern = rs.getString("route_pattern"),
                requestUri = rs.getString("request_uri"),
                ipCountry = rs.getString("ip_country"),
                ipProvince = rs.getString("ip_province"),
                clientIp = rs.getString("client_ip"),
                accountId = rs.getNullableLong("account_id"),
                httpStatus = rs.getInt("http_status"),
                durationMs = rs.getInt("duration_ms"),
                isSlow = rs.getBoolean("is_slow"),
            )
        }

        val HOURLY_STAT_ROW_MAPPER = RowMapper { rs, _ ->
            AccessLogHourlyStatRecord(
                bucketHour = rs.getObject("bucket_hour", LocalDateTime::class.java).toInstant(ZoneOffset.UTC),
                accessScope = runCatching { AccessScope.valueOf(rs.getString("access_scope")) }
                    .getOrDefault(AccessScope.ANONYMOUS),
                tenantKey = rs.getLong("tenant_key"),
                campusKey = rs.getLong("campus_key"),
                routePattern = rs.getString("route_pattern"),
                ipCountry = rs.getString("ip_country"),
                ipProvince = rs.getString("ip_province"),
                resolvedTenantId = rs.getNullableLong("resolved_tenant_id"),
                campusId = rs.getNullableLong("campus_id"),
                totalRequests = rs.getLong("total_requests"),
                error4xxCount = rs.getLong("error_4xx_count"),
                error5xxCount = rs.getLong("error_5xx_count"),
                slowCount = rs.getLong("slow_count"),
                totalDurationMs = rs.getLong("total_duration_ms"),
                avgDurationMs = rs.getInt("avg_duration_ms"),
                p95DurationMs = rs.getInt("p95_duration_ms"),
                p99DurationMs = rs.getInt("p99_duration_ms"),
                maxDurationMs = rs.getInt("max_duration_ms"),
                uniqueIpCount = rs.getInt("unique_ip_count"),
                uniqueAccountCount = rs.getInt("unique_account_count"),
                riskAuthFailCount = rs.getLong("risk_auth_fail_count"),
                riskScan404Count = rs.getLong("risk_scan_404_count"),
                riskForbiddenCount = rs.getLong("risk_forbidden_count"),
                updatedAt = rs.getObject("updated_at", LocalDateTime::class.java).toInstant(ZoneOffset.UTC),
            )
        }
    }
}
