package com.trading.engine3.decision

import com.trading.accountstate.model.AccountState
import com.trading.accountstate.model.GridState
import com.trading.engine2.aggregator.MarketState
import com.trading.engine3.exit.ExitEngine
import com.trading.engine3.grid.GridEngine
import com.trading.engine3.model.ExecutionCommand
import com.trading.engine3.model.RiskConfig

/**
 * Owner: Decision (Engine 3) — top-level entry point.
 * Input: MarketState (Bridge 4, from Engine 2) + AccountState/GridState
 * (owned by Execution/Position Manager, read here only).
 * Output: ExecutionCommand (Bridge 5, to Engine 4 — not yet built).
 *
 * PRIORITY RULE (deliberate): exit evaluation ALWAYS runs before entry/layer
 * evaluation. A basket that needs to close because its premise is
 * invalidated must never be left open just because the same tick also looks
 * like a fresh entry opportunity in the opposite direction — that would be
 * two conflicting decisions fighting each other. Exit gets checked first,
 * and if it produces a real action, entry/layer logic is skipped this tick.
 */
class DecisionEngine(
    private val gridEngine: GridEngine = GridEngine(),
    private val exitEngine: ExitEngine = ExitEngine()
) {
    fun decide(
        marketState: MarketState,
        account: AccountState,
        grid: GridState,
        config: RiskConfig,
        currentPrice: Double
    ): ExecutionCommand {
        val exitDecision = exitEngine.decide(marketState, grid)
        val exitIsRealAction = exitDecision !is ExecutionCommand.NoAction
        if (exitIsRealAction) return exitDecision

        return gridEngine.decide(marketState, account, grid, config, currentPrice)
    }
}
