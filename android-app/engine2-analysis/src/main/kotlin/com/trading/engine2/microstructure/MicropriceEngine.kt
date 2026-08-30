package com.trading.engine2.microstructure

import com.trading.engine2.model.MarketEvent
import java.util.ArrayDeque

/**
 * Owner: Analysis / Microprice (Phase D1)
 *
 * ACTIVATES the microprice formula that already existed (as
 * [MarketEvent.QuoteTick.microprice]) but was unused —
 * `MicrostructureEngine.micropriceComponent` was hardcoded to `0.0` with a
 * "wire in at aggregator level if available" comment (confirmed during the
 * forensic audit and again in the V3 Enhancement Master Plan). Per
 * instruction, the EXISTING formula is reused as-is —
 * `(bid*askVolume + ask*bidVolume) / (bidVolume+askVolume)` — because nothing
 * in this phase's testing showed it to be wrong (see MicropriceEngineTest /
 * test_microprice.py: verified against known bid-heavy/ask-heavy/balanced
 * cases and it computes correctly). It is NOT recomputed differently here.
 *
 * ADDS (this phase's actual new work):
 *   - deviationFromMidpoint = microprice - midpoint   (signed, price units)
 *   - velocity   = d(microprice)/dt, in price-units per second (monotonic ns -> seconds)
 *   - acceleration = d(velocity)/dt, price-units per second^2
 *
 * TIMESTAMP HANDLING: velocity/acceleration use ONLY
 * `envelope.receivedAtNs` (monotonic), never wall-clock — same convention
 * as every other engine in this codebase (Clock.kt's rule, followed
 * consistently since Phase A). Division guards against a zero or
 * negative dt (duplicate/out-of-order timestamp) by returning 0.0 rather
 * than a divide-by-zero or a nonsensical negative-time derivative.
 */
class MicropriceEngine(private val historySize: Int = 5) {

    private data class Sample(val nowNs: Long, val microprice: Double, val velocity: Double)

    private val historyBySymbol = mutableMapOf<String, ArrayDeque<Sample>>()

    fun onQuoteTick(event: MarketEvent.QuoteTick): MicropriceState {
        val nowNs = event.envelope.receivedAtNs
        val midpoint = (event.bid + event.ask) / 2.0
        val microprice = event.microprice
        val deviation = microprice - midpoint

        val history = historyBySymbol.getOrPut(event.symbol) { ArrayDeque() }
        val prev = history.lastOrNull()

        val velocity = if (prev == null) 0.0 else safeDerivative(microprice - prev.microprice, nowNs - prev.nowNs)
        val acceleration = if (prev == null) 0.0 else safeDerivative(velocity - prev.velocity, nowNs - prev.nowNs)

        val sample = Sample(nowNs, microprice, velocity)
        history.addLast(sample)
        while (history.size > historySize) history.removeFirst()

        return MicropriceState(
            symbol = event.symbol, microprice = microprice, midpoint = midpoint,
            deviationFromMidpoint = deviation, velocity = velocity, acceleration = acceleration,
            spread = event.spread, sampleCount = history.size
        )
    }

    /** Price-units-per-second, guarding against zero/negative dt (duplicate or out-of-order timestamp). */
    private fun safeDerivative(deltaValue: Double, deltaNs: Long): Double {
        if (deltaNs <= 0L) return 0.0
        val deltaSeconds = deltaNs / 1_000_000_000.0
        return deltaValue / deltaSeconds
    }
}

data class MicropriceState(
    val symbol: String,
    val microprice: Double,
    val midpoint: Double,
    val deviationFromMidpoint: Double,
    /** Price units per second. */
    val velocity: Double,
    /** Price units per second^2. */
    val acceleration: Double,
    val spread: Double,
    val sampleCount: Int
)
