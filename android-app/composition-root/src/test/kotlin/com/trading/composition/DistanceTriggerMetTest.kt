package com.trading.composition

import com.trading.accountstate.model.TradeDirection
import com.trading.engine2.depth.PriceLevelTracker
import com.trading.engine2.zones.FlowResponseHint
import com.trading.engine2.zones.LiquidityZone
import com.trading.engine2.zones.PriceResponse
import com.trading.engine2.zones.ZoneStatus
import com.trading.engine3.entry.EntryTimingStateMachine
import com.trading.engine3.entry.TriggerEvaluationInputs
import com.trading.engine3.entry.TriggerState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Regression tests for CompositionRoot.computePriceEnteredZone() -- the
 * user-approved distanceTriggerMet = priceEnteredZone adapter. Reuses
 * EntryZoneBuilder's exact existing bestPrice-selection rule (bestBid for
 * BUY, bestAsk for SELL) and EntryZone's own documented zone-entry range
 * check -- no new threshold introduced.
 *
 * NOT run by a Kotlin compiler in this environment (no kotlinc/Gradle
 * toolchain available); written and reviewed against the exact production
 * signatures.
 */
class DistanceTriggerMetTest {

    private fun zone(lower: Double, upper: Double) = LiquidityZone(
        symbol = "XAUUSD", side = PriceLevelTracker.Side.BID, lowerPrice = lower, upperPrice = upper,
        totalVolume = 10.0, peakVolume = 10.0, currentVolume = 10.0, ageNs = 0L, persistenceNs = 0L,
        depletionScore = 0.0, replenishmentScore = 0.0, distanceToMarket = 0.0,
        priceResponse = PriceResponse.NONE, flowResponse = FlowResponseHint.NOT_EVALUATED,
        strength = 0.6, status = ZoneStatus.ACTIVE
    )

    @Test
    fun `price outside the zone -- false`() {
        val z = zone(lower = 2400.0, upper = 2401.0)
        assertFalse(CompositionRoot.computePriceEnteredZone(z, TradeDirection.BUY, bestBid = 2399.0, bestAsk = 2399.2))
        assertFalse(CompositionRoot.computePriceEnteredZone(z, TradeDirection.BUY, bestBid = 2402.0, bestAsk = 2402.2))
    }

    @Test
    fun `price inside a valid zone -- true`() {
        val z = zone(lower = 2400.0, upper = 2401.0)
        assertTrue(CompositionRoot.computePriceEnteredZone(z, TradeDirection.BUY, bestBid = 2400.5, bestAsk = 2400.7))
    }

    @Test
    fun `BUY uses bestBid, SELL uses bestAsk -- correct side of the zone, matching EntryZoneBuilder`() {
        val z = zone(lower = 2400.0, upper = 2401.0)
        // bestBid is inside the zone, bestAsk is not -- BUY must use bestBid (true), SELL must use bestAsk (false)
        assertTrue(CompositionRoot.computePriceEnteredZone(z, TradeDirection.BUY, bestBid = 2400.5, bestAsk = 2402.0))
        assertFalse(CompositionRoot.computePriceEnteredZone(z, TradeDirection.SELL, bestBid = 2400.5, bestAsk = 2402.0))

        // reverse: bestAsk inside, bestBid not -- SELL true, BUY false
        assertFalse(CompositionRoot.computePriceEnteredZone(z, TradeDirection.BUY, bestBid = 2399.0, bestAsk = 2400.5))
        assertTrue(CompositionRoot.computePriceEnteredZone(z, TradeDirection.SELL, bestBid = 2399.0, bestAsk = 2400.5))
    }

    @Test
    fun `boundary behavior -- inclusive at both edges, matching the documented range 'enters [lower, upper]'`() {
        val z = zone(lower = 2400.0, upper = 2401.0)
        assertTrue(CompositionRoot.computePriceEnteredZone(z, TradeDirection.BUY, bestBid = 2400.0, bestAsk = 2400.1)) // exactly at lower edge
        assertTrue(CompositionRoot.computePriceEnteredZone(z, TradeDirection.BUY, bestBid = 2401.0, bestAsk = 2401.1)) // exactly at upper edge
        assertFalse(CompositionRoot.computePriceEnteredZone(z, TradeDirection.BUY, bestBid = 2399.9999, bestAsk = 2400.0)) // just below lower edge
        assertFalse(CompositionRoot.computePriceEnteredZone(z, TradeDirection.BUY, bestBid = 2401.0001, bestAsk = 2401.1)) // just above upper edge
    }

    @Test
    fun `output is a well-behaved priceEnteredZone input to the real EntryTimingStateMachine`() {
        // Proves the adapter's boolean is usable exactly as
        // EntryTimingStateMachine expects: false keeps a session in
        // WAITING_FOR_TRIGGER (with the other five conditions forced
        // true, so priceEnteredZone alone is what's being isolated here).
        val z = zone(lower = 2400.0, upper = 2401.0)
        val machine = EntryTimingStateMachine()
        machine.startSession("opp-1", nowNs = 0L, expiresAtNs = 1_000_000_000_000L, maxTriggerAgeNs = 1_000_000_000_000L)

        val priceOutside = CompositionRoot.computePriceEnteredZone(z, TradeDirection.BUY, bestBid = 2399.0, bestAsk = 2399.2)
        val resultWaiting = machine.evaluate("opp-1", TriggerEvaluationInputs(
            nowNs = 1L, zoneStillValid = true, priceEnteredZone = priceOutside,
            ofiConfirms = true, micropriceConfirms = true, flowConfirms = true,
            sweepOrAbsorptionConfirms = true, wallReliabilityStillValid = true
        ))
        assertEquals(TriggerState.WAITING_FOR_TRIGGER, resultWaiting.state)
        assertTrue("price entered zone" in resultWaiting.reasonsPending)

        val priceInside = CompositionRoot.computePriceEnteredZone(z, TradeDirection.BUY, bestBid = 2400.5, bestAsk = 2400.7)
        val resultTriggered = machine.evaluate("opp-1", TriggerEvaluationInputs(
            nowNs = 2L, zoneStillValid = true, priceEnteredZone = priceInside,
            ofiConfirms = true, micropriceConfirms = true, flowConfirms = true,
            sweepOrAbsorptionConfirms = true, wallReliabilityStillValid = true
        ))
        assertEquals(TriggerState.TRIGGERED, resultTriggered.state)
        assertTrue("price entered zone" in resultTriggered.reasonsMet)
    }
}
