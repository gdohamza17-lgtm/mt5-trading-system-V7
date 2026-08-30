package com.trading.engine3.entry

import com.trading.accountstate.model.TradeDirection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Mirrors a representative subset of test_phase_e_*.py exactly — those
 * were ACTUALLY EXECUTED (Python port, same reason as every phase since A:
 * no Kotlin compiler in this sandbox) and 54 cases passed (12 confluence +
 * 26 veto/timing/campaign/feasibility + 16 false-positive), including
 * catching one real naming/semantic ambiguity in EvidenceSnapshot's sweep
 * field (fixed to `sweepImpliedDirection` with an explicit kdoc — see the
 * Phase E report). This file itself has not been run by a Kotlin compiler
 * yet.
 */
class EntryIntelligenceTest {

    @Test
    fun `real BUY example matches the worked prompt scenario and scores high with no conflict`() {
        val engine = EntryQualityScoreEngine()
        val evidence = EvidenceSnapshot(
            liquidityZoneConfirmed = true, wallReliability = 0.91,
            ofi = 0.81, queueImbalance = 0.74, depthAdjustedOfi = 0.66,
            sweepImpliedDirection = TradeDirection.BUY, sweepOutcome = "FAILED_UPSIDE_SELL_SWEEP",
            absorptionDirection = TradeDirection.BUY, absorptionConfidence = 0.7,
            replenishmentLevel = "HIGH", replenishmentDirection = TradeDirection.BUY,
            flowNetPressure = 0.83, micropriceBias = 0.71,
            priceResponseConfirmed = true, freshnessValid = true, regimeValid = true
        )
        val state = engine.evaluate("XAUUSD", TradeDirection.BUY, evidence)

        assertEquals(13, state.items.size)
        assertEquals(0, state.conflictingCount)
        assertFalse(state.hasStrongConflict)
        assertTrue(state.qualityScore.score > 0.8)
        assertTrue(state.qualityScore.minimumEvidenceMet)
    }

    @Test
    fun `strong single-source evidence alone never meets minimum evidence`() {
        val engine = EntryQualityScoreEngine()
        val state = engine.evaluate("XAUUSD", TradeDirection.BUY, EvidenceSnapshot(ofi = 0.9))
        assertFalse(state.qualityScore.minimumEvidenceMet)
    }

    @Test
    fun `hard veto fires on bad spread regardless of confluence quality`() {
        val engine = EntryQualityScoreEngine()
        val good = engine.evaluate("XAUUSD", TradeDirection.BUY, EvidenceSnapshot(
            ofi = 0.8, queueImbalance = 0.7, flowNetPressure = 0.7, micropriceBias = 0.6, liquidityZoneConfirmed = true
        ))
        val checker = HardVetoChecker()
        val result = checker.check(VetoInputs(
            marketDataFresh = true, depthStateValid = true, zoneValid = true,
            currentSpread = 10.0, maxAcceptableSpread = 2.0,
            availableLiquidity = 10.0, minimumRequiredLiquidity = 1.0,
            contractSpecsValid = true, riskGatePassed = true,
            confluence = good, opportunityExpired = false, executionFeasible = true
        ))
        assertTrue(result.vetoed)
        assertTrue(VetoReason.SEVERE_SPREAD_DETERIORATION in result.reasons)
    }

    @Test
    fun `zone invalidated before trigger cancels instead of executing late`() {
        val sm = EntryTimingStateMachine()
        sm.startSession("opp1", nowNs = 0L, expiresAtNs = 60_000_000_000L, maxTriggerAgeNs = 60_000_000_000L)
        val result = sm.evaluate("opp1", TriggerEvaluationInputs(
            nowNs = 1_000_000_000L, zoneStillValid = false, priceEnteredZone = true,
            ofiConfirms = true, micropriceConfirms = true, flowConfirms = true,
            sweepOrAbsorptionConfirms = true, wallReliabilityStillValid = true
        ))
        assertEquals(TriggerState.CANCELLED, result.state)
    }

    @Test
    fun `500 independent opportunities in one session are all accepted -- no daily cap anywhere`() {
        val tracker = CampaignTracker(sameCampaignPriceProximity = 0.5, sameCampaignTimeWindowNs = 1L)
        var allNew = true
        for (i in 0 until 500) {
            val a = tracker.assignCampaign("XAUUSD", TradeDirection.BUY, 2000.0 + i * 10.0, i * 100_000_000_000L)
            allNew = allNew && a.isNewCampaign
        }
        assertTrue(allNew)
    }
}
