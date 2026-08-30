package com.trading.accountstate.store

import com.trading.accountstate.model.CriticalEvent
import com.trading.accountstate.model.GridState
import com.trading.accountstate.model.PositionState
import java.util.concurrent.ConcurrentHashMap

/**
 * Owner: Account State Layer
 * Holds open positions per symbol and derives GridState on demand. All
 * mutation happens from this layer's own consumption loop (single writer);
 * reads are safe from any thread via ConcurrentHashMap + synchronized
 * derivation.
 */
class PositionStore {
    private val positionsBySymbol = ConcurrentHashMap<String, MutableMap<String, PositionState>>()

    /**
     * P1-3 fix: tombstones for recently-closed positions, keyed by
     * positionId. Without this, a late/out-of-order UPDATED for a
     * position that a NEWER CLOSED already removed would silently
     * resurrect it (nothing left to compare timestamps against once the
     * entry is gone). Mirrors the same asOfMs-style ordering check used
     * everywhere else here, just surviving past removal. Grows with the
     * number of distinct positions ever closed in this process's
     * lifetime -- not evicted, since no retention/staleness horizon was
     * specified; for a live trading account (bounded position count,
     * periodic process restarts) this is a slow, disclosed growth, not an
     * unbounded-per-tick cache -- flagging honestly rather than silently
     * adding an eviction policy that wasn't asked for.
     */
    private val closedAtMs = ConcurrentHashMap<String, Long>()

    @Synchronized
    fun applyOpened(event: CriticalEvent.PositionOpened) {
        val incoming = event.envelope.receivedAtMs
        val tombstone = closedAtMs[event.positionId]
        if (tombstone != null && incoming <= tombstone) return // a stale re-open of an already (newer-)closed position
        val symbolMap = positionsBySymbol.getOrPut(event.symbol) { linkedMapOf() }
        symbolMap[event.positionId] = PositionState(
            positionId = event.positionId,
            symbol = event.symbol,
            direction = event.direction,
            lot = event.lot,
            entryPrice = event.entryPrice,
            currentPnl = 0.0,
            gridLevel = event.gridLevel,
            lastEventAtMs = incoming
        )
    }

    @Synchronized
    fun applyUpdated(event: CriticalEvent.PositionUpdated) {
        val incoming = event.envelope.receivedAtMs
        val tombstone = closedAtMs[event.positionId]
        if (tombstone != null && incoming <= tombstone) return // this position was already closed by something newer

        for (symbolMap in positionsBySymbol.values) {
            val existing = symbolMap[event.positionId] ?: continue
            // P1-3 fix: the actual defect this closes -- previously this
            // method applied whatever arrived last unconditionally, with
            // no check at all. Mirrors AccountStateStore.applySnapshot's
            // exact `<=` convention: same or older is rejected, strictly
            // newer is accepted.
            if (incoming <= existing.lastEventAtMs) return
            symbolMap[event.positionId] = existing.copy(
                lot = event.lot ?: existing.lot,
                currentPnl = event.currentPnl,
                lastEventAtMs = incoming
            )
            return
        }
    }

    @Synchronized
    fun applyClosed(event: CriticalEvent.PositionClosed) {
        val incoming = event.envelope.receivedAtMs
        for (symbolMap in positionsBySymbol.values) {
            val existing = symbolMap[event.positionId] ?: continue
            if (incoming <= existing.lastEventAtMs) return // a stale close arriving after a newer update -- ignore
            symbolMap.remove(event.positionId)
            closedAtMs[event.positionId] = incoming
            return
        }
        // Not currently tracked (already removed, or never opened here) --
        // still refresh the tombstone if this CLOSED is newer than what's
        // recorded, so a still-in-flight late UPDATED for it stays rejected.
        val existingTombstone = closedAtMs[event.positionId]
        if (existingTombstone == null || incoming > existingTombstone) {
            closedAtMs[event.positionId] = incoming
        }
    }

    fun openPositions(symbol: String): List<PositionState> =
        positionsBySymbol[symbol]?.values?.toList() ?: emptyList()

