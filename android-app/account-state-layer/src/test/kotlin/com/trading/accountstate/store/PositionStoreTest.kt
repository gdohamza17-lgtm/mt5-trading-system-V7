package com.trading.accountstate.store

import com.trading.accountstate.model.CriticalEvent
import com.trading.accountstate.model.TradeDirection
import com.trading.engine1.core.EventEnvelope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/**
 * P0-5 regression: a partial close is reported as an UPDATED event (not a
 * new OPENED), and the store must actually apply the new lot from it, not
 * just currentPnl. Reproduces the exact scenario from the P0-4/5/6
 * verification gate: OPEN 1.00 -> partial close 0.40 -> actual 0.60 ->
 * AccountState/GridState must read 0.60, not the stale 1.00.
 *
 * NOT run by a Kotlin compiler in this environment (no kotlinc/Gradle
 * toolchain available); written and reviewed against the exact production
 * signatures of PositionStore/CriticalEvent/GridState.
 */
class PositionStoreTest {

    private fun envelopeAt(ms: Long) = EventEnvelope(
        exchangeTs = ms, receivedAtMs = ms, receivedAtNs = ms * 1_000_000L,
        sequenceId = 0L, streamId = "test", payload = Unit
    )

    @Test
    fun `partial close UPDATED event with lot actually reduces stored lot and GridState totalLot`() {
        val store = PositionStore()
        store.applyOpened(
            CriticalEvent.PositionOpened(
                envelope = envelopeAt(1000), positionId = "p1", symbol = "XAUUSD",
                direction = TradeDirection.BUY, lot = 1.00, entryPrice = 2400.0, gridLevel = 0
            )
        )
        assertEquals(1.00, store.gridState("XAUUSD", TradeDirection.BUY).totalLot)

        // Partial close: 0.40 closed at the broker, 0.60 remains -- reported
        // as an UPDATED event carrying the new (remaining) volume, exactly
        // as BridgeExpert.mq5's OnTradeTransaction now does.
        store.applyUpdated(
            CriticalEvent.PositionUpdated(
                envelope = envelopeAt(2000), positionId = "p1", currentPnl = 12.5, lot = 0.60
            )
        )

        assertEquals(0.60, store.openPositions("XAUUSD").single().lot)
        assertEquals(0.60, store.gridState("XAUUSD", TradeDirection.BUY).totalLot, "GridState must reflect the real remaining volume after a partial close")
        assertEquals(12.5, store.openPositions("XAUUSD").single().currentPnl)
    }

    @Test
    fun `UPDATED event with null lot (pure PnL refresh) leaves lot unchanged`() {
        val store = PositionStore()
        store.applyOpened(
            CriticalEvent.PositionOpened(
                envelope = envelopeAt(1000), positionId = "p1", symbol = "XAUUSD",
                direction = TradeDirection.BUY, lot = 1.00, entryPrice = 2400.0, gridLevel = 0
            )
        )

        store.applyUpdated(
            CriticalEvent.PositionUpdated(envelope = envelopeAt(2000), positionId = "p1", currentPnl = 3.0, lot = null)
        )

        assertEquals(1.00, store.openPositions("XAUUSD").single().lot, "a PnL-only refresh must never zero out or otherwise change lot")
        assertEquals(3.0, store.openPositions("XAUUSD").single().currentPnl)
    }

    @Test
    fun `two successive partial closes converge GridState toward the real remaining volume`() {
        val store = PositionStore()
        store.applyOpened(
            CriticalEvent.PositionOpened(
                envelope = envelopeAt(1000), positionId = "p1", symbol = "XAUUSD",
                direction = TradeDirection.BUY, lot = 1.00, entryPrice = 2400.0, gridLevel = 0
            )
        )
        store.applyUpdated(CriticalEvent.PositionUpdated(envelopeAt(2000), "p1", currentPnl = 5.0, lot = 0.60))
        store.applyUpdated(CriticalEvent.PositionUpdated(envelopeAt(3000), "p1", currentPnl = 2.0, lot = 0.20))

        assertEquals(0.20, store.gridState("XAUUSD", TradeDirection.BUY).totalLot)
    }

