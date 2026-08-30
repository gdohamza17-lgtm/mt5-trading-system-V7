package com.trading.engine2.flow

import com.trading.engine2.model.MarketEvent
import java.util.ArrayDeque

/**
 * Owner: Analysis / Flow
 * Input: MarketEvent.QuoteTick
 * Output: FlowState
 *
 * IMPORTANT CAVEAT (be honest about what this actually measures): cTrader's
 * Open API quote stream gives bid/ask updates, not a stream of individual
 * executed trades with aggressor side. This engine therefore INFERS
 * aggressive buying/selling using a tick-rule heuristic (price moving
 * through/into the ask = inferred buy pressure, into the bid = inferred
 * sell pressure) — this is a well-known but IMPERFECT proxy (the same
 * family as the Lee-Ready algorithm used in academic microstructure
 * research). It is not literal trade-tape aggressor data. Treat FlowState
 * as "inferred pressure", and validate its usefulness in Phase 5
 * (Replay/Testing) before trusting it as a primary signal.
 *
 * PHASE D0 PRE-EXISTING BUG FIX (found while extending this class, not
 * something regression testing surfaced separately — flagged honestly
 * regardless): `consecutiveUp`/`consecutiveDown` were previously plain
 * instance fields, SHARED ACROSS ALL SYMBOLS passed through one FlowEngine
 * instance — a second symbol's ticks would corrupt the first symbol's
 * streak count. Moved into the per-symbol `SymbolFlowState` below, same as
 * every other piece of per-symbol state in this class. No other engine in
 * the codebase does this (all confirmed per-symbol via `mutableMapOf<String, ...>`
 * keyed history) — this one slipped through. Fixed here; the core
 * netPressure/direction/burst logic itself is otherwise byte-for-byte
 * unchanged.
 *
 * PHASE D2 ADDITIONS (all additive on FlowState — see fields below):
 * persistenceScore, pressureAcceleration, decayFromPeak, reversalDetected,
 * pressureDurationNs. Core tick-rule computation above is untouched.
 */
class FlowEngine(private val windowSize: Int = 20) {

    private data class TickSample(val microprice: Double, val receivedAtNs: Long)

    private class SymbolFlowState {
        val history: ArrayDeque<TickSample> = ArrayDeque()
        var consecutiveUp: Int = 0
        var consecutiveDown: Int = 0
        var directionStartNs: Long? = null
        var currentDirection: TickDirection = TickDirection.FLAT
        var peakAbsNetPressureSinceDirectionStart: Double = 0.0
        var previousNetPressure: Double = 0.0
        var previousNowNs: Long? = null
    }

    private val stateBySymbol = mutableMapOf<String, SymbolFlowState>()

