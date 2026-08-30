package com.trading.composition

import com.trading.accountstate.model.AccountState
import com.trading.accountstate.model.TradeDirection
import com.trading.engine2.depth.PriceLevelTracker
import com.trading.engine2.zones.FlowResponseHint
import com.trading.engine2.zones.LiquidityZone
import com.trading.engine2.zones.PriceResponse
import com.trading.engine2.zones.ZoneStatus
import com.trading.engine3.entry.EntryConfluenceState
import com.trading.engine3.entry.EntryQualityScoreResult
import com.trading.engine3.exitintel.DegradationSeverity
import com.trading.engine3.exitintel.DegradationSignal
import com.trading.engine3.exitintel.ThesisHealthResult
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Tests for CompositionRoot's four resolved exit-condition pure functions
 * (severeThesisReversal, unacceptableRisk, executionOrAccountProblem,
 * zoneFailureWithStrongOpposingEvidence). NOT run by a Kotlin compiler in
 * this environment; written and reviewed against the exact production
 * signatures.
 */
class ExitConditionsTest {

    private fun zone(status: ZoneStatus, side: PriceLevelTracker.Side = PriceLevelTracker.Side.BID, lower: Double = 2400.0) = LiquidityZone(
        symbol = "XAUUSD", side = side, lowerPrice = lower, upperPrice = lower + 1.0,
        totalVolume = 10.0, peakVolume = 10.0, currentVolume = 10.0, ageNs = 0L, persistenceNs = 0L,
        depletionScore = 0.0, replenishmentScore = 0.0, distanceToMarket = 1.0,
        priceResponse = PriceResponse.NONE, flowResponse = FlowResponseHint.NOT_EVALUATED,
        strength = 0.6, status = status
    )

    private fun dummyConfluence() = EntryConfluenceState(
        symbol = "XAUUSD", direction = TradeDirection.BUY, items = emptyList(),
        confirmingCount = 0, conflictingCount = 0, missingCount = 0, invalidatingCount = 0,
        hasStrongConflict = false,
        qualityScore = EntryQualityScoreResult(
            score = 0.5, breakdown = emptyMap(), conflictPenaltyApplied = 1.0,
            minimumEvidenceMet = true, componentsUsed = emptyList()
        )
    )

    private fun thesisResult(signals: List<DegradationSignal>, severity: DegradationSeverity) = ThesisHealthResult(
        basketId = "b1", thesisHealth = 0.5, entryQualityAtOrigin = 0.7, healthDelta = -0.2,
        signals = signals, overallSeverity = severity, currentConfluence = dummyConfluence()
    )

    @Test
    fun `severeThesisReversal true only when the sudden_reversal signal is present`() {
        val withReversal = thesisResult(listOf(DegradationSignal("sudden_reversal", DegradationSeverity.SEVERE, "delta -0.3")), DegradationSeverity.SEVERE)
        val withoutReversal = thesisResult(listOf(DegradationSignal("gradual_decay", DegradationSeverity.MODERATE, "delta -0.1")), DegradationSeverity.MODERATE)
        assertTrue(CompositionRoot.computeSevereThesisReversal(withReversal))
        assertFalse(CompositionRoot.computeSevereThesisReversal(withoutReversal))
    }

    @Test
    fun `unacceptableRisk is a direct threshold comparison, no new formula`() {
        assertTrue(CompositionRoot.computeUnacceptableRisk(basketRiskPercent = 16.0, maxBasketRiskPercent = 15.0))
        assertTrue(CompositionRoot.computeUnacceptableRisk(basketRiskPercent = 15.0, maxBasketRiskPercent = 15.0)) // at the cap
        assertFalse(CompositionRoot.computeUnacceptableRisk(basketRiskPercent = 14.9, maxBasketRiskPercent = 15.0))
    }

    @Test
    fun `executionOrAccountProblem true on low margin, regardless of execution history`() {
        val lowMargin = AccountState(10_000.0, 10_000.0, 9000.0, marginLevelPercent = 100.0, asOfMs = 1L)
        assertTrue(CompositionRoot.computeExecutionOrAccountProblem(lowMargin, minMarginLevelPercent = 150.0, hasRecentExecutionFailure = false))
    }

    @Test
    fun `executionOrAccountProblem true on a recent execution failure alone, margin otherwise fine`() {
        val healthyMargin = AccountState(10_000.0, 10_000.0, 9000.0, marginLevelPercent = 500.0, asOfMs = 1L)
        assertTrue(CompositionRoot.computeExecutionOrAccountProblem(healthyMargin, minMarginLevelPercent = 150.0, hasRecentExecutionFailure = true))
    }

    @Test
    fun `executionOrAccountProblem false when both margin and execution history are fine`() {
        val healthy = AccountState(10_000.0, 10_000.0, 9000.0, marginLevelPercent = 500.0, asOfMs = 1L)
        assertFalse(CompositionRoot.computeExecutionOrAccountProblem(healthy, minMarginLevelPercent = 150.0, hasRecentExecutionFailure = false))
    }

    @Test
    fun `zoneFailureWithStrongOpposingEvidence requires BOTH an invalidated origin zone AND a real opposing edge`() {
        val invalidatedZone = zone(ZoneStatus.INVALIDATED)
        val activeZone = zone(ZoneStatus.ACTIVE)
        val originId = "XAUUSD:BID:2400.0"

        assertTrue(CompositionRoot.computeZoneFailureWithStrongOpposingEvidence(originId, listOf(invalidatedZone), opposingEdge = 3.0))
        assertFalse(CompositionRoot.computeZoneFailureWithStrongOpposingEvidence(originId, listOf(invalidatedZone), opposingEdge = null)) // zone failed but no opposing evidence
        assertFalse(CompositionRoot.computeZoneFailureWithStrongOpposingEvidence(originId, listOf(activeZone), opposingEdge = 3.0)) // opposing evidence exists but origin zone hasn't failed
    }

    @Test
    fun `zoneFailureWithStrongOpposingEvidence is conservative -- origin zone not found means false, not a guess`() {
        assertFalse(CompositionRoot.computeZoneFailureWithStrongOpposingEvidence(null, emptyList(), opposingEdge = 3.0))
        assertFalse(CompositionRoot.computeZoneFailureWithStrongOpposingEvidence("XAUUSD:BID:2400.0", emptyList(), opposingEdge = 3.0))
    }
}
