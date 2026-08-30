package com.trading.engine4.transport

import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/**
 * Owner: Engine 4 transport.
 * Deliberately duplicated rather than importing Engine 1's Backoff — Engine
 * 4 must have zero dependency on Engine 1 (cTrader is a data source, MT5
 * bridge is a completely separate execution venue with its own connection
 * lifecycle). Small utility, cheap to duplicate; not worth coupling two
 * otherwise-independent engines over.
 */
class Backoff(
    private val baseDelayMs: Long = 500,
    private val maxDelayMs: Long = 30_000,
    private val multiplier: Double = 2.0,
    private val random: Random = Random.Default
) {
    private var attempt = 0

    fun nextDelayMs(): Long {
        val exp = baseDelayMs * multiplier.pow(attempt)
        val capped = min(exp, maxDelayMs.toDouble())
        attempt++
        return random.nextLong(0, capped.toLong().coerceAtLeast(1))
    }

    fun reset() {
        attempt = 0
    }
}
