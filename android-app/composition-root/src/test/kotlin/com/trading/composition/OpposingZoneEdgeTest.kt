package com.trading.composition

import com.trading.engine2.depth.PriceLevelTracker
import com.trading.engine2.zones.AbsorptionEvent
import com.trading.engine2.zones.FlowResponseHint
import com.trading.engine2.zones.LiquidityZone
import com.trading.engine2.zones.PriceResponse
import com.trading.engine2.zones.WallAssessment
import com.trading.engine2.zones.WallType
import com.trading.engine2.zones.ZoneStatus
import com.trading.engine3.entry.OpportunityDetector
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Targeted tests for CompositionRoot.buildOpposingZoneEdge() -- this
 * session's expectedEdge resolution: "distance to the nearest valid
 * opposing liquidity zone ahead of the decision price," reusing
 * OpportunityDetector's own existing status/strength eligibility rules
 * and LiquidityZone.distanceToMarket's existing sign convention.
 *
 * NOT run by a Kotlin compiler in this environment (no kotlinc/Gradle
 * toolchain available); written and reviewed against the exact production
 * signatures.
 */
class OpposingZoneEdgeTest {

    private fun zone(
        side: PriceLevelTracker.Side,
        status: ZoneStatus,
        strength: Double,
        distanceToMarket: Double
    ): LiquidityZone = LiquidityZone(
        symbol = "XAUUSD", side = side, lowerPrice = 2400.0, upperPrice = 2400.5,
        totalVolume = 10.0, peakVolume = 10.0, currentVolume = 10.0,
        ageNs = 0L, persistenceNs = 0L, depletionScore = 0.0, replenishmentScore = 0.0,
        distanceToMarket = distanceToMarket, priceResponse = PriceResponse.NONE,
        flowResponse = FlowResponseHint.NOT_EVALUATED, strength = strength, status = status
    )

    @Test
    fun `selects the nearest eligible opposing-side zone ahead of price`() {
        val detector = OpportunityDetector() // default minZoneStrengthForOpportunity = 0.4
        val zones = listOf(
            zone(PriceLevelTracker.Side.ASK, ZoneStatus.ACTIVE, strength = 0.6, distanceToMarket = 5.0),
            zone(PriceLevelTracker.Side.ASK, ZoneStatus.ACTIVE, strength = 0.6, distanceToMarket = 2.0), // nearest
            zone(PriceLevelTracker.Side.ASK, ZoneStatus.ACTIVE, strength = 0.6, distanceToMarket = 8.0),
        )
        val edge = CompositionRoot.buildOpposingZoneEdge(zones, PriceLevelTracker.Side.ASK, detector)
        assertEquals(2.0, edge)
    }

    @Test
    fun `ignores zones on the wrong side (not opposing)`() {
        val detector = OpportunityDetector()
        val zones = listOf(
            zone(PriceLevelTracker.Side.BID, ZoneStatus.ACTIVE, strength = 0.9, distanceToMarket = 1.0), // wrong side for a BUY (opposing=ASK)
        )
        val edge = CompositionRoot.buildOpposingZoneEdge(zones, PriceLevelTracker.Side.ASK, detector)
        assertNull(edge)
    }

    @Test
    fun `excludes INVALIDATED and CANCELLED zones -- reused OpportunityDetector rule`() {
        val detector = OpportunityDetector()
        val zones = listOf(
            zone(PriceLevelTracker.Side.ASK, ZoneStatus.INVALIDATED, strength = 0.9, distanceToMarket = 1.0),
            zone(PriceLevelTracker.Side.ASK, ZoneStatus.CANCELLED, strength = 0.9, distanceToMarket = 1.5),
        )
        assertNull(CompositionRoot.buildOpposingZoneEdge(zones, PriceLevelTracker.Side.ASK, detector))
    }

    @Test
    fun `excludes zones below the reused minZoneStrengthForOpportunity threshold`() {
        val detector = OpportunityDetector(minZoneStrengthForOpportunity = 0.4)
        val zones = listOf(
            zone(PriceLevelTracker.Side.ASK, ZoneStatus.ACTIVE, strength = 0.39, distanceToMarket = 1.0), // just below
        )
        assertNull(CompositionRoot.buildOpposingZoneEdge(zones, PriceLevelTracker.Side.ASK, detector))
    }

    @Test
    fun `excludes zones not ahead of price (distanceToMarket less than or equal to zero)`() {
        val detector = OpportunityDetector()
        val zones = listOf(
            zone(PriceLevelTracker.Side.ASK, ZoneStatus.ACTIVE, strength = 0.9, distanceToMarket = 0.0),
            zone(PriceLevelTracker.Side.ASK, ZoneStatus.ACTIVE, strength = 0.9, distanceToMarket = -3.0), // market already passed it
        )
        assertNull(CompositionRoot.buildOpposingZoneEdge(zones, PriceLevelTracker.Side.ASK, detector))
    }

    @Test
    fun `no zones at all returns null, not a fabricated fallback distance`() {
        val detector = OpportunityDetector()
        assertNull(CompositionRoot.buildOpposingZoneEdge(emptyList(), PriceLevelTracker.Side.BID, detector))
    }

    @Test
    fun `SWEPT status is eligible -- same set OpportunityDetector already uses`() {
        val detector = OpportunityDetector()
        val zones = listOf(zone(PriceLevelTracker.Side.BID, ZoneStatus.SWEPT, strength = 0.5, distanceToMarket = 3.0))
        assertEquals(3.0, CompositionRoot.buildOpposingZoneEdge(zones, PriceLevelTracker.Side.BID, detector))
    }

    @Test
    fun `WEAKENING status is NOT eligible -- matches OpportunityDetector's existing set exactly`() {
        val detector = OpportunityDetector()
        val zones = listOf(zone(PriceLevelTracker.Side.BID, ZoneStatus.WEAKENING, strength = 0.9, distanceToMarket = 1.0))
        assertNull(CompositionRoot.buildOpposingZoneEdge(zones, PriceLevelTracker.Side.BID, detector))
    }
}
