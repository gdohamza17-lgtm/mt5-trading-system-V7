package com.trading.engine2.microstructure

import com.trading.engine2.dom.DomState
import com.trading.engine2.flow.FlowState
import com.trading.engine2.liquidity.LiquidityState
import kotlin.math.abs
import kotlin.math.tanh

/**
 * Owner: Analysis / Microstructure (combines DOM + Flow + Liquidity)
 * Input: the latest DomState, FlowState, LiquidityState for one symbol
 * Output: MicrostructureState — a single weighted "zone score" plus its
 * confidence/validity, NOT a trading decision (per master spec section 21:
 * "لا يرسل أوامر" — this engine never sends orders).
 *
 * WEIGHTS — agreed starting point (NOT empirically validated yet, per the
 * design discussion): these are a reasoned engineering default based on
 * "executed/aggressive pressure > order-book behavior > passive depth
 * display", and MUST be revisited in Phase 5 (Replay/Testing) against real
 * data before being trusted as final:
 *   - Aggressive Flow      : 30%  (inferred executed pressure)
 *   - Liquidity Behavior   : 25%  (absorption/vacuum/thin)
 *   - DOM Imbalance        : 20%  (passive depth, spoofable)
 *   - Acceleration         : 15%  (confirms/denies persistence)
 *   - Microprice/Spread    : 10%  (fine-grained filter, weakest alone)
 */
class MicrostructureEngine(
    private val weights: ScoreWeights = ScoreWeights.DEFAULT
) {
    fun combine(dom: DomState, flow: FlowState, liquidity: LiquidityState): MicrostructureState {
        require(dom.symbol == flow.symbol && flow.symbol == liquidity.symbol) {
            "Mismatched symbols passed to MicrostructureEngine.combine(): " +
            "${dom.symbol} / ${flow.symbol} / ${liquidity.symbol}"
        }

        val flowComponent = flow.netPressure // already [-1, +1]
        val domComponent = dom.imbalance     // already [-1, +1]

        // Liquidity is not a directional signal by itself (absorption on the
        // bid supports upside, absorption on the ask supports downside) — we
        // fold it into a directional lean using which side is being absorbed
        // / depleted, then squash to [-1, +1].
        val liquidityComponent = liquidityDirectionalLean(dom, liquidity)

        // Acceleration is a magnitude confirming/denying the move, applied
        // with the same sign as the DOM imbalance it's measuring the 2nd
        // derivative of.
        val accelerationComponent = tanh(dom.imbalanceAcceleration * ACCELERATION_SCALE) *
            sign(dom.imbalance)

        // Microprice pull relative to mid, as a small confirming factor —
        // squashed relative to spread so it's comparable across instruments
        // with very different tick sizes.
        val micropriceComponent = 0.0 // requires QuoteTick alongside depth; wire in at aggregator level if available

        val rawScore =
            flowComponent * weights.flow +
            liquidityComponent * weights.liquidity +
            domComponent * weights.domImbalance +
            accelerationComponent * weights.acceleration +
            micropriceComponent * weights.micropriceSpread

        val pressureScore = rawScore.coerceIn(-1.0, 1.0)

        val minSamples = minOf(dom.sampleCount, flow.sampleCount, liquidity.sampleCount)
        val confidence = confidenceFromSamples(minSamples)

        val regime = classifyRegime(flow, dom)

        return MicrostructureState(
            symbol = dom.symbol,
            pressureScore = pressureScore,
            confidence = confidence,
            regime = regime,
            domImbalance = dom.imbalance,
            flowPressure = flow.netPressure,
            liquidityLean = liquidityComponent,
            liquidityVacuum = dom.liquidityVacuum,
            thinLiquidity = liquidity.thinLiquidity,
            absorptionDetected = liquidity.absorptionDetected
        )
    }

    private fun liquidityDirectionalLean(dom: DomState, liquidity: LiquidityState): Double {
        if (liquidity.absorptionDetected) {
            // Ask absorbed without price falling through it -> supports upside.
            // Bid absorbed without price breaking it -> supports downside.
            return if (liquidity.askVolumeRemoved > liquidity.bidVolumeRemoved) 1.0 else -1.0
        }
        if (dom.liquidityVacuum) {
            // Both sides thinning: no directional lean by itself, just fragility.
            return 0.0
        }
        // Fallback: lean toward the side with LESS remaining liquidity (path
        // of least resistance), a weak signal so keep it damped.
        val total = liquidity.totalDepth
        if (total == 0.0) return 0.0
        return dom.imbalance * 0.3
    }

    private fun sign(x: Double): Double = if (x >= 0) 1.0 else -1.0

    private fun confidenceFromSamples(minSamples: Int): Double =
        (minSamples.toDouble() / MIN_SAMPLES_FOR_FULL_CONFIDENCE).coerceIn(0.0, 1.0)

    private fun classifyRegime(flow: FlowState, dom: DomState): Regime = when {
        flow.burstDetected && abs(dom.imbalanceAcceleration) > REGIME_ACCEL_THRESHOLD -> Regime.TRENDING_STRONG
        flow.burstDetected -> Regime.TRENDING
        dom.liquidityVacuum -> Regime.FRAGILE
        else -> Regime.RANGING
    }

    companion object {
        private const val ACCELERATION_SCALE = 5.0 // placeholder squashing factor — tune in Phase 5
        private const val MIN_SAMPLES_FOR_FULL_CONFIDENCE = 5
        private const val REGIME_ACCEL_THRESHOLD = 0.1
    }
}

data class ScoreWeights(
    val flow: Double,
    val liquidity: Double,
    val domImbalance: Double,
    val acceleration: Double,
    val micropriceSpread: Double
) {
    init {
        val sum = flow + liquidity + domImbalance + acceleration + micropriceSpread
        require(abs(sum - 1.0) < 0.001) { "ScoreWeights must sum to 1.0, got $sum" }
    }

    companion object {
        val DEFAULT = ScoreWeights(
            flow = 0.30,
            liquidity = 0.25,
            domImbalance = 0.20,
            acceleration = 0.15,
            micropriceSpread = 0.10
        )
    }
}

enum class Regime { TRENDING_STRONG, TRENDING, RANGING, FRAGILE }

/**
 * Final Engine 2 per-tick output for one symbol. This is what Bridge 3
 * (Analysis -> Information Aggregator / Decision) carries — still not a
 * trading decision, just a scored description of current market
 * microstructure.
 */
data class MicrostructureState(
    val symbol: String,
    val pressureScore: Double, // [-1, +1]: + = bullish lean, - = bearish lean, 0 = neutral
    val confidence: Double,    // [0, 1]: based on how much history backs this reading
    val regime: Regime,
    val domImbalance: Double,
    val flowPressure: Double,
    val liquidityLean: Double,
    val liquidityVacuum: Boolean,
    val thinLiquidity: Boolean,
    val absorptionDetected: Boolean
)