    // --- P0-3: GridState direction-awareness ---

    @Test
    fun `P0-3 -- GridState(BUY) and GridState(SELL) on the same symbol are fully independent -- totalLot, basketPnl, weightedEntry, direction`() {
        val store = PositionStore()
        store.applyOpened(CriticalEvent.PositionOpened(envelopeAt(1000), "buy1", "XAUUSD", TradeDirection.BUY, lot = 0.50, entryPrice = 2400.0, gridLevel = 0))
        store.applyOpened(CriticalEvent.PositionOpened(envelopeAt(1100), "sell1", "XAUUSD", TradeDirection.SELL, lot = 0.30, entryPrice = 2410.0, gridLevel = 0))
        store.applyUpdated(CriticalEvent.PositionUpdated(envelopeAt(2000), "buy1", currentPnl = 15.0, lot = null))
        store.applyUpdated(CriticalEvent.PositionUpdated(envelopeAt(2000), "sell1", currentPnl = -4.0, lot = null))

        val buyGrid = store.gridState("XAUUSD", TradeDirection.BUY)
        val sellGrid = store.gridState("XAUUSD", TradeDirection.SELL)

        // BEFORE this round: a single gridState("XAUUSD") call would have
        // collapsed both of these into one GridState -- totalLot = 0.80
        // (0.50 + 0.30, meaningless when summing opposing directions),
        // basketPnl = 11.0 (15.0 + -4.0, masking the SELL loss behind the
        // BUY profit), direction = "BUY" (arbitrary -- whichever opened
        // first), weightedEntry blending both entry prices. Every one of
        // those values is now independently correct per direction instead.
        assertEquals(0.50, buyGrid.totalLot); assertEquals(0.30, sellGrid.totalLot)
        assertEquals(15.0, buyGrid.basketPnl); assertEquals(-4.0, sellGrid.basketPnl)
        assertEquals(2400.0, buyGrid.averageEntryPrice); assertEquals(2410.0, sellGrid.averageEntryPrice)
        assertEquals(TradeDirection.BUY, buyGrid.direction); assertEquals(TradeDirection.SELL, sellGrid.direction)
        assertEquals(1, buyGrid.layerCount); assertEquals(1, sellGrid.layerCount)

        // CRITICAL INVARIANT: neither grid's totalLot equals the sum of
        // both baskets -- there is no code path left that adds them.
        assertNotEquals(0.80, buyGrid.totalLot)
        assertNotEquals(0.80, sellGrid.totalLot)
        assertNotEquals(11.0, buyGrid.basketPnl)
        assertNotEquals(11.0, sellGrid.basketPnl)
    }

    @Test
    fun `P0-3 -- activeDirections reports both BUY and SELL when both baskets are open, and only the surviving one after a close`() {
        val store = PositionStore()
        store.applyOpened(CriticalEvent.PositionOpened(envelopeAt(1000), "buy1", "XAUUSD", TradeDirection.BUY, lot = 0.50, entryPrice = 2400.0, gridLevel = 0))
        store.applyOpened(CriticalEvent.PositionOpened(envelopeAt(1100), "sell1", "XAUUSD", TradeDirection.SELL, lot = 0.30, entryPrice = 2410.0, gridLevel = 0))
        assertEquals(setOf(TradeDirection.BUY, TradeDirection.SELL), store.activeDirections("XAUUSD"))

        store.applyClosed(CriticalEvent.PositionClosed(envelopeAt(2000), "buy1"))
        assertEquals(setOf(TradeDirection.SELL), store.activeDirections("XAUUSD"),
            "CLOSE BUY must leave the SELL basket's presence in activeDirections completely untouched")
        assertEquals(0.30, store.gridState("XAUUSD", TradeDirection.SELL).totalLot, "SELL exposure itself must be untouched by the BUY close")
        assertEquals(0, store.gridState("XAUUSD", TradeDirection.BUY).layerCount, "BUY basket is gone")
    }

