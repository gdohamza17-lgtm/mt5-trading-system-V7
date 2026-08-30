package com.trading.engine3.risk

import com.trading.accountstate.model.AccountState
import com.trading.accountstate.model.GridState
import com.trading.engine3.model.RiskConfig

/**
 * Owner: Decision / Risk
 * Two responsibilities, kept separate on purpose:
 *   1. LotSizer — HOW MUCH to trade (swappable strategy, see interface below)
 *   2. RiskEngine.checkGate() — WHETHER a new layer is even allowed at all
 *      (hard constraints; a size answer from LotSizer is meaningless if the
 *      gate says no)
 */
interface LotSizer {
    /** Returns the lot size for the NEXT layer, given current account + basket state. */
    fun computeLot(account: AccountState, grid: GridState, config: RiskConfig): Double
}

/**
 * DEFAULT / PLACEHOLDER STRATEGY — percent-of-equity, flat across layers.
 * This was chosen as the safest starting point among the options discussed
 * (vs. a confidence-scaled or distance-scaled lot, both of which are closer
 * to Martingale-shaped risk curves). THIS IS NOT YET A CONFIRMED FINAL
 * DECISION — swap the implementation passed into RiskEngine once the lot
 * formula is finalized; nothing else in Engine 3 needs to change if you do.
 */
class PercentOfEquityLotSizer(
    private val pointValuePerLot: Double = 1.0 // instrument-specific — MUST be set correctly per symbol before use
) : LotSizer {
    override fun computeLot(account: AccountState, grid: GridState, config: RiskConfig): Double {
        val riskAmount = account.equity * (config.riskPercentPerTrade / 100.0)
        val lot = riskAmount / pointValuePerLot
        return lot.coerceAtLeast(MIN_LOT)
    }

    companion object {
        private const val MIN_LOT = 0.01
    }
}

/** Result of a risk gate check — always explicit about WHY, never a bare boolean. */
sealed class RiskGateResult {
    object Allowed : RiskGateResult()
    data class Denied(val reason: String) : RiskGateResult()
}

class RiskEngine(private val lotSizer: LotSizer = PercentOfEquityLotSizer()) {

    /**
     * Hard gate — per master spec section 38, ANY failure here means
     * NO_TRADE. This function does not know about market analysis
     * (Flow/DOM/Liquidity) at all — that's GridEngine's job to check
     * separately. This only checks capital/exposure safety.
     */
    fun checkGate(account: AccountState, grid: GridState, config: RiskConfig): RiskGateResult {
        if (account.marginLevelPercent != null && account.marginLevelPercent < config.minMarginLevelPercent) {
            return RiskGateResult.Denied("Margin level ${account.marginLevelPercent}% below minimum ${config.minMarginLevelPercent}%")
        }
        if (grid.layerCount >= config.maxLayers) {
            return RiskGateResult.Denied("Layer count ${grid.layerCount} at/above max ${config.maxLayers}")
        }
        if (grid.totalLot >= config.maxExposureLots) {
            return RiskGateResult.Denied("Total exposure ${grid.totalLot} lots at/above max ${config.maxExposureLots}")
        }
        val basketRiskPercent = computeBasketRiskPercent(account, grid)
        if (basketRiskPercent >= config.maxBasketRiskPercent) {
            return RiskGateResult.Denied("Basket risk ${"%.2f".format(basketRiskPercent)}% at/above max ${config.maxBasketRiskPercent}%")
        }
        if (account.freeMargin <= 0.0) {
            return RiskGateResult.Denied("No free margin available")
        }
        return RiskGateResult.Allowed
    }

    fun computeLot(account: AccountState, grid: GridState, config: RiskConfig): Double =
        lotSizer.computeLot(account, grid, config)

    companion object {
        /**
         * Extracted verbatim from checkGate()'s own inline computation
         * (zero formula change) so CompositionRoot can reuse this EXACT
         * existing risk-veto-input computation instead of leaving it
         * trapped inside this otherwise-unreachable class, or worse,
         * approximating/duplicating it. Only counts floating LOSS as risk
         * (basketPnl.coerceAtMost(0.0)) -- a basket in profit contributes
         * zero risk percent, exactly as this formula already specified
         * before this extraction.
         */
        fun computeBasketRiskPercent(account: AccountState, grid: GridState): Double =
            if (account.equity == 0.0) 100.0
            else (-grid.basketPnl.coerceAtMost(0.0) / account.equity) * 100.0
    }
}
