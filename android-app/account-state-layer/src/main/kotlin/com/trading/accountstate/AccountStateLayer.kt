package com.trading.accountstate

import com.trading.accountstate.model.AccountState
import com.trading.accountstate.model.CriticalEvent
import com.trading.accountstate.model.GridState
import com.trading.accountstate.store.AccountStateStore
import com.trading.accountstate.store.PositionStore

/**
 * Owner: Account State Layer — sits between the REAL execution venue and
 * Engine 3/4:
 *
 *   MT5 Bridge (Engine 4) -- CriticalEvent via ingest() --> AccountStateLayer
 *        v
 *   AccountStateStore + PositionStore (single source of truth)
 *        v
 *   AccountState / GridState  -- read-only --> Engine 3 (Decision)
 *
 * ARCHITECTURAL CORRECTION (per the confirmed MT5 execution decision): this
 * class is now DELIBERATELY transport-agnostic — it no longer subscribes to
 * Engine 1's EventBus.critical itself, because Engine 1 (cTrader) is a data
 * source, not the account where trades actually execute. cTrader account/
 * position data would be a DIFFERENT account than the real MT5 trading
 * account and must not be treated as truth here.
 *
 * Whoever owns the real execution venue's event stream (Engine 4's MT5
 * bridge client) calls ingest() directly with CriticalEvent instances built
 * via BridgeEventMapper. This also means Account State Layer has ZERO
 * dependency on Engine 1 now — verify with the same import audit used
 * earlier in this project.
 */
class AccountStateLayer {
    private val accountStore = AccountStateStore()
    private val positionStore = PositionStore()

    /** Call this for every CriticalEvent produced by whichever venue is the source of truth (MT5 bridge). */
    fun ingest(event: CriticalEvent) {
        when (event) {
            is CriticalEvent.AccountSnapshot -> accountStore.applySnapshot(event)
            is CriticalEvent.PositionOpened -> positionStore.applyOpened(event)
            is CriticalEvent.PositionUpdated -> positionStore.applyUpdated(event)
            is CriticalEvent.PositionClosed -> positionStore.applyClosed(event)
        }
    }

    // --- Read-only accessors for Engine 3 / Engine 4 ---

    fun accountState(): AccountState = accountStore.current()

    /**
     * P0-3 fix (this round): now requires [direction] -- see
     * PositionStore.gridState()'s kdoc for the full before/after trace.
     * Callers that don't yet know which direction(s) are active for a
     * symbol should call [activeDirections] first.
     */
    fun gridState(symbol: String, direction: com.trading.accountstate.model.TradeDirection): GridState = positionStore.gridState(symbol, direction)

    /** P0-3 fix (this round): which directions currently have an open basket for [symbol]. */
    fun activeDirections(symbol: String): Set<com.trading.accountstate.model.TradeDirection> = positionStore.activeDirections(symbol)

    /**
     * Portfolio-level exposure fix (this round). Sums lot across BOTH
     * directions for [symbol] -- for RiskConfig.maxExposureLots (a
     * confirmed account/portfolio-level cap) ONLY. See
     * PositionStore.totalExposureLots()'s kdoc for the full audit trail.
     * Never use this for basket-level decisions -- use
     * gridState(symbol, direction) for those.
     */
    fun totalExposureLots(symbol: String): Double = positionStore.totalExposureLots(symbol)
}