    fun onQuoteTick(event: MarketEvent.QuoteTick): FlowState {
        val state = stateBySymbol.getOrPut(event.symbol) { SymbolFlowState() }
        val nowNs = event.envelope.receivedAtNs
        val sample = TickSample(event.microprice, nowNs)

        val prevSample = state.history.lastOrNull()
        state.history.addLast(sample)
        while (state.history.size > windowSize) state.history.removeFirst()

        val direction = when {
            prevSample == null -> TickDirection.FLAT
            sample.microprice > prevSample.microprice -> TickDirection.UP
            sample.microprice < prevSample.microprice -> TickDirection.DOWN
            else -> TickDirection.FLAT
        }

        when (direction) {
            TickDirection.UP -> { state.consecutiveUp++; state.consecutiveDown = 0 }
            TickDirection.DOWN -> { state.consecutiveDown++; state.consecutiveUp = 0 }
            TickDirection.FLAT -> { /* persistence unaffected by a flat tick */ }
        }

        val netPressure = computeNetPressure(state.history)
        val burstDetected = state.consecutiveUp >= BURST_TICK_COUNT || state.consecutiveDown >= BURST_TICK_COUNT

        // --- Phase D2: directional persistence + duration ---
        // A "direction run" is defined by the SIGN of netPressure (not the
        // single-tick direction, which is noisy tick-to-tick) — a run
        // continues as long as the sign doesn't flip.
        val netSign = kotlin.math.sign(netPressure)
        val previousSign = kotlin.math.sign(state.previousNetPressure)
        val signContinued = netSign != 0.0 && netSign == previousSign
        // Capture the PRIOR run's peak BEFORE any reset — real bug found by
        // Phase D testing: resetting peakAbsNetPressureSinceDirectionStart to
        // the new (just-started, necessarily small) run's value BEFORE
        // checking reversalDetected meant the strength check always compared
        // the brand-new run's tiny peak against the threshold, never the OLD
        // run's actual strength — so a reversal from a genuinely strong prior
        // run could never be flagged. Fixed here and in the Python port
        // together (see Phase D report).
        val priorRunPeak = state.peakAbsNetPressureSinceDirectionStart
        if (!signContinued) {
            state.directionStartNs = nowNs
            state.peakAbsNetPressureSinceDirectionStart = kotlin.math.abs(netPressure)
        } else {
            state.peakAbsNetPressureSinceDirectionStart = maxOf(state.peakAbsNetPressureSinceDirectionStart, kotlin.math.abs(netPressure))
        }
        val pressureDurationNs = state.directionStartNs?.let { nowNs - it } ?: 0L
        // Persistence: how much of the CURRENT window's ticks agree with the
        // current sign, [0,1] — 1.0 means every tick in the window pushed
        // the same direction as netPressure's current sign.
        val persistenceScore = computePersistenceScore(state.history, netSign)

        // --- Phase D2: acceleration (rate of change of netPressure) ---
        val pressureAcceleration = if (state.previousNowNs == null) 0.0 else {
            val dtNs = nowNs - state.previousNowNs!!
            if (dtNs <= 0L) 0.0 else (netPressure - state.previousNetPressure) / (dtNs / 1_000_000_000.0)
        }

        // --- Phase D2: decay from peak (within the current direction run) ---
        val decayFromPeak = if (state.peakAbsNetPressureSinceDirectionStart <= 0.0) 0.0 else
            (1.0 - kotlin.math.abs(netPressure) / state.peakAbsNetPressureSinceDirectionStart).coerceIn(0.0, 1.0)

        // --- Phase D2: reversal -- a run that was STRONG (near its own
        // recent peak, sustained) flipping sign this tick, not just any sign
        // change from near-zero noise.
        val reversalDetected = !signContinued && previousSign != 0.0 &&
            priorRunPeak >= REVERSAL_MIN_PRIOR_STRENGTH

        state.previousNetPressure = netPressure
        state.previousNowNs = nowNs
        state.currentDirection = direction

        return FlowState(
            symbol = event.symbol,
            direction = direction,
            netPressure = netPressure,
            consecutiveUpTicks = state.consecutiveUp,
            consecutiveDownTicks = state.consecutiveDown,
            burstDetected = burstDetected,
            sampleCount = state.history.size,
            persistenceScore = persistenceScore,
            pressureAcceleration = pressureAcceleration,
            decayFromPeak = decayFromPeak,
            reversalDetected = reversalDetected,
            pressureDurationNs = pressureDurationNs
        )
    }

    /** Net pressure in [-1, +1]: fraction of up-ticks minus fraction of down-ticks over the window. */
    private fun computeNetPressure(history: ArrayDeque<TickSample>): Double {
        if (history.size < 2) return 0.0
        var ups = 0
        var downs = 0
        val iter = history.iterator()
        var prev = iter.next()
        while (iter.hasNext()) {
            val curr = iter.next()
            when {
                curr.microprice > prev.microprice -> ups++
                curr.microprice < prev.microprice -> downs++
            }
            prev = curr
        }
        val total = ups + downs
        return if (total == 0) 0.0 else (ups - downs).toDouble() / total
    }

    private fun computePersistenceScore(history: ArrayDeque<TickSample>, netSign: Double): Double {
        if (history.size < 2 || netSign == 0.0) return 0.0
        var agreeing = 0
        var total = 0
        val iter = history.iterator()
        var prev = iter.next()
        while (iter.hasNext()) {
            val curr = iter.next()
            val tickSign = kotlin.math.sign(curr.microprice - prev.microprice)
            if (tickSign != 0.0) {
                total++
                if (tickSign == netSign) agreeing++
            }
            prev = curr
        }
        return if (total == 0) 0.0 else agreeing.toDouble() / total
    }

    companion object {
        private const val BURST_TICK_COUNT = 4 // placeholder — tune during Phase 5 testing
        // Placeholder — a "reversal" only means something if the prior run
        // had actually built up meaningful strength; a flip from
        // netPressure=0.05 to -0.05 is noise, not a reversal.
        private const val REVERSAL_MIN_PRIOR_STRENGTH = 0.5
    }
}

enum class TickDirection { UP, DOWN, FLAT }

data class FlowState(
    val symbol: String,
    val direction: TickDirection,
    val netPressure: Double,       // [-1, +1], + = inferred buy pressure
    val consecutiveUpTicks: Int,
    val consecutiveDownTicks: Int,
    val burstDetected: Boolean,
    val sampleCount: Int,
    /** Phase D2: [0,1] fraction of this window's ticks agreeing with netPressure's current sign. */
    val persistenceScore: Double = 0.0,
    /** Phase D2: d(netPressure)/dt, per second. */
    val pressureAcceleration: Double = 0.0,
    /** Phase D2: [0,1], how much netPressure has faded from its peak within the current directional run. */
    val decayFromPeak: Double = 0.0,
    /** Phase D2: true only when a previously-strong run just flipped sign this tick. */
    val reversalDetected: Boolean = false,
    /** Phase D2: how long (monotonic ns) the current directional run has persisted. */
    val pressureDurationNs: Long = 0L
)
