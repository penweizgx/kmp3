package com.kmpc.accesslog.infrastructure.async

import com.kmpc.accesslog.application.port.AccessLogWriterPort
import com.kmpc.accesslog.domain.AccessLogEntry
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 访问日志异步有界队列与批量落库分发器。
 *
 * - 业务请求线程只调用非阻塞 [enqueue]（`offer`），绝不阻塞或抛异常影响主链路；
 * - 队列满时主动丢弃并限频打 `WARN`；
 * - 后台守护线程按 `batchSize` 或 `flushIntervalMs` 批量落库；
 * - 容器停机时尽力冲刷队列中剩余记录。
 */
class AsyncAccessLogDispatcher(
    private val writer: AccessLogWriterPort,
    queueCapacity: Int = 10_000,
    private val batchSize: Int = 200,
    private val flushIntervalMs: Long = 1_000L,
    startWorker: Boolean = true,
) {
    private val queue = ArrayBlockingQueue<AccessLogEntry>(queueCapacity.coerceAtLeast(1))
    private val running = AtomicBoolean(startWorker)
    private val droppedCount = AtomicLong(0)
    private val lastDropWarnAt = AtomicLong(0)
    private val workerThread: Thread?

    init {
        workerThread = if (startWorker) {
            Thread(::runLoop, "kmpc-access-log-writer").apply {
                isDaemon = true
                start()
            }
        } else {
            null
        }
    }

    fun enqueue(entry: AccessLogEntry): Boolean {
        val accepted = queue.offer(entry)
        if (!accepted) {
            val dropped = droppedCount.incrementAndGet()
            val now = System.currentTimeMillis()
            val prev = lastDropWarnAt.get()
            if (now - prev >= DROP_WARN_INTERVAL_MS && lastDropWarnAt.compareAndSet(prev, now)) {
                log.warn("访问日志异步队列已满，已累计降级丢弃 {} 条记录（不影响业务请求）", dropped)
            }
        }
        return accepted
    }

    fun droppedTotal(): Long = droppedCount.get()

    fun pendingSize(): Int = queue.size

    /** 立即冲刷当前队列内全部日志（供集成测试与优雅停机使用）。 */
    fun flushNow() {
        val buffer = ArrayList<AccessLogEntry>(batchSize)
        while (true) {
            buffer.clear()
            queue.drainTo(buffer, batchSize)
            if (buffer.isEmpty()) break
            writeSafely(buffer)
        }
    }

    private fun runLoop() {
        val buffer = ArrayList<AccessLogEntry>(batchSize)
        while (running.get() || queue.isNotEmpty()) {
            try {
                val first = queue.poll(flushIntervalMs, TimeUnit.MILLISECONDS)
                if (first == null) continue
                buffer.clear()
                buffer.add(first)
                queue.drainTo(buffer, batchSize - 1)
                writeSafely(buffer)
            } catch (_: InterruptedException) {
                if (!running.get()) break
            } catch (ex: Exception) {
                log.warn("访问日志消费循环异常：{}", ex.message)
            }
        }
    }

    private fun writeSafely(batch: List<AccessLogEntry>) {
        if (batch.isEmpty()) return
        try {
            writer.insertBatch(batch)
        } catch (ex: Exception) {
            log.warn("批量写入 {} 条访问日志失败（已丢弃本批以保护主业务）：{}", batch.size, ex.message)
        }
    }

    @PreDestroy
    fun shutdown() {
        running.set(false)
        workerThread?.interrupt()
        workerThread?.join(SHUTDOWN_JOIN_TIMEOUT_MS)
        flushNow()
    }

    private companion object {
        const val DROP_WARN_INTERVAL_MS = 10_000L
        const val SHUTDOWN_JOIN_TIMEOUT_MS = 5_000L
        val log = LoggerFactory.getLogger(AsyncAccessLogDispatcher::class.java)
    }
}