    @Test
    fun `P0-3 -- querying a direction with no open positions returns an empty GridState (direction null, layerCount 0), never the other direction's data`() {
        val store = PositionStore()
        store.applyOpened(CriticalEvent.PositionOpened(envelopeAt(1000), "buy1", "XAUUSD", TradeDirection.BUY, lot = 0.50, entryPrice = 2400.0, gridLevel = 0))

        val sellGrid = store.gridState("XAUUSD", TradeDirection.SELL)
        assertEquals(0, sellGrid.layerCount)
        assertEquals(0.0, sellGrid.totalLot)
        assertNull(sellGrid.direction)
        assertEquals(setOf(TradeDirection.BUY), store.activeDirections("XAUUSD"))
    }

    // --- Portfolio-level exposure fix: RiskConfig.maxExposureLots is BUY+SELL <= max, not each direction independently ---

    @Test
    fun `portfolio exposure -- required scenario -- BUY 3_0 + SELL 3_0, max 5_0 -- totalExposureLots is the aggregate 6_0, not either direction's 3_0`() {
        val store = PositionStore()
        store.applyOpened(CriticalEvent.PositionOpened(envelopeAt(1000), "buy1", "XAUUSD", TradeDirection.BUY, lot = 3.0, entryPrice = 2400.0, gridLevel = 0))
        store.applyOpened(CriticalEvent.PositionOpened(envelopeAt(1100), "sell1", "XAUUSD", TradeDirection.SELL, lot = 3.0, entryPrice = 2410.0, gridLevel = 0))

        // Basket-level state (gridState) stays correctly direction-scoped --
        // this fix does NOT touch it, only totalExposureLots().
        assertEquals(3.0, store.gridState("XAUUSD", TradeDirection.BUY).totalLot)
        assertEquals(3.0, store.gridState("XAUUSD", TradeDirection.SELL).totalLot)

        val aggregate = store.totalExposureLots("XAUUSD")
        assertEquals(6.0, aggregate, "portfolio-level total must be 6.0 (3.0+3.0), the required scenario's exact number")

        // The bug this fix closes: reading EITHER direction alone (3.0)
        // against max=5.0 would wrongly pass -- only the aggregate (6.0)
        // correctly exceeds it. This mirrors HardRiskVetoChecker.kt line
        // 49's `currentExposureLots >= maxExposureLots` exactly.
        val maxExposureLots = 5.0
        assertTrue(3.0 < maxExposureLots, "sanity: neither direction alone would trip the gate")
        assertTrue(aggregate >= maxExposureLots, "the aggregate MUST trip the gate -- this is the required invariant")
    }

