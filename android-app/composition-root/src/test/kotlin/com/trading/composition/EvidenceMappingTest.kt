package com.trading.composition

import com.trading.engine2.depth.PriceLevelTracker
import com.trading.engine2.flow.FlowState
import com.trading.engine2.flow.TickDirection
import com.trading.engine2.microstructure.DepthAdjustedOfi
import com.trading.engine2.microstructure.MicrostructureFusionState
import com.trading.engine2.microstructure.OfiState
import com.trading.engine2.microstructure.QueueImbalanceState
import com.trading.engine2.microstructure.ReplenishmentLevel
import com.trading.engine2.microstructure.SweepSummary
import com.trading.engine2.zones.AbsorptionEvent
import com.trading.engine2.zones.FlowResponseHint
import com.trading.engine2.zones.LiquidityZone
import com.trading.engine2.zones.PriceResponse
import com.trading.engine2.zones.WallAssessment
import com.trading.engine2.zones.WallType
import com.trading.engine2.zones.ZoneStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * P0-3 regression: CompositionRoot.buildMechanicalEvidenceSnapshot() must
 * map ONLY the fields with a proven, documented, mechanical source, and
 * leave every other EvidenceSnapshot field null -- never a fabricated
 * default, never an inferred bullish/bearish direction, never an invented
 * bucket. See the P0-3 blocker matrix (chat history) for the source of
 * each assertion below.
 *
 * NOT RUN by a Kotlin compiler in this environment (no kotlinc/Gradle
 * toolchain available). Written and reviewed against the exact production
 * signatures of LiquidityZone/OfiState/QueueImbalanceState/DepthAdjustedOfi/
 * FlowState/MicrostructureFusionState/EvidenceSnapshot.
 */
class EvidenceMappingTest {

    private fun baseZone(
        wall: WallAssessment? = null,
        absorptionEvidence: AbsorptionEvent? = null
    ): LiquidityZone = LiquidityZone(
        symbol = "XAUUSD",
        side = PriceLevelTracker.Side.BID,
        lowerPrice = 2400.0,
        upperPrice = 2400.5,
        totalVolume = 10.0,
        peakVolume = 10.0,
        currentVolume = 10.0,
        ageNs = 0L,
        persistenceNs = 0L,
        depletionScore = 0.0,
        replenishmentScore = 0.0,
        distanceToMarket = 1.0,
        priceResponse = PriceResponse.NONE,
        flowResponse = FlowResponseHint.NOT_EVALUATED,
        strength = 0.5,
        status = ZoneStatus.ACTIVE,
        wall = wall,
        absorptionEvidence = absorptionEvidence
    )

    @Test
    fun `mechanical fields are mapped from their real, documented sources`() {
        val zone = baseZone(
            wall = WallAssessment(type = WallType.PERSISTENT, reliabilityScore = 0.83, cancellationLikeBehavior = false, unreliabilityHint = 0.1),
            absorptionEvidence = AbsorptionEvent(
                symbol = "XAUUSD", side = PriceLevelTracker.Side.BID,
                observedVolumeChange = 5.0, priceDisplacement = 0.01, durationNs = 1_000_000_000L,
                displacementPerVolume = 0.002, confidence = 0.62, zoneId = "XAUUSD:BID:0"
            )
        )
        val ofi = OfiState(symbol = "XAUUSD", ofi = 0.4, rawSum = 100.0)
        val qi = QueueImbalanceState(symbol = "XAUUSD", queueImbalance = -0.2, bidVolume = 8.0, askVolume = 12.0)
        val dao = DepthAdjustedOfi(value = 0.15, ratio = 0.2, ofiRawSum = 100.0, availableDepth = 500.0, lowConfidenceDueToThinDepth = false)
        val flow = FlowState(
            symbol = "XAUUSD", direction = TickDirection.UP, netPressure = 0.3,
            consecutiveUpTicks = 3, consecutiveDownTicks = 0, burstDetected = false, sampleCount = 10,
            persistenceScore = 0.5, reversalDetected = false
        )
        val fusion = MicrostructureFusionState(
            symbol = "XAUUSD", nowNs = 0L,
            domImbalance = 0.1, queueImbalance = -0.2,
            ofi = 0.4, depthAdjustedOfi = 0.15,
            flowNetPressure = 0.3, flowPersistence = 0.5, flowReversalDetected = false,
            micropriceBias = 0.27, micropriceVelocity = 0.0,
            zoneStrength = 0.5, wallReliability = 0.83,
            sweep = SweepSummary.CONFIRMED, absorptionConfidence = 0.62,
            replenishment = ReplenishmentLevel.MODERATE,
            provisionalFusion = null
        )

        val evidence = CompositionRoot.buildMechanicalEvidenceSnapshot(zone, fusion, ofi, qi, dao, flow, freshnessValid = true)

        assertEquals(true, evidence.liquidityZoneConfirmed)
        assertEquals(0.83, evidence.wallReliability)
        assertEquals(0.4, evidence.ofi)
        assertEquals(-0.2, evidence.queueImbalance)
        assertEquals(0.15, evidence.depthAdjustedOfi)
        assertEquals(0.3, evidence.flowNetPressure)
        assertEquals(0.27, evidence.micropriceBias)
        assertEquals(0.62, evidence.absorptionConfidence)
        assertEquals("CONFIRMED", evidence.sweepOutcome)
        assertEquals("MODERATE", evidence.replenishmentLevel)
        assertEquals(true, evidence.freshnessValid)
    }

