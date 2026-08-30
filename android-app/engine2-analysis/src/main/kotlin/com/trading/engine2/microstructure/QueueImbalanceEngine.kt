package com.trading.engine2.microstructure

import com.trading.engine2.model.MarketEvent
import java.util.ArrayDeque

/**
 * Owner: Analysis / Queue Imbalance (Phase D0.1)
 *
 * Standard, simple, well-known top-of-book queue imbalance:
 *   QI = (bidVolume - askVolume) / (bidVolume + askVolume)   -> naturally bounded [-1, +1]
 *
 * DISTINCT FROM OFI: QI is a STOCK measure (how lopsided is the book RIGHT
 * NOW), not a FLOW measure (how much changed over a window) — the two can
 * and do disagree (e.g. a huge resting bid queue that never actually
 * trades through vs a small queue that's rapidly being added to). Neither
 * subsumes the other; both are kept as separate, independent fields
 * downstream (Phase D3) — this engine does not claim QI alone is
 * sufficient for anything (explicit instruction: "لا تعتبر Queue Imbalance
 * وحدها entry signal" — this class produces evidence only, Engine 2 makes
 * no decision regardless).
 *
 * A short bounded rolling window ([reversalWindowSize]) is kept ONLY to
 * detect a RAPID REVERSAL (sign flip within a few ticks) — the QI value
 * itself is otherwise memoryless (computed fresh from the current tick).
 */
class QueueImbalanceEngine(private val reversalWindowSize: Int = 5) {

    private val historyBySymbol = mutableMapOf<String, ArrayDeque<Double>>()

    fun onQuoteTick(event: MarketEvent.QuoteTick): QueueImbalanceState {
        val total = event.bidVolume + event.askVolume
        val qi = if (total == 0.0) 0.0 else (event.bidVolume - event.askVolume) / total

        val history = historyBySymbol.getOrPut(event.symbol) { ArrayDeque() }
        val previousSign = history.lastOrNull()?.let { kotlin.math.sign(it) }
        history.addLast(qi)
        while (history.size > reversalWindowSize) history.removeFirst()

        val currentSign = kotlin.math.sign(qi)
        val rapidReversal = previousSign != null && previousSign != 0.0 && currentSign != 0.0 && previousSign != currentSign &&
            kotlin.math.abs(qi) >= RAPID_REVERSAL_MIN_MAGNITUDE

        return QueueImbalanceState(
            symbol = event.symbol, queueImbalance = qi,
            bidVolume = event.bidVolume, askVolume = event.askVolume,
            rapidReversal = rapidReversal, sampleCount = history.size
        )
    }

    companion object {
        // Placeholder — a reversal from -0.1 to +0.1 is noise-level, not a
        // "reversal" worth flagging; needs Replay calibration like every
        // other threshold in this codebase.
        private const val RAPID_REVERSAL_MIN_MAGNITUDE = 0.3
    }
}

data class QueueImbalanceState(
    val symbol: String,
    /** [-1, +1]. + = bid-heavy queue. */
    val queueImbalance: Double,
    val bidVolume: Double,
    val askVolume: Double,
    /** True only when the sign flipped strongly within [QueueImbalanceEngine.reversalWindowSize] ticks — not just any small fluctuation around zero. */
    val rapidReversal: Boolean,
    val sampleCount: Int
)
