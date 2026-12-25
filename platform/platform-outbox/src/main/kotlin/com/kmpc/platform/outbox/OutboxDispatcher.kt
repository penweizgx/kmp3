package com.kmpc.platform.outbox

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * 一轮投递的结果统计。
 *
 * @param claimed 本轮成功抢占的记录数
 * @param sent 投递成功并置 `SENT`
 * @param retried 投递失败但未达重试上限，已退避回到 `PENDING`
 * @param failed 投递失败且达到重试上限，进入死信 `FAILED`
 * @param skippedForOrdering 因同聚合保序而本轮跳过的候选数
 * @param tenantLanes 本轮实际扫描的租户通道数
 */
data class DispatchReport(
    val claimed: Int = 0,
    val sent: Int = 0,
    val retried: Int = 0,
    val failed: Int = 0,
    val skippedForOrdering: Int = 0,
    val tenantLanes: Int = 0,
) {
    operator fun plus(other: DispatchReport): DispatchReport = DispatchReport(
        claimed = claimed + other.claimed,
        sent = sent + other.sent,
        retried = retried + other.retried,
        failed = failed + other.failed,
        skippedForOrdering = skippedForOrdering + other.skippedForOrdering,
        tenantLanes = tenantLanes + other.tenantLanes,
    )

    /** 是否本轮什么都没做（用于定时投递的静默日志）。 */
    fun isIdle(): Boolean = claimed == 0 && skippedForOrdering == 0 && tenantLanes == 0

    companion object {
        val EMPTY = DispatchReport()
    }
}

/**
 * 发件箱投递器。
 *
 * 任务边界刻意保持"无状态 + 可重入"：调用一次即扫描一轮并返回报告，
 * 定时调度、管理端点手动触发（运维重放）与测试都调用同一个方法。
 */
interface OutboxDispatcher {

    /** 扫描并投递一轮待发事件。 */
    fun dispatchPending(): DispatchReport
}

/**
 * 投递器参数。
 *
 * 默认值按"单体、单实例、量小"设定；所有阈值都可经 `kmpc.outbox.dispatch.*` 覆盖。
 */
@ConfigurationProperties("kmpc.outbox.dispatch")
class OutboxDispatchProperties {

    /** 是否启用定时投递。默认关闭：由组合根显式开启，避免测试/启动即产生投递副作用。 */
    var enabled: Boolean = false

    /** 单个通道（平台 / 每个租户）每轮最多抢占的记录数。 */
    var batchSize: Int = 100

    /** 投递失败重试上限；失败次数达到该值即置 `FAILED` 进入死信。 */
    var maxRetries: Int = 3

    /** 退避基数：第 n 次失败等待 `base * 2^(n-1)`。 */
    var baseBackoff: Duration = Duration.ofSeconds(5)

    /** 退避上限。 */
    var maxBackoff: Duration = Duration.ofMinutes(10)

    /**
     * 僵尸抢占阈值：记录停留在 `SENDING` 超过该时长即可被重新抢占。
     *
     * 这是"抢占者崩溃导致事件永远卡在 SENDING"的兜底，必须显著大于单批投递耗时。
     */
    var staleClaimTimeout: Duration = Duration.ofMinutes(2)

    /** 定时投递间隔（`fixedDelay` 语义）。 */
    var interval: Duration = Duration.ofSeconds(5)

    /** 每轮最多扫描的租户数（防止租户数膨胀时单轮耗时失控）。 */
    var maxTenantsPerRound: Int = 100
}
