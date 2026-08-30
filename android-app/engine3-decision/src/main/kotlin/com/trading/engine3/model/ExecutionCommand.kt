package com.trading.engine3.model

import com.trading.accountstate.model.TradeDirection

/**
 * Owner: Decision (Engine 3) — this is the ONLY thing that crosses Bridge 5
 * to Execution (Engine 4). Execution must never re-analyze the market — it
 * only carries out exactly what's specified here.
 *
 * FIX (per audit item 5, instrumentation): every variant now carries
 * `decidedAtNs`, defaulting to System.nanoTime() AT CONSTRUCTION TIME —
 * this is a default parameter, not a fixed value, so every call site in
 * GridEngine/ExitEngine gets a correct real timestamp automatically without
 * needing to be touched. This is NOT a new layer or engine, just one added
 * field for latency measurement (testing-plan.md Phase 4).
 *
 * Per master spec section 38 (Safety Layer): "if any critical condition
 * fails -> NO TRADE, not a smart guess." NoAction is a first-class,
 * loggable outcome — not the absence of a command.
 */
sealed class ExecutionCommand {
    abstract val decidedAtNs: Long
    /**
     * Added this round: previously generated fresh (and independently,
     * inconsistently) inside ExecutionCommandMapper.toOutbound() every
     * time it was called -- meaning a caller had no way to know in
     * advance what ID would actually be dispatched, making any
     * reservation/reconciliation bookkeeping keyed by "the command's ID"
     * impossible to get right. Now the ID is decided ONCE, here, at
     * construction, and threaded through unchanged. Default preserves
     * every existing call site (GridEngine, ExitEngine) without needing
     * to touch them.
     */
    abstract val clientCommandId: String

    data class OpenPosition(
        val symbol: String,
        val direction: TradeDirection,
        val lot: Double,
        val gridLevel: Int,
        val reason: String,
        override val decidedAtNs: Long = System.nanoTime(),
        override val clientCommandId: String = java.util.UUID.randomUUID().toString(),
        /** Added this round: basket/campaign identity, needed so a caller
         * can correlate this command's eventual result back to the
         * RiskBudgetController reservation and CampaignTracker state it
         * came from. Null for existing call sites that don't supply one
         * (e.g. GridEngine, unchanged, still dead code). */
        val basketId: String? = null,
        /** Added this round: the decision/trigger reference price, where
         * already available at the moment this command was constructed
         * (CompositionRoot's bestBid/bestAsk-derived decisionPrice). Null
         * where not available. */
        val decisionPrice: Double? = null
    ) : ExecutionCommand()

    data class ClosePosition(
        val positionId: String,
        val reason: String,
        override val decidedAtNs: Long = System.nanoTime(),
        override val clientCommandId: String = java.util.UUID.randomUUID().toString()
    ) : ExecutionCommand()

    data class CloseBasket(
        val symbol: String,
        /**
         * P0-3 fix (this round): REQUIRED, no default. BEFORE this round
         * CloseBasket carried no direction at all, and the MT5 side
         * (BridgeExecuteCloseBasket) selected positions by symbol+magic
         * only -- closing EVERY position for the symbol regardless of
         * direction. A BUY-only close would also close any SELL basket
         * open on the same symbol. See the P0-3 chat report for the full
         * cross-layer trace. No default value is given deliberately: a
         * defaulted direction here would be exactly the kind of "silently
         * assume the common case" gap this fix exists to close -- every
         * call site must state which basket it means.
         */
        val direction: TradeDirection,
        val reason: String,
        override val decidedAtNs: Long = System.nanoTime(),
        override val clientCommandId: String = java.util.UUID.randomUUID().toString()
    ) : ExecutionCommand()

    data class PartialCloseBasket(
        val symbol: String,
        val fractionToClose: Double, // (0, 1)
        /** P0-3 fix (this round): REQUIRED, no default -- same reasoning as CloseBasket.direction above. */
        val direction: TradeDirection,
        val reason: String,
        override val decidedAtNs: Long = System.nanoTime(),
        override val clientCommandId: String = java.util.UUID.randomUUID().toString()
    ) : ExecutionCommand()

    /**
     * Explicit "do nothing" outcome with a reason — always emitted (never
     * just silently skipped) so Telemetry/Recorder has a full decision
     * trail, per master spec sections 30/38.
     */
    data class NoAction(
        val symbol: String,
        val reason: String,
        override val decidedAtNs: Long = System.nanoTime(),
        override val clientCommandId: String = java.util.UUID.randomUUID().toString()
    ) : ExecutionCommand()
}
