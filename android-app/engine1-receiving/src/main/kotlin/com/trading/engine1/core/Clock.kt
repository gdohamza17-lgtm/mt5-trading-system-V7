package com.trading.engine1.core

/**
 * Owner: Core
 * Purpose: single source of truth for time across the whole system.
 * Never call System.currentTimeMillis() directly anywhere else in the
 * codebase — always go through a Clock so tests can use FakeClock.
 */
interface Clock {
    /** Wall-clock time in epoch milliseconds. */
    fun nowMs(): Long

    /** Monotonic nanoseconds — use this for latency measurement, never nowMs(). */
    fun monotonicNs(): Long
}

/** Real clock backed by the JVM/Android runtime. */
class SystemClock : Clock {
    override fun nowMs(): Long = System.currentTimeMillis()
    override fun monotonicNs(): Long = System.nanoTime()
}

/**
 * Deterministic clock for unit tests. Advance it manually with [advanceMs]
 * instead of relying on real elapsed time — this is what makes latency and
 * sequencing tests reproducible.
 */
class FakeClock(
    private var wallMs: Long = 0L,
    private var monoNs: Long = 0L
) : Clock {
    override fun nowMs(): Long = wallMs
    override fun monotonicNs(): Long = monoNs

    fun advanceMs(deltaMs: Long) {
        require(deltaMs >= 0) { "FakeClock cannot go backwards: $deltaMs" }
        wallMs += deltaMs
        monoNs += deltaMs * 1_000_000L
    }
}