    @Test
    fun `undocumented fields are always null -- never fabricated`() {
        val zone = baseZone()
        val evidence = CompositionRoot.buildMechanicalEvidenceSnapshot(
            zone, fusion = null, ofi = null, queueImbalance = null, depthAdjustedOfi = null, flow = null, freshnessValid = null
        )

        // Category C: no documented derivation exists anywhere in this
        // codebase for any of these -- must always be null, regardless of
        // input, never a guessed direction or bucket.
        assertNull(evidence.sweepImpliedDirection)
        assertNull(evidence.absorptionDirection)
        assertNull(evidence.replenishmentDirection)
        assertNull(evidence.priceResponseConfirmed)
        assertNull(evidence.regimeValid)
    }

    @Test
    fun `no ticks processed yet -- microstructure fields are missing, not zero-filled or guessed`() {
        val zone = baseZone(wall = WallAssessment(type = WallType.TEMPORARY, reliabilityScore = 0.4))
        // fusion=null simulates "no QuoteTick seen yet for this symbol" --
        // exactly what CompositionRoot passes when any of the five cached
        // per-tick states is still null.
        val evidence = CompositionRoot.buildMechanicalEvidenceSnapshot(
            zone, fusion = null, ofi = null, queueImbalance = null, depthAdjustedOfi = null, flow = null, freshnessValid = true
        )

        assertNull(evidence.ofi)
        assertNull(evidence.queueImbalance)
        assertNull(evidence.depthAdjustedOfi)
        assertNull(evidence.flowNetPressure)
        assertNull(evidence.micropriceBias)
        assertNull(evidence.sweepOutcome)
        assertNull(evidence.replenishmentLevel)
        // liquidityZoneConfirmed/wallReliability don't depend on ticks at all -- still populated
        assertEquals(true, evidence.liquidityZoneConfirmed)
        assertEquals(0.4, evidence.wallReliability)
    }

    @Test
    fun `SweepSummary NONE and ReplenishmentLevel NONE map to null, not the literal string NONE`() {
        // "no evidence" must read as missing evidence (null), not as a
        // false-but-present classification string that a naive downstream
        // reader might treat as meaningful.
        val zone = baseZone()
        val fusion = MicrostructureFusionState(
            symbol = "XAUUSD", nowNs = 0L,
            domImbalance = 0.0, queueImbalance = 0.0, ofi = 0.0, depthAdjustedOfi = 0.0,
            flowNetPressure = 0.0, flowPersistence = 0.0, flowReversalDetected = false,
            micropriceBias = 0.0, micropriceVelocity = 0.0,
            zoneStrength = null, wallReliability = null,
            sweep = SweepSummary.NONE, absorptionConfidence = null,
            replenishment = ReplenishmentLevel.NONE,
            provisionalFusion = null
        )
        val ofi = OfiState(symbol = "XAUUSD", ofi = 0.0, rawSum = 0.0)
        val qi = QueueImbalanceState(symbol = "XAUUSD", queueImbalance = 0.0, bidVolume = 0.0, askVolume = 0.0)
        val dao = DepthAdjustedOfi(value = 0.0, ratio = 0.0, ofiRawSum = 0.0, availableDepth = 0.0, lowConfidenceDueToThinDepth = true)
        val flow = FlowState(
            symbol = "XAUUSD", direction = TickDirection.FLAT, netPressure = 0.0,
            consecutiveUpTicks = 0, consecutiveDownTicks = 0, burstDetected = false, sampleCount = 0
        )

        val evidence = CompositionRoot.buildMechanicalEvidenceSnapshot(zone, fusion, ofi, qi, dao, flow, freshnessValid = true)

        assertNull(evidence.sweepOutcome)
        assertNull(evidence.replenishmentLevel)
    }
}
