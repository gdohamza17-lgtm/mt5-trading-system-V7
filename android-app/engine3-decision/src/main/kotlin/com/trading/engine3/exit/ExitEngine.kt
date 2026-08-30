package com.trading.engine3.exit

import com.trading.accountstate.model.GridState
import com.trading.engine2.aggregator.MarketState
import com.trading.engine3.model.ExecutionCommand

/**
 * Owner: Decision / Exit
 *
 * Per the agreed design: exit when the evidence that justified entry
 * weakens, disappears, or the opposite side strengthens — captured by
 * MarketState.invalidation (computed in Engine 2's InformationAggregator).
 * This engine translates that signal (plus basket P/L) into a concrete
 * close action. It does NOT re-derive invalidation itself — Engine 2 owns
 * that computation; duplicating it here would violate ownership boundaries.
 *
 * Per master spec section 26: this does not claim to guarantee "maximum
 * profit" — it's an exit policy optimized under constraints, not a promise.
 */
class ExitEngine(
    private val weakeningPartialCloseFraction: Double = 0.5,
    private val warnConfidenceThreshold: Double = 0.35 // below this, without full invalidation yet, take partial profit
) {
    fun decide(marketState: MarketState, grid: GridState): ExecutionCommand {
        if (grid.direction == null || grid.layerCount == 0) {
            return ExecutionCommand.NoAction(marketState.symbol, "No open basket — nothing to exit")
        }
        // P0-3 fix (this round): CloseBasket/PartialCloseBasket now
        // require a direction (see ExecutionCommand.kt) -- this class is
        // dead code (never instantiated by CompositionRoot, the live
        // pipeline; only reachable via the unused DecisionEngine), kept
        // compiling with the minimum change needed, not redesigned.
        // grid.direction is non-null here by the check immediately above.
        val direction = grid.direction

        if (marketState.invalidation) {
            return if (grid.basketPnl > 0.0) {
                ExecutionCommand.CloseBasket(
                    marketState.symbol,
                    direction,
                    "Invalidation detected while basket profitable (${"%.2f".format(grid.basketPnl)}) — protecting profit before scenario reverses"
                )
            } else {
                ExecutionCommand.CloseBasket(
                    marketState.symbol,
                    direction,
                    "Invalidation detected while basket at a loss (${"%.2f".format(grid.basketPnl)}) — emergency exit, scenario premise no longer holds"
                )
            }
        }

        // Early warning: confidence eroding but not yet a full invalidation —
        // take partial profit rather than waiting for a hard flip, if we're
        // currently ahead. This is a profit-protection heuristic, not a
        // guarantee (see class doc).
        if (marketState.confidence < warnConfidenceThreshold && grid.basketPnl > 0.0) {
            return ExecutionCommand.PartialCloseBasket(
                symbol = marketState.symbol,
                fractionToClose = weakeningPartialCloseFraction,
                direction = direction,
                reason = "Confidence eroding (${"%.2f".format(marketState.confidence)}) while profitable — partial close to lock in gains, keeping remainder for continuation"
            )
        }

        return ExecutionCommand.NoAction(marketState.symbol, "Scenario still valid — holding basket")
    }
}
