package com.trading.engine4.transport

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.ceil

/**
 * Owner: Engine 4 — instrumentation only, per audit item 5.
 *
 * IMPORTANT HONESTY NOTE: this class provides the MEASUREMENT MACHINERY.
 * It does not, by itself, produce any real numbers — those only exist once
 * this runs against a real Bridge Service + EA (testing-plan.md Phase 4).
 * Anyone reading percentile() output from a test/mock run should treat it
 * as "the code works", not as "here is the system's real latency".
 *
 * Bounded to the last [maxSamples] per stage so this can run indefinitely
 * without unbounded memory growth — old samples are dropped, not averaged
 * away silently (percentiles are always computed from whatever's currently
 * retained, which is the recent window, not all-time history).
 */
class LatencyStats(private val maxSamples: Int = 500) {
    private val samplesByStage = mutableMapOf<String, CopyOnWriteArrayList<Double>>()

    fun record(stage: String, durationMs: Double) {
        val list = synchronized(this) { samplesByStage.getOrPut(stage) { CopyOnWriteArrayList() } }
        list.add(durationMs)
        while (list.size > maxSamples) list.removeAt(0)
    }

    fun snapshot(stage: String): LatencySnapshot? {
        val list = samplesByStage[stage] ?: return null
        if (list.isEmpty()) return null
        val sorted = list.sorted()
        return LatencySnapshot(
            stage = stage,
            sampleCount = sorted.size,
            averageMs = sorted.sum() / sorted.size,
            p95Ms = percentile(sorted, 0.95),
            p99Ms = percentile(sorted, 0.99),
            minMs = sorted.first(),
            maxMs = sorted.last()
        )
    }

    fun allStages(): List<String> = samplesByStage.keys.toList()

    private fun percentile(sorted: List<Double>, p: Double): Double {
        if (sorted.size == 1) return sorted[0]
        val index = (ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.size - 1)
        return sorted[index]
    }
}

data class LatencySnapshot(
    val stage: String,
    val sampleCount: Int,
    val averageMs: Double,
    val p95Ms: Double,
    val p99Ms: Double,
    val minMs: Double,
    val maxMs: Double
)
