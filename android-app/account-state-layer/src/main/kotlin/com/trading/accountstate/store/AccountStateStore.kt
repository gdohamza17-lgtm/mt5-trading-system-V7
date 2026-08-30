package com.trading.accountstate.store

import com.trading.accountstate.model.AccountState
import com.trading.accountstate.model.CriticalEvent

/**
 * Owner: Account State Layer
 * Single source of truth for AccountState. Writes only happen from the
 * layer's own event consumption loop; reads (from Engine 3/4) can happen
 * from any thread, hence @Volatile rather than requiring callers to
 * synchronize.
 */
class AccountStateStore {
    @Volatile private var current: AccountState = AccountState(
        balance = 0.0, equity = 0.0, freeMargin = 0.0, marginLevelPercent = null, asOfMs = 0L
    )

    fun current(): AccountState = current

    /**
     * STALE-OVERWRITE GATE (audit fix, section 11 invariant: "Older Account
     * State cannot overwrite newer state"). Previously this unconditionally
     * replaced [current] with whatever snapshot arrived, with no ordering
     * check at all -- an out-of-order or replayed AccountSnapshot (e.g.
     * after a reconnect, or a race between two ingestion paths) could
     * silently overwrite fresher equity/margin numbers with stale ones,
     * and those numbers feed RiskBudgetController.reserve() and
     * HardRiskVetoChecker's margin/exposure checks directly. Returns
     * whether the snapshot was applied, purely for observability/testing
     * -- callers do not need to branch on it.
     */
    @Synchronized
    fun applySnapshot(event: CriticalEvent.AccountSnapshot): Boolean {
        val incomingAsOfMs = event.envelope.receivedAtMs
        if (incomingAsOfMs <= current.asOfMs) {
            return false
        }
        current = AccountState(
            balance = event.balance,
            equity = event.equity,
            freeMargin = event.freeMargin,
            marginLevelPercent = event.marginLevelPercent,
            asOfMs = incomingAsOfMs
        )
        return true
    }
}
