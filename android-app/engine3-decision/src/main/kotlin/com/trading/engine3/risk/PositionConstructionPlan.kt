package com.trading.engine3.risk

import com.trading.accountstate.model.TradeDirection

/**
 * Owner: Decision / Position Construction (Phase F4)
 *
 * Answers "how do we build this position" — not just a single lot number.
 * [maxLayers] here is DERIVED from the actual remaining risk budget divided
 * by a per-layer risk estimate, never a fixed configured constant applied
 * blindly (explicit instruction).
 */
data class PositionConstructionPlan(
    val initialLot: Double,
    val maxLayers: Int,
    val maxBasketExposureLots: Double,
    val riskPerLayer: Double,
    val remainingRiskBudget: Double,
    val expectedTotalMargin: Double,
    val maxLossUnderModel: Double // simple model: riskPerLayer * plannedLayers, NOT a claim of true worst-case (gaps/slippage can exceed this — noted honestly, same as every risk figure in this codebase)
)

class PositionConstructionPlanner {
    fun plan(
        riskPerLayer: Double,
        remainingRiskBudget: Double,
        maxExposureLots: Double,
        currentExposureLots: Double,
        specs: ContractSpecs,
        lotSizer: DynamicLotSizer = DynamicLotSizer()
    ): PositionConstructionPlanResult {
        if (riskPerLayer <= 0.0) return PositionConstructionPlanResult.Failed("riskPerLayer must be positive")

        val lotResult = lotSizer.computeLot(riskPerLayer, specs)
        val initialLot = when (lotResult) {
            is LotSizingResult.Valid -> lotResult.lot
            is LotSizingResult.NoTrade -> return PositionConstructionPlanResult.Failed(lotResult.reason)
        }

        // maxLayers derived from budget, never a blind constant.
        val layersFromBudget = if (riskPerLayer > 0.0) (remainingRiskBudget / riskPerLayer).toInt() else 0
        val exposureHeadroomLots = (maxExposureLots - currentExposureLots).coerceAtLeast(0.0)
        val layersFromExposure = if (initialLot > 0.0) (exposureHeadroomLots / initialLot).toInt() else 0
        val maxLayers = minOf(layersFromBudget, layersFromExposure).coerceAtLeast(0)

        val marginPerLot = specs.marginRequirementPerLot ?: return PositionConstructionPlanResult.Failed("marginRequirementPerLot not available")
        val expectedTotalMargin = initialLot * marginPerLot * maxLayers.coerceAtLeast(1)

        return PositionConstructionPlanResult.Success(
            PositionConstructionPlan(
                initialLot = initialLot, maxLayers = maxLayers,
                maxBasketExposureLots = minOf(exposureHeadroomLots, initialLot * maxLayers),
                riskPerLayer = riskPerLayer, remainingRiskBudget = remainingRiskBudget,
                expectedTotalMargin = expectedTotalMargin, maxLossUnderModel = riskPerLayer * maxLayers.coerceAtLeast(1)
            )
        )
    }
}

sealed class PositionConstructionPlanResult {
    data class Success(val plan: PositionConstructionPlan) : PositionConstructionPlanResult()
    data class Failed(val reason: String) : PositionConstructionPlanResult()
}

/**
 * Owner: Decision / Basket State (Phase F8)
 *
 * NAMED DISTINCTLY from the Account State Layer's `GridState` (which is
 * derived purely from open PositionStates and untouched by this phase) —
 * this is Engine 3's OWN risk-aware view, carrying identity (F9) and
 * quality-over-time that GridState was never meant to hold.
 */
data class RiskBasketState(
    val basketId: String,
    val campaignId: String,
    val opportunityId: String,
    val symbol: String,
    val direction: TradeDirection,
    val layerCount: Int,
    val averageEntryPrice: Double,
    val totalVolume: Double,
    val basketPnl: Double,
    val basketRisk: Double,
    val entryQualityAtOrigin: Double,
    val currentQuality: Double,
    val riskAllocationUsed: Double,
    val remainingAllocation: Double,
    val invalidated: Boolean,
    val invalidationReason: String?,
    val lastLayerAtNs: Long,
    val layerIds: List<String>
)
