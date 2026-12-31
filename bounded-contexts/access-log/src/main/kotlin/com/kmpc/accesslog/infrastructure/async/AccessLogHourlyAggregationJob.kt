package com.kmpc.accesslog.infrastructure.async

import com.kmpc.accesslog.application.port.AccessLogHourlyStatPort
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * 访问日志小时级预聚合定时任务。
 *
 * 每轮回看最近 `lookbackHours` 个整点（含当前小时），幂等重算并 upsert 至 `p_access_log_hourly_stat`，
 * 兼容异步落库延迟到达的边界请求。可通过 `kmpc.access-log.hourly-aggregation-enabled=false` 关闭。
 */
class AccessLogHourlyAggregationJob(
    private val hourlyStatPort: AccessLogHourlyStatPort,
    private val lookbackHours: Int = 2,
    private val clock: Clock = Clock.systemUTC(),
) {
    @Scheduled(cron = "\${kmpc.access-log.hourly-aggregation-cron:0 5 * * * *}")
    fun runScheduled(): Int = runAggregation(clock.instant())

    fun runAggregation(now: Instant = clock.instant()): Int {
        val currentHour = now.truncatedTo(ChronoUnit.HOURS)
        val safeLookback = lookbackHours.coerceIn(1, 168)
        var totalUpserted = 0
        for (offset in safeLookback downTo 0) {
            val windowStart = currentHour.minus(Duration.ofHours(offset.toLong()))
            totalUpserted += aggregateWindowSafely(windowStart)
        }
        return totalUpserted
    }

    fun aggregateWindow(hourStart: Instant): Int =
        hourlyStatPort.aggregateHour(hourStart.truncatedTo(ChronoUnit.HOURS))

    private fun aggregateWindowSafely(hourStart: Instant): Int =
        try {
            val upserted = hourlyStatPort.aggregateHour(hourStart)
            if (upserted > 0) {
                log.info("已完成访问日志小时预聚合：window={}，写入分组={}", hourStart, upserted)
            }
            upserted
        } catch (ex: Exception) {
            log.warn("访问日志小时预聚合失败：window={}，原因={}", hourStart, ex.message)
            0
        }

    private companion object {
        val log = LoggerFactory.getLogger(AccessLogHourlyAggregationJob::class.java)
    }
}
