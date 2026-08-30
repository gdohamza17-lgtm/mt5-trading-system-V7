package com.trading.engine2.aggregator

import com.trading.engine2.dom.DomState
import com.trading.engine2.flow.FlowState
import com.trading.engine2.liquidity.LiquidityState
import com.trading.engine2.microstructure.MicrostructureEngine
import com.trading.engine2.microstructure.MicrostructureState
import com.trading.engine2.microstructure.Regime

/**
 * Owner: Analysis / Information Aggregator (Engine 2's exit point — Bridge 3)
 *
 * This is intentionally called MarketState, not UnifiedMarketState — per the
 * design discussion, Engine 2 only knows about the MARKET side (DOM, Flow,
 * Liquidity, Microstructure). Account/Position/Order/Grid/Risk state lives
 * in Engine 3 (Decision) and gets combined with this later, one Bridge
 * further down. Merging them here would violate the ownership boundary
 * ("Engine 1/2 stay receiving+analysis only").
 *
 * Engine 2 NEVER outputs "BUY"/"SELL" — only this descriptive state.
 */
data class MarketState(
    val symbol: String,
    val direction: Direction,
    val pressureScore: Double,   // [-1, +1] from MicrostructureEngine, carried through unchanged
    val confidence: Double,      // [0, 1]
    val regime: Regime,
    val absorptionDetected: Boolean,
    val liquidityVacuum: Boolean,
    val thinLiquidity: Boolean,
    val dataFreshnessOk: Boolean,
    /**
     * True when this reading meaningfully CONTRADICTS a previously-observed
     * state for the same symbol (e.g. pressure flipped sign with rising
     * confidence) — Engine 3 uses this as one input toward invalidating an
     * open grid layer's premise. Engine 2 flags it; Engine 2 does not decide
     * what to do about it.
     */
    val invalidation: Boolean
)

enum class Direction { BULLISH, BEARISH, NEUTRAL }

/**
 * Combines the latest DOM/Flow/Liquidity readings for a symbol into one
 * MarketState per update. Holds the previous state per symbol only to
 * compute `invalidation` — it does not hold trading state of any kind.
 */
class InformationAggregator(
    private val microstructureEngine: MicrostructureEngine = MicrostructureEngine()
) {
    private val previousStateBySymbol = mutableMapOf<String, MarketState>()

    fun aggregate(
        dom: DomState,
        flow: FlowState,
        liquidity: LiquidityState,
        dataFreshnessOk: Boolean
    ): MarketState {
        val micro = microstructureEngine.combine(dom, flow, liquidity)
        val direction = classifyDirection(micro)
        val previous = previousStateBySymbol[micro.symbol]
        val invalidation = computeInvalidation(previous, micro)

        val state = MarketState(
            symbol = micro.symbol,
            direction = direction,
            pressureScore = micro.pressureScore,
            confidence = micro.confidence,
            regime = micro.regime,
            absorptionDetected = micro.absorptionDetected,
            liquidityVacuum = micro.liquidityVacuum,
            thinLiquidity = micro.thinLiquidity,
            dataFreshnessOk = dataFreshnessOk,
            invalidation = invalidation
        )

        previousStateBySymbol[micro.symbol] = state
        return state
    }

    private fun classifyDirection(micro: MicrostructureState): Direction = when {
        micro.pressureScore > DIRECTION_THRESHOLD -> Direction.BULLISH
        micro.pressureScore < -DIRECTION_THRESHOLD -> Direction.BEARISH
        else -> Direction.NEUTRAL
    }

    /**
     * Per the earlier design discussion: exit-worthy invalidation happens
     * when the SAME evidence that justified an entry weakens, disappears, or
     * the opposite side strengthens. This function detects the "opposite
     * side strengthened" and "score weakened significantly" cases at the
     * Engine 2 level — Engine 3 still owns the actual exit DECISION.
     */
    private fun computeInvalidation(previous: MarketState?, current: MicrostructureState): Boolean {
        if (previous == null) return false
        val scoreWeakenedSharply = abs(previous.pressureScore) - abs(current.pressureScore) > INVALIDATION_WEAKEN_THRESHOLD
        val oppositeSideStrengthened = previous.pressureScore.signOpposite(current.pressureScore) &&
            abs(current.pressureScore) > abs(previous.pressureScore)
        val confidenceCollapsed = previous.confidence > MIN_TRUSTED_CONFIDENCE && current.confidence < MIN_TRUSTED_CONFIDENCE
        return scoreWeakenedSharply || oppositeSideStrengthened || confidenceCollapsed
    }

    private fun abs(x: Double) = if (x < 0) -x else x
    private fun Double.signOpposite(other: Double): Boolean = (this > 0 && other < 0) || (this < 0 && other > 0)

    companion object {
        private const val DIRECTION_THRESHOLD = 0.15 // placeholder — tune in Phase 5
        private const val INVALIDATION_WEAKEN_THRESHOLD = 0.25
        private const val MIN_TRUSTED_CONFIDENCE = 0.4
    }
}
