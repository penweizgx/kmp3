package com.kmpc.accesslog.domain

import kotlin.math.ceil
import kotlin.math.roundToInt

/** 耗时分布分位摘要。 */
data class LatencyPercentiles(
    val avgMs: Int,
    val p95Ms: Int,
    val p99Ms: Int,
    val maxMs: Int,
    val totalMs: Long,
) {
    companion object {
        val EMPTY = LatencyPercentiles(
            avgMs = 0,
            p95Ms = 0,
            p99Ms = 0,
            maxMs = 0,
            totalMs = 0L,
        )
    }
}

/**
 * 耗时精确分位数计算器（纯领域逻辑，无框架依赖）。
 *
 * MySQL 8 不提供内置 `PERCENTILE_CONT`，因此在应用层使用最近秩法（nearest-rank）
 * 计算精确 P95/P99：`rank = ceil(p / 100 * n)`（1-indexed，截断至 `[1, n]`）。
 */
object PercentileCalculator {

    fun percentile(values: Collection<Int>, percentile: Double): Int {
        require(percentile in 0.0..100.0) { "percentile must be between 0 and 100, got $percentile" }
        if (values.isEmpty()) return 0
        val sorted = values.toIntArray()
        sorted.sort()
        return percentileFromSorted(sorted, percentile)
    }

    fun percentileFromSorted(sorted: IntArray, percentile: Double): Int {
        require(percentile in 0.0..100.0) { "percentile must be between 0 and 100, got $percentile" }
        if (sorted.isEmpty()) return 0
        if (percentile == 0.0) return sorted.first()
        val rank = ceil((percentile / 100.0) * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    fun p95(values: Collection<Int>): Int = percentile(values, 95.0)

    fun p99(values: Collection<Int>): Int = percentile(values, 99.0)

    fun summarize(values: Collection<Int>): LatencyPercentiles {
        if (values.isEmpty()) return LatencyPercentiles.EMPTY
        val sorted = values.toIntArray()
        sorted.sort()
        var total = 0L
        for (value in sorted) {
            total += value
        }
        val avg = (total.toDouble() / sorted.size).roundToInt()
        return LatencyPercentiles(
            avgMs = avg,
            p95Ms = percentileFromSorted(sorted, 95.0),
            p99Ms = percentileFromSorted(sorted, 99.0),
            maxMs = sorted.last(),
            totalMs = total,
        )
    }
}
