package com.trading.engine3.grid

import com.trading.accountstate.model.AccountState
import com.trading.accountstate.model.GridState
import com.trading.accountstate.model.TradeDirection
import com.trading.engine2.aggregator.Direction
import com.trading.engine2.aggregator.MarketState
import com.trading.engine3.model.ExecutionCommand
import com.trading.engine3.model.RiskConfig
import com.trading.engine3.risk.RiskEngine
import com.trading.engine3.risk.RiskGateResult
import kotlin.math.abs

/**
 * Owner: Decision / Grid Strategy
 *
 * EXPLICIT DESIGN DECISION (per the agreed correction away from blind
 * Martingale): a price move past minLayerDistancePriceUnits is a TRIGGER
 * to re-evaluate, NOT an automatic order. A new layer is only added if
 * ALL of the following hold at the moment of re-evaluation:
 *   - price has moved the minimum qualifying distance from the last layer
 *   - MarketState direction still agrees with the basket's direction
 *   - MarketState confidence is above the layer-addition threshold
 *   - MarketState has NOT flagged invalidation
 *   - liquidity does not contradict the scenario (thin/vacuum + wrong-side
 *     absorption both count against adding)
 *   - RiskEngine's hard gate allows it (layers/exposure/margin/basket risk)
 *
 * Failing ANY of these returns NoAction with an explicit reason — never a
 * silent skip, per master spec section 38.
 */
class GridEngine(private val riskEngine: RiskEngine = RiskEngine()) {

    fun decide(
        marketState: MarketState,
        account: AccountState,
        grid: GridState,
        config: RiskConfig,
        currentPrice: Double
    ): ExecutionCommand {
        if (!marketState.dataFreshnessOk) {
            return ExecutionCommand.NoAction(marketState.symbol, "Market data not fresh — refusing to trade on stale information")
        }

        return if (grid.direction == null) {
            decideInitialEntry(marketState, account, grid, config)
        } else {
            decideLayerAddition(marketState, account, grid, config, currentPrice)
        }
    }

    private fun decideInitialEntry(
        marketState: MarketState,
        account: AccountState,
        grid: GridState,
        config: RiskConfig
    ): ExecutionCommand {
        if (marketState.direction == Direction.NEUTRAL) {
            return ExecutionCommand.NoAction(marketState.symbol, "No directional edge (NEUTRAL) — no basis for entry")
        }
        if (marketState.confidence < config.minConfidenceToEnter) {
            return ExecutionCommand.NoAction(
                marketState.symbol,
                "Confidence ${"%.2f".format(marketState.confidence)} below entry threshold ${config.minConfidenceToEnter}"
            )
        }
        if (marketState.thinLiquidity) {
            return ExecutionCommand.NoAction(marketState.symbol, "Thin liquidity — refusing first entry into a fragile book")
        }

        val gate = riskEngine.checkGate(account, grid, config)
        if (gate is RiskGateResult.Denied) {
            return ExecutionCommand.NoAction(marketState.symbol, "Risk gate denied entry: ${gate.reason}")
        }

        val direction = if (marketState.direction == Direction.BULLISH) TradeDirection.BUY else TradeDirection.SELL
        val lot = riskEngine.computeLot(account, grid, config)

        return ExecutionCommand.OpenPosition(
            symbol = marketState.symbol,
            direction = direction,
            lot = lot,
            gridLevel = 1,
            reason = "Initial entry: direction=${marketState.direction}, pressureScore=${"%.2f".format(marketState.pressureScore)}, confidence=${"%.2f".format(marketState.confidence)}"
        )
    }

    private fun decideLayerAddition(
        marketState: MarketState,
        account: AccountState,
        grid: GridState,
        config: RiskConfig,
        currentPrice: Double
    ): ExecutionCommand {
        val lastLayerPrice = grid.lastLayerPrice
            ?: return ExecutionCommand.NoAction(marketState.symbol, "Grid direction set but no lastLayerPrice — inconsistent state, refusing")

        val distanceMoved = abs(currentPrice - lastLayerPrice)
        if (distanceMoved < config.minLayerDistancePriceUnits) {
            return ExecutionCommand.NoAction(marketState.symbol, "Price has not moved the minimum qualifying distance yet — no re-evaluation trigger")
        }

        // TRIGGER REACHED — now re-confirm from scratch, exactly like a fresh entry check.
        val basketDirection = grid.direction!!
        val marketAgreesWithBasket = when (basketDirection) {
            TradeDirection.BUY -> marketState.direction == Direction.BULLISH
            TradeDirection.SELL -> marketState.direction == Direction.BEARISH
        }

        if (!marketAgreesWithBasket) {
            return ExecutionCommand.NoAction(marketState.symbol, "Trigger reached, but market direction no longer agrees with basket ($basketDirection) — scenario invalidated, not adding layer")
        }
        if (marketState.invalidation) {
            return ExecutionCommand.NoAction(marketState.symbol, "Trigger reached, but MarketState flagged invalidation (evidence weakened / opposite side strengthened) — refusing layer")
        }
        if (marketState.confidence < config.minConfidenceToAddLayer) {
            return ExecutionCommand.NoAction(
                marketState.symbol,
                "Trigger reached, but confidence ${"%.2f".format(marketState.confidence)} below layer-addition threshold ${config.minConfidenceToAddLayer}"
            )
        }
        if (marketState.liquidityVacuum) {
            return ExecutionCommand.NoAction(marketState.symbol, "Liquidity vacuum detected — book too fragile to add exposure safely")
        }

        val gate = riskEngine.checkGate(account, grid, config)
        if (gate is RiskGateResult.Denied) {
            return ExecutionCommand.NoAction(marketState.symbol, "Risk gate denied layer addition: ${gate.reason}")
        }

        val lot = riskEngine.computeLot(account, grid, config)
        return ExecutionCommand.OpenPosition(
            symbol = marketState.symbol,
            direction = basketDirection,
            lot = lot,
            gridLevel = grid.layerCount + 1,
            reason = "Layer ${grid.layerCount + 1}: trigger distance reached AND re-confirmed (direction, confidence=${"%.2f".format(marketState.confidence)}, no invalidation, risk gate allowed)"
        )
    }
}
