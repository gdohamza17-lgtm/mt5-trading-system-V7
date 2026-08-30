package com.trading.engine2.dom

import com.trading.engine2.depth.PriceLevelTracker
import com.trading.engine2.model.MarketEvent
import java.util.ArrayDeque

/**
 * Owner: Analysis / DOM
 * Input: MarketEvent.DepthUpdate (one symbol at a time)
 * Output: DomState (a snapshot of depth-derived features, NOT a decision)
 *
 * Keeps a short rolling history (t0 -> t1 -> t2 ...) per symbol so it can
 * compute rate-of-change features (replenishment/depletion speed,
 * acceleration) rather than just a single-snapshot imbalance number.
 *
 * IMPORTANT: DOM is one input among several (per master spec section 4/18) —
 * this engine does NOT decide anything. It only describes what the order
 * book currently looks like and how it's been changing.
 *
 * PHASE A ADDITION (V3 Microstructure Enhancement, additive/optional only):
 * an optional [PriceLevelTracker] can be supplied so this engine also
 * records per-price-level history (age/persistence/replenishment) via
 * [levelChanges] on the returned [DomState]. This is deliberately a
 * side-channel, not a change to the existing imbalance/acceleration
 * calculation above — Phase B+ decides how (or whether) to fold level
 * history into the aggregate DOM numbers. Passing no tracker (the default)
 * makes this class behave EXACTLY as before Phase A — zero behavior change
 * for any existing caller.
 */
class DomEngine(
    private val historyDepth: Int = 5,
    private val priceLevelTracker: PriceLevelTracker? = null
) {

    private data class Snapshot(
        val bidVolume: Double,
        val askVolume: Double,
        val bestBid: Double,
        val bestAsk: Double,
        val receivedAtNs: Long
    )

    private val historyBySymbol = mutableMapOf<String, ArrayDeque<Snapshot>>()

    fun onDepthUpdate(event: MarketEvent.DepthUpdate): DomState {
        val bidVolume = event.bidLevels.sumOf { it.volume }
        val askVolume = event.askLevels.sumOf { it.volume }
        val bestBid = event.bidLevels.firstOrNull()?.price ?: 0.0
        val bestAsk = event.askLevels.firstOrNull()?.price ?: 0.0

        val history = historyBySymbol.getOrPut(event.symbol) { ArrayDeque() }
        val snapshot = Snapshot(bidVolume, askVolume, bestBid, bestAsk, event.envelope.receivedAtNs)
        history.addLast(snapshot)
        while (history.size > historyDepth) history.removeFirst()

        val levelChanges = priceLevelTracker?.onDepthUpdate(
            event.symbol, event.bidLevels, event.askLevels, event.envelope.receivedAtNs
        ) ?: emptyList()

        return computeState(event.symbol, history, levelChanges)
    }

    private fun computeState(
        symbol: String,
        history: ArrayDeque<Snapshot>,
        levelChanges: List<PriceLevelTracker.PriceLevelSnapshot>
    ): DomState {
        val current = history.last()
        val totalVolume = current.bidVolume + current.askVolume

        // Imbalance in [-1, +1]: positive means bid-heavy (buy-side pressure in the book).
        val imbalance = if (totalVolume == 0.0) 0.0
            else (current.bidVolume - current.askVolume) / totalVolume

        var bidVolumeDeltaPerSec = 0.0
        var askVolumeDeltaPerSec = 0.0
        var imbalanceAcceleration = 0.0

        if (history.size >= 2) {
            val prev = history.elementAt(history.size - 2)
            val dtSec = (current.receivedAtNs - prev.receivedAtNs) / 1_000_000_000.0
            if (dtSec > 0) {
                bidVolumeDeltaPerSec = (current.bidVolume - prev.bidVolume) / dtSec
                askVolumeDeltaPerSec = (current.askVolume - prev.askVolume) / dtSec
            }
        }

        if (history.size >= 3) {
            val prev = history.elementAt(history.size - 2)
            val prevPrev = history.elementAt(history.size - 3)
            val prevTotal = prev.bidVolume + prev.askVolume
            val prevPrevTotal = prevPrev.bidVolume + prevPrev.askVolume
            val prevImbalance = if (prevTotal == 0.0) 0.0 else (prev.bidVolume - prev.askVolume) / prevTotal
            val prevPrevImbalance = if (prevPrevTotal == 0.0) 0.0 else (prevPrev.bidVolume - prevPrev.askVolume) / prevPrevTotal
            // Second derivative of imbalance = acceleration of the pressure shift, not just its direction.
            imbalanceAcceleration = (imbalance - prevImbalance) - (prevImbalance - prevPrevImbalance)
        }

        // Replenishment/depletion classification is a HINT, not a certainty —
        // real order-level cancel/add data isn't available from depth snapshots
        // alone (see caveat in class doc). This infers direction of volume
        // change only.
        val bidBehavior = classifyVolumeChange(bidVolumeDeltaPerSec)
        val askBehavior = classifyVolumeChange(askVolumeDeltaPerSec)

        // Liquidity vacuum: both sides thinning simultaneously — book getting
        // fragile, price can move fast with little resistance either way.
        val liquidityVacuum = bidBehavior == VolumeBehavior.DEPLETING && askBehavior == VolumeBehavior.DEPLETING

        return DomState(
            symbol = symbol,
            imbalance = imbalance,
            imbalanceAcceleration = imbalanceAcceleration,
            bidVolume = current.bidVolume,
            askVolume = current.askVolume,
            bidBehavior = bidBehavior,
            askBehavior = askBehavior,
            liquidityVacuum = liquidityVacuum,
            spread = current.bestAsk - current.bestBid,
            sampleCount = history.size,
            levelChanges = levelChanges
        )
    }

    private fun classifyVolumeChange(deltaPerSec: Double): VolumeBehavior = when {
        deltaPerSec > REPLENISH_THRESHOLD -> VolumeBehavior.REPLENISHING
        deltaPerSec < -REPLENISH_THRESHOLD -> VolumeBehavior.DEPLETING
        else -> VolumeBehavior.STABLE
    }

    companion object {
        // Placeholder threshold — must be tuned per-symbol from real data
        // (Phase 5 Replay/Testing), not treated as a universal constant.
        private const val REPLENISH_THRESHOLD = 0.5
    }
}

enum class VolumeBehavior { REPLENISHING, DEPLETING, STABLE }

/**
 * DOM feature snapshot. This is a DESCRIPTION of the book, not a signal —
 * Microstructure Engine combines it with Flow/Liquidity before anything
 * resembling a "zone score" is produced.
 */
data class DomState(
    val symbol: String,
    val imbalance: Double,             // [-1, +1], + = bid-heavy
    val imbalanceAcceleration: Double, // 2nd derivative, magnitude only meaningful relative to itself over time
    val bidVolume: Double,
    val askVolume: Double,
    val bidBehavior: VolumeBehavior,
    val askBehavior: VolumeBehavior,
    val liquidityVacuum: Boolean,
    val spread: Double,
    val sampleCount: Int, // how many historical snapshots this is based on — low count = low confidence
    /**
     * Phase A addition: per-price-level changes observed this update (empty
     * unless a PriceLevelTracker was supplied to DomEngine — see class kdoc).
     * Defaulted so every existing call site that builds/matches on DomState
     * positionally still compiles unchanged.
     */
    val levelChanges: List<PriceLevelTracker.PriceLevelSnapshot> = emptyList()
)
