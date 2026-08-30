package com.trading.engine2.microstructure

import com.trading.engine2.model.MarketEvent
import java.util.ArrayDeque
import kotlin.math.tanh

/**
 * Owner: Analysis / Order Flow Imbalance (Phase D0)
 *
 * OFI (Order Flow Imbalance) — the classic Cont/Kukanov/Stoikov (2014)
 * top-of-book formula, computed ONLY from what V3 actually has available
 * tick-to-tick (best bid/ask price AND size from consecutive
 * [MarketEvent.QuoteTick]s) — no invented trade tape, no raw DOM volume
 * substituted in its place (explicit instruction).
 *
 * PER-TICK CONTRIBUTION (e_n), symmetric for bid and ask:
 *   bid side (e_bid):
 *     bestBid rose          -> +bidSize_now        (new, better bid appeared — bullish)
 *     bestBid unchanged     -> bidSize_now - bidSize_prev  (size added/removed at the same best level)
 *     bestBid fell          -> -bidSize_prev        (the old best bid receded — bearish)
 *   ask side (e_ask), mirrored:
 *     bestAsk fell          -> +askSize_now        (new, better/lower ask appeared — bearish pressure on price)
 *     bestAsk unchanged     -> askSize_now - askSize_prev
 *     bestAsk rose          -> -askSize_prev
 *
 *   ofi_tick = e_bid - e_ask   (raw units: shares/lots, unbounded, signed)
 *
 * WINDOW: OFI is summed over a trailing MONOTONIC-TIME window
 * ([windowNs], not a tick count — explicit "window/timing واضحين"
 * requirement), then squashed to [-1, +1] via tanh (see [normalizationScale]
 * kdoc) for a usable signal. The raw (unsquashed) sum is also exposed
 * ([OfiState.rawSum]) so nothing is hidden behind the normalization.
 */
class OrderFlowImbalanceEngine(
    private val windowNs: Long = 5_000_000_000L, // placeholder — 5s, needs Replay calibration like every other threshold in this codebase
    /**
     * tanh(rawSum / normalizationScale) squashes to [-1,1]. This value is a
     * PLACEHOLDER (explicit instruction: no formula/scale chosen from
     * guesswork without saying so) — a reasonable starting point is "a
     * typical total top-of-book size for this instrument", which V3 does
     * not yet measure automatically. Must be calibrated per-symbol during
     * Replay testing (Phase J-equivalent), not trusted as tuned.
     */
    private val normalizationScale: Double = 50.0
) {
    private data class TickState(val nowNs: Long, val bid: Double, val ask: Double, val bidVolume: Double, val askVolume: Double, val ofiContribution: Double)

    private val historyBySymbol = mutableMapOf<String, ArrayDeque<TickState>>()
    private val lastTickBySymbol = mutableMapOf<String, TickState>()
    private val runningSumBySymbol = mutableMapOf<String, Double>()

    fun onQuoteTick(event: MarketEvent.QuoteTick): OfiState {
        val nowNs = event.envelope.receivedAtNs
        val prev = lastTickBySymbol[event.symbol]

        val contribution = if (prev == null) 0.0 else computeTickContribution(prev, event)
        val current = TickState(nowNs, event.bid, event.ask, event.bidVolume, event.askVolume, contribution)
        lastTickBySymbol[event.symbol] = current

        val history = historyBySymbol.getOrPut(event.symbol) { ArrayDeque() }
        history.addLast(current)
        var runningSum = (runningSumBySymbol[event.symbol] ?: 0.0) + contribution
        // PERFORMANCE FIX (found by this phase's own proxy benchmark, not a
        // correctness bug): recomputing history.sumOf{...} from scratch
        // every tick is O(window size in ticks) per update — at a 5s window
        // and ~1ms tick spacing that's ~5000 ticks summed EVERY tick, which
        // measured ~100x slower than every other Phase D metric (142
        // us/update vs 1-9 us for the others, Python proxy). Switched to an
        // incrementally maintained running sum (O(1) amortized per tick:
        // add the new contribution, subtract each evicted one) — identical
        // final value, identical window semantics. Fixed here and in the
        // Python port together; see the Phase D report.
        while (history.isNotEmpty() && nowNs - history.first().nowNs > windowNs) {
            runningSum -= history.removeFirst().ofiContribution
        }
        runningSumBySymbol[event.symbol] = runningSum

        val rawSum = runningSum
        val normalized = tanh(rawSum / normalizationScale).coerceIn(-1.0, 1.0)

        return OfiState(
            symbol = event.symbol, ofi = normalized, rawSum = rawSum,
            windowNs = windowNs, sampleCount = history.size, lastTickContribution = contribution
        )
    }

    private fun computeTickContribution(prev: TickState, curr: MarketEvent.QuoteTick): Double {
        val eBid = when {
            curr.bid > prev.bid -> curr.bidVolume
            curr.bid == prev.bid -> curr.bidVolume - prev.bidVolume
            else -> -prev.bidVolume
        }
        val eAsk = when {
            curr.ask < prev.ask -> curr.askVolume
            curr.ask == prev.ask -> curr.askVolume - prev.askVolume
            else -> -prev.askVolume
        }
        return eBid - eAsk
    }
}

data class OfiState(
    val symbol: String,
    /** [-1, +1], tanh-squashed. + = bullish order flow imbalance. */
    val ofi: Double,
    /** Unsquashed sum, in raw volume units, over [windowNs] — exposed so the normalization never hides the underlying magnitude. */
    val rawSum: Double,
    val windowNs: Long,
    val sampleCount: Int,
    val lastTickContribution: Double
)
