package com.trading.engine3.entry

/**
 * Owner: Decision / Execution Feasibility (Phase E10)
 *
 * Gate immediately before any ExecutionCommand would be built (this class
 * does NOT build one — per instruction, Phase E stops at ENTER/NO_TRADE
 * information for Engine 3, execution wiring is later).
 *
 * HONESTY CONSTRAINT on slippage: this codebase has no trade-tape or
 * historical fill data to estimate slippage empirically. [estimateSlippage]
 * is therefore a SIMPLE, EXPLICIT, spread-and-depth-based heuristic — not a
 * statistically fitted model — and every result carries [SlippageEstimate]
 * fields that say so rather than presenting a bare number as if it were
 * precise.
 */
data class SlippageEstimate(
    val estimatedSlippage: Double,      // native price units, ALWAYS >= 0
    val basis: String,                  // human-readable explanation of the heuristic used
    val isRoughEstimate: Boolean = true  // always true — never claim more precision than the source data supports
)

data class ExecutionFeasibilityInputs(
    val currentSpread: Double,
    val availableLiquidityAtBest: Double,
    val intendedVolume: Double,
    val expectedEdge: Double,   // caller-supplied: e.g. distance to the next opposing zone, or a caller-defined target — this class does not invent an edge estimate itself
    val currentPrice: Double
)

data class ExecutionFeasibilityResult(
    val feasible: Boolean,
    val reason: String?,
    val slippage: SlippageEstimate,
    val estimatedExecutionCost: Double, // spread + slippage, in price units
    val expectedEdge: Double
)

class ExecutionFeasibilityGate {

    fun evaluate(inputs: ExecutionFeasibilityInputs): ExecutionFeasibilityResult {
        val slippage = estimateSlippage(inputs.currentSpread, inputs.availableLiquidityAtBest, inputs.intendedVolume)
        val estimatedCost = inputs.currentSpread + slippage.estimatedSlippage

        if (inputs.expectedEdge <= estimatedCost) {
            return ExecutionFeasibilityResult(
                feasible = false,
                reason = "ExpectedEdge (${inputs.expectedEdge}) <= EstimatedExecutionCost ($estimatedCost)",
                slippage = slippage, estimatedExecutionCost = estimatedCost, expectedEdge = inputs.expectedEdge
            )
        }
        if (inputs.availableLiquidityAtBest < inputs.intendedVolume) {
            return ExecutionFeasibilityResult(
                feasible = false, reason = "insufficient liquidity at best for intended volume",
                slippage = slippage, estimatedExecutionCost = estimatedCost, expectedEdge = inputs.expectedEdge
            )
        }

        return ExecutionFeasibilityResult(
            feasible = true, reason = null,
            slippage = slippage, estimatedExecutionCost = estimatedCost, expectedEdge = inputs.expectedEdge
        )
    }

    /**
     * Simple heuristic: if intended volume fits comfortably within
     * available liquidity at best, slippage is assumed to be a small
     * fraction of the spread (the trade shouldn't need to walk the book).
     * If it doesn't fit, slippage scales with how far past the available
     * liquidity the order would need to reach — a coarse, explicit,
     * DELIBERATELY conservative-leaning proxy, not a calibrated model.
     * Needs Replay calibration like every other threshold in this codebase.
     */
    private fun estimateSlippage(spread: Double, availableLiquidity: Double, intendedVolume: Double): SlippageEstimate {
        if (availableLiquidity <= 0.0) {
            return SlippageEstimate(spread * 2.0, "no liquidity data available at best -- conservative 2x-spread placeholder")
        }
        val fitRatio = intendedVolume / availableLiquidity
        return if (fitRatio <= 1.0) {
            SlippageEstimate(spread * SMALL_FIT_SLIPPAGE_FRACTION, "volume fits within best-level liquidity (${(fitRatio * 100).toInt()}%% of it)")
        } else {
            val excess = fitRatio - 1.0
            SlippageEstimate(spread * (SMALL_FIT_SLIPPAGE_FRACTION + excess * EXCESS_VOLUME_SLIPPAGE_MULTIPLIER),
                "volume exceeds best-level liquidity by ${(excess * 100).toInt()}%% -- coarse linear penalty applied")
        }
    }

    companion object {
        private const val SMALL_FIT_SLIPPAGE_FRACTION = 0.1
        private const val EXCESS_VOLUME_SLIPPAGE_MULTIPLIER = 1.5
    }
}
