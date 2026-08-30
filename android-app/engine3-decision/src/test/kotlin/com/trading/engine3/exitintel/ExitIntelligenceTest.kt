package com.trading.engine3.exitintel

import com.trading.accountstate.model.TradeDirection
import com.trading.engine3.entry.EntryQualityScoreEngine
import com.trading.engine3.entry.EvidenceSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Mirrors a representative subset of test_phase_g_*.py exactly — those
 * were ACTUALLY EXECUTED (Python port, same reason as every phase since
 * A: no Kotlin compiler in this sandbox) and 20 cases passed (18 required
 * scenarios + 2 noise-recovery cases), plus a documented behavioral
 * nuance (not a bug): a LiquidityZone flip always carries magnitude=1.0,
 * which alone crosses the strong-conflict threshold and escalates
 * straight to SEVERE — see the Phase G report. This file itself has not
 * been run by a Kotlin compiler yet.
 */
class ExitIntelligenceTest {

    private val confluenceEngine = EntryQualityScoreEngine()
    private val thesisEngine = ThesisHealthEngine()
    private val exitConfluenceEngine = ExitConfluenceEngine()

    private fun healthyEvidence() = EvidenceSnapshot(
        liquidityZoneConfirmed = true, wallReliability = 0.9, ofi = 0.8, queueImbalance = 0.7,
        depthAdjustedOfi = 0.6, flowNetPressure = 0.8, micropriceBias = 0.7,
        priceResponseConfirmed = true, freshnessValid = true, regimeValid = true
    )

    @Test
    fun `hard invalidation triggers FULL_CLOSE immediately even with a healthy thesis`() {
        val origin = confluenceEngine.evaluate("XAUUSD", TradeDirection.BUY, healthyEvidence())
        val current = confluenceEngine.evaluate("XAUUSD", TradeDirection.BUY, healthyEvidence())
        val thesis = thesisEngine.evaluate("b1", origin.qualityScore.score, current)
        val exitc = exitConfluenceEngine.evaluate(ExitConfluenceInputs(thesis, 0.5, 2.0, false, false))

        val hard = HardExitConditions(true, false, false, false, false, false)
        val ctx = BasketExitContext(2400.0, 1.0, 100.0, 3.0, 5000.0, 1, true)
        val engine = ExitDecisionEngine()
        val result = engine.decide("b1", hard, exitc, thesis, ctx)

        assertEquals(ExitDecision.FULL_CLOSE, result.decision)
        assertTrue(result.hardTriggered)
    }

    @Test
    fun `single adverse tick never triggers exit -- noise resistance`() {
        val origin = confluenceEngine.evaluate("XAUUSD", TradeDirection.BUY, healthyEvidence())
        val noisyEvidence = healthyEvidence().copy(micropriceBias = -0.05)
        val current = confluenceEngine.evaluate("XAUUSD", TradeDirection.BUY, noisyEvidence)
        val thesis = thesisEngine.evaluate("b2", origin.qualityScore.score, current)
        val exitc = exitConfluenceEngine.evaluate(ExitConfluenceInputs(thesis, 0.5, 2.0, false, false))
        val hard = HardExitConditions(false, false, false, false, false, false)
        val ctx = BasketExitContext(2400.0, 1.0, 100.0, 3.0, 5000.0, 1, true)
        val engine = ExitDecisionEngine()

        val result = engine.decide("b2", hard, exitc, thesis, ctx)
        assertEquals(ExitDecision.HOLD, result.decision)
    }

    @Test
    fun `sustained severe degradation over the configured streak triggers FULL_CLOSE`() {
        val origin = confluenceEngine.evaluate("XAUUSD", TradeDirection.BUY, healthyEvidence())
        val severeEvidence = EvidenceSnapshot(
            liquidityZoneConfirmed = false, wallReliability = 0.9,
            ofi = -0.9, queueImbalance = -0.8, depthAdjustedOfi = -0.7, flowNetPressure = -0.9, micropriceBias = -0.6,
            priceResponseConfirmed = false, freshnessValid = true, regimeValid = true
        )
        val current = confluenceEngine.evaluate("XAUUSD", TradeDirection.BUY, severeEvidence)
        val thesis = thesisEngine.evaluate("b3", origin.qualityScore.score, current)
        val exitc = exitConfluenceEngine.evaluate(ExitConfluenceInputs(thesis, 0.5, 2.0, false, false))
        val hard = HardExitConditions(false, false, false, false, false, false)
        val ctx = BasketExitContext(2400.0, 1.0, -200.0, 3.0, 5000.0, 1, true)
        val engine = ExitDecisionEngine(severeStreakForFullClose = 2)

        engine.decide("b3", hard, exitc, thesis, ctx)
        val result = engine.decide("b3", hard, exitc, thesis, ctx)
        assertEquals(ExitDecision.FULL_CLOSE, result.decision)
    }
}