    @Test
    fun `portfolio exposure -- mirrored cases -- BUY only, SELL only, below cap, above cap`() {
        val maxExposureLots = 5.0

        val buyOnly = PositionStore()
        buyOnly.applyOpened(CriticalEvent.PositionOpened(envelopeAt(1000), "buy1", "XAUUSD", TradeDirection.BUY, lot = 3.0, entryPrice = 2400.0, gridLevel = 0))
        assertEquals(3.0, buyOnly.totalExposureLots("XAUUSD"))
        assertTrue(buyOnly.totalExposureLots("XAUUSD") < maxExposureLots, "BUY only (3.0) must not trip the gate")

        val sellOnly = PositionStore()
        sellOnly.applyOpened(CriticalEvent.PositionOpened(envelopeAt(1000), "sell1", "XAUUSD", TradeDirection.SELL, lot = 3.0, entryPrice = 2410.0, gridLevel = 0))
        assertEquals(3.0, sellOnly.totalExposureLots("XAUUSD"))
        assertTrue(sellOnly.totalExposureLots("XAUUSD") < maxExposureLots, "SELL only (3.0) must not trip the gate")

        val belowCap = PositionStore()
        belowCap.applyOpened(CriticalEvent.PositionOpened(envelopeAt(1000), "buy1", "XAUUSD", TradeDirection.BUY, lot = 1.5, entryPrice = 2400.0, gridLevel = 0))
        belowCap.applyOpened(CriticalEvent.PositionOpened(envelopeAt(1100), "sell1", "XAUUSD", TradeDirection.SELL, lot = 1.0, entryPrice = 2410.0, gridLevel = 0))
        assertEquals(2.5, belowCap.totalExposureLots("XAUUSD"), "1.5+1.0, never either direction alone")
        assertTrue(belowCap.totalExposureLots("XAUUSD") < maxExposureLots, "BUY+SELL below cap (2.5) must not trip the gate")

        val aboveCap = PositionStore()
        aboveCap.applyOpened(CriticalEvent.PositionOpened(envelopeAt(1000), "buy1", "XAUUSD", TradeDirection.BUY, lot = 3.5, entryPrice = 2400.0, gridLevel = 0))
        aboveCap.applyOpened(CriticalEvent.PositionOpened(envelopeAt(1100), "sell1", "XAUUSD", TradeDirection.SELL, lot = 2.0, entryPrice = 2410.0, gridLevel = 0))
        assertEquals(5.5, aboveCap.totalExposureLots("XAUUSD"), "3.5+2.0, never either direction alone")
        assertTrue(aboveCap.totalExposureLots("XAUUSD") >= maxExposureLots, "BUY+SELL above cap (5.5) MUST trip the gate")
        // Cross-check: basket-level state stays independently correct even
        // in the above-cap scenario -- this fix changes only the
        // maxExposureLots INPUT, nothing about per-direction GridState.
        assertEquals(3.5, aboveCap.gridState("XAUUSD", TradeDirection.BUY).totalLot)
        assertEquals(2.0, aboveCap.gridState("XAUUSD", TradeDirection.SELL).totalLot)
    }

    @Test
    fun `P1-3 regression -- an older out-of-order UPDATED must not overwrite a newer one`() {
        // The exact scenario reproduced by the Trade State Integrity Gate's
        // OutOfOrder-005 run: newer lot=0.60 (ts=2000) arrives FIRST, then
        // an older, out-of-order lot=1.00 (ts=1500) arrives SECOND. Before
        // the P1-3 fix, PositionStore.applyUpdated() had no ordering check
        // at all and the stale event won -- final lot was wrongly 1.00.
        val store = PositionStore()
        store.applyOpened(
            CriticalEvent.PositionOpened(
                envelope = envelopeAt(1000), positionId = "p1", symbol = "XAUUSD",
                direction = TradeDirection.BUY, lot = 1.00, entryPrice = 2400.0, gridLevel = 0
            )
        )
        store.applyUpdated(CriticalEvent.PositionUpdated(envelopeAt(2000), "p1", currentPnl = 8.0, lot = 0.60))
        store.applyUpdated(CriticalEvent.PositionUpdated(envelopeAt(1500), "p1", currentPnl = 0.0, lot = 1.00))

        assertEquals(0.60, store.openPositions("XAUUSD").single().lot,
            "an older/out-of-order UPDATED must never overwrite a newer one")
    }

    @Test
    fun `P1-3 -- a stale CLOSED-then-late-UPDATED does not resurrect the position`() {
        val store = PositionStore()
        store.applyOpened(
            CriticalEvent.PositionOpened(
                envelope = envelopeAt(1000), positionId = "p1", symbol = "XAUUSD",
                direction = TradeDirection.BUY, lot = 1.00, entryPrice = 2400.0, gridLevel = 0
            )
        )
        store.applyClosed(CriticalEvent.PositionClosed(envelopeAt(4000), "p1"))
        assertEquals(emptyList(), store.openPositions("XAUUSD"))

        store.applyUpdated(CriticalEvent.PositionUpdated(envelopeAt(3500), "p1", currentPnl = 999.0, lot = 0.99))
        assertEquals(emptyList(), store.openPositions("XAUUSD"),
            "a late UPDATED older than the CLOSED event must not resurrect the position")
    }
}
