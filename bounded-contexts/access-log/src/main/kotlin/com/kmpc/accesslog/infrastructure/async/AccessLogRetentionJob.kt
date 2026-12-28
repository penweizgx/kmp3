package com.kmpc.accesslog.infrastructure.async

import com.kmpc.accesslog.application.port.AccessLogWriterPort
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import java.time.Clock
import java.time.Duration

/**
 * 访问日志 TTL 分批清理任务。
 *
 * 每次按 `batchLimit` 分批删除过期记录，避免大事务锁表与主从复制延迟。
 */
class AccessLogRetentionJob(
    private val writer: AccessLogWriterPort,
    private val retentionDays: Int,
    private val batchLimit: Int = 5_000,
    private val maxBatchesPerRun: Int = 100,
    private val clock: Clock = Clock.systemUTC(),
) {
    @Scheduled(cron = "\${kmpc.access-log.retention-cron:0 30 3 * * *}")
    fun purgeExpired(): Long {
        if (retentionDays <= 0) return 0
        val cutoff = clock.instant().minus(Duration.ofDays(retentionDays.toLong()))
        var totalDeleted = 0L
        var batches = 0
        while (batches < maxBatchesPerRun) {
            val deleted = try {
                writer.deleteBefore(cutoff, batchLimit)
            } catch (ex: Exception) {
                log.warn("清理过期访问日志失败（已删 {} 条）：{}", totalDeleted, ex.message)
                break
            }
            totalDeleted += deleted
            batches++
            if (deleted < batchLimit) break
        }
        if (totalDeleted > 0) {
            log.info("已清理 {} 天前的过期访问日志共 {} 条（执行 {} 批）", retentionDays, totalDeleted, batches)
        }
        return totalDeleted
    }

    private companion object {
        val log = LoggerFactory.getLogger(AccessLogRetentionJob::class.java)
    }
}
