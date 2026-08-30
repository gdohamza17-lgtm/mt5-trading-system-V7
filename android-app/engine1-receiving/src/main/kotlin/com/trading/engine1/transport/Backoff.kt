package com.trading.engine1.transport

import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/**
 * Owner: Transport (used by ConnectionSupervisor)
 * Exponential backoff with jitter for reconnect attempts. Full-jitter
 * strategy (AWS-style) to avoid thundering-herd reconnects if this pattern
 * is ever run across many devices/instances against the same endpoint.
 */
class Backoff(
    private val baseDelayMs: Long = 500,
    private val maxDelayMs: Long = 30_000,
    private val multiplier: Double = 2.0,
    private val random: Random = Random.Default
) {
    private var attempt = 0

    /** Call after a failed connection attempt. Returns delay to wait before retrying. */
    fun nextDelayMs(): Long {
        val exp = baseDelayMs * multiplier.pow(attempt)
        val capped = min(exp, maxDelayMs.toDouble())
        attempt++
        return random.nextLong(0, capped.toLong().coerceAtLeast(1))
    }

    /** Call after a successful, stable connection to reset the sequence. */
    fun reset() {
        attempt = 0
    }

    fun currentAttempt(): Int = attempt
}