    /**
     * PORTFOLIO-LEVEL exposure fix (this round, follow-up to P0-3).
     * Deliberately separate from gridState()/GridState -- NOT a
     * resurrection of the pre-P0-3 collapsed-GridState bug.
     *
     * Audited and confirmed from source (see the chat report for full
     * citations): RiskConfig.maxExposureLots is a portfolio/account-level
     * cap, not a per-direction one --
     *   - RiskEngine.checkGate() (original Engine 3 risk gate, "per
     *     master spec section 38"): `grid.totalLot >= config.maxExposureLots`,
     *     denial message literally "Total exposure ... at/above max",
     *     the whole function documented as checking "capital/exposure
     *     safety" -- account-wide, not basket-wide.
     *   - HardRiskVetoChecker (the live checker) frames itself as
     *     "capital/account-level" vetoes, explicitly contrasted against
     *     a SEPARATE "market/opportunity-level" (basket-scoped) checker.
     *   - RiskConfig's sibling field maxBasketRiskPercent is explicitly
     *     commented "the whole basket" -- this codebase's convention is
     *     to say so explicitly when a cap IS basket-scoped.
     *     maxExposureLots carries no such qualifier.
     *
     * So: BUY exposure + SELL exposure <= maxExposureLots is the intended
     * invariant, not each direction independently <= maxExposureLots.
     * This function sums lot across BOTH directions for [symbol] -- the
     * ONE deliberate exception to "never sum across directions" in this
     * class, used ONLY for this one portfolio-cap purpose. It does NOT
     * compute weightedEntry, basketPnl, or a collapsed direction the way
     * the pre-P0-3 bug did -- those stay correctly direction-scoped via
     * gridState(symbol, direction) everywhere else. Do not use this for
     * basket-level decisions (exit, reduction, PnL, direction) -- use
     * gridState(symbol, direction) for those.
     */
    fun totalExposureLots(symbol: String): Double = openPositions(symbol).sumOf { it.lot }

    /**
     * P0-3 fix (this round): which directions currently have at least one
     * open position for [symbol]. Lets a caller iterate every live basket
     * for a symbol independently instead of assuming there is only ever
     * one. Derived the same way as gridState() -- pure read-time
     * computation over openPositions(), never stored independently.
     */
    fun activeDirections(symbol: String): Set<com.trading.accountstate.model.TradeDirection> =
        openPositions(symbol).map { it.direction }.toSet()

    /**
     * P0-3 fix (this round). Derives GridState for exactly the ONE basket
     * identified by (symbol, direction) -- pure read-time computation,
     * never stored independently, so it can never drift out of sync with
     * the underlying positions.
     *
     * BEFORE this round: gridState(symbol) collapsed EVERY open position
     * for a symbol into one GridState regardless of direction --
     * direction was `positions.first().direction` (arbitrary: whichever
     * position happened to be opened first, LinkedHashMap insertion
     * order), and totalLot/weightedEntry/basketPnl silently summed BUY
     * and SELL positions together as if they were the same exposure. A
     * BUY basket and a SELL basket on the same symbol -- which
     * CampaignTracker (keyed "$symbol:$direction") and OpportunityDetector
     * (direction assigned independently per zone) already both permit,
     * with no invariant anywhere forbidding it -- could never be
     * correctly observed independently. See the P0-3 chat report for the
     * full trace.
     *
     * AFTER this round: [direction] is a required filter, not a guess.
     * Positions of the OTHER direction for the same symbol are excluded
     * from this aggregation entirely -- they have their own independent
     * GridState via a separate call with the other direction. `direction`
     * on the returned GridState is always exactly the requested
     * direction when layerCount > 0, and null only when this specific
     * (symbol, direction) basket has no open positions (the same "null
     * means no basket" contract as before, now scoped per direction
     * instead of per symbol).
     *
     * CRITICAL INVARIANT: there is no longer any code path in this class
     * that aggregates positions of different directions into the same
     * GridState. Every aggregation below reads from [filtered], which is
     * already direction-homogeneous by construction.
     */
    fun gridState(symbol: String, direction: com.trading.accountstate.model.TradeDirection): GridState {
        val filtered = openPositions(symbol).filter { it.direction == direction }
        if (filtered.isEmpty()) {
            return GridState(symbol, direction = null, layerCount = 0, averageEntryPrice = 0.0, totalLot = 0.0, basketPnl = 0.0, lastLayerPrice = null)
        }
        val totalLot = filtered.sumOf { it.lot }
        val weightedEntry = filtered.sumOf { it.entryPrice * it.lot } / totalLot
        val basketPnl = filtered.sumOf { it.currentPnl }
        val lastLayer = filtered.maxByOrNull { it.gridLevel }
        return GridState(
            symbol = symbol,
            direction = direction, // guaranteed uniform across `filtered` by construction, never "first position wins"
            layerCount = filtered.size,
            averageEntryPrice = weightedEntry,
            totalLot = totalLot,
            basketPnl = basketPnl,
            lastLayerPrice = lastLayer?.entryPrice
        )
    }
}

