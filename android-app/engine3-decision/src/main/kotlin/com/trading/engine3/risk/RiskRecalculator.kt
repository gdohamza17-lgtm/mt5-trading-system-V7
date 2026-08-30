package com.trading.engine3.risk

import com.trading.accountstate.model.TradeDirection

/**
 * Owner: Decision / Post-Execution Recalculation (Phase F7)
 *
 * Per explicit instruction: never trust the EXPECTED value once an ACTUAL
 * fill result exists. This class takes the actual fill (volume, price) and
 * recomputes the basket's state from scratch — average price, exposure,
 * risk — rather than incrementally adjusting the previous expected state
 * (which could silently drift from reality after several layers).
 */
data class ActualFillResult(val filledVolume: Double, val filledPrice: Double, val marginUsed: Double)

class RiskRecalculator {

    /**
     * Recomputes [RiskBasketState] fields that depend on actual execution,
     * given the PRIOR basket state (for identity/history fields that don't
     * change) and the new fill. All numeric position fields are
     * recalculated from the full set of fills, not incrementally patched.
     */
    fun recalculateAfterFill(
        priorState: RiskBasketState,
        allFillsIncludingNew: List<ActualFillResult>,
        currentQuality: Double,
        riskAllocationUsed: Double,
        remainingAllocation: Double,
        nowNs: Long,
        newLayerId: String
    ): RiskBasketState {
        val totalVolume = allFillsIncludingNew.sumOf { it.filledVolume }
        val averageEntryPrice = if (totalVolume > 0.0) {
            allFillsIncludingNew.sumOf { it.filledVolume * it.filledPrice } / totalVolume
        } else 0.0

        return priorState.copy(
            layerCount = allFillsIncludingNew.size,
            averageEntryPrice = averageEntryPrice,
            totalVolume = totalVolume,
            currentQuality = currentQuality,
            riskAllocationUsed = riskAllocationUsed,
            remainingAllocation = remainingAllocation,
            lastLayerAtNs = nowNs,
            layerIds = priorState.layerIds + newLayerId
        )
    }

    /** Recomputes basketRisk (unrealized loss as % of equity, same shape as the existing RiskEngine.checkGate formula — kept consistent, not reinvented) from the ACTUAL average entry, not an expected one. */
    fun recalculateBasketRiskPercent(averageEntryPrice: Double, currentPrice: Double, totalVolume: Double, direction: TradeDirection, tickValuePerLot: Double, accountEquity: Double): Double {
        if (accountEquity <= 0.0) return 100.0
        val adverseMove = if (direction == TradeDirection.BUY) (averageEntryPrice - currentPrice) else (currentPrice - averageEntryPrice)
        val unrealizedLoss = (adverseMove.coerceAtLeast(0.0)) * totalVolume * tickValuePerLot
        return (unrealizedLoss / accountEquity) * 100.0
    }
}
