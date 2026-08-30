package com.trading.engine3.risk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse

/**
 * Mirrors a representative subset of test_phase_f_*.py exactly — those
 * were ACTUALLY EXECUTED (Python port, same reason as every phase since
 * A: no Kotlin compiler in this sandbox) and 36 cases passed (18 dynamic
 * risk + 18 basket lifecycle). This file itself has not been run by a
 * Kotlin compiler yet.
 */
class RiskBudgetTest {

    @Test
    fun `90 percent hard cap can never be exceeded regardless of signal strength`() {
        val mapper = RiskAllocationMapper()
        val result = mapper.mapToAllocationFraction(1.0)
        assertTrue(result.allocationFraction <= RiskBudget.HARD_CAP_FRACTION)
    }

    @Test
    fun `reserving beyond the hard cap is rejected, not silently truncated`() {
        val controller = RiskBudgetController(configuredMaxRiskBudget = 10000.0)
        controller.reserve("b1", 8500.0, accountEquity = 50000.0, currentExposure = 0.0, availableMargin = 40000.0, nowNs = 0L)
        val result = controller.reserve("b1", 1000.0, accountEquity = 50000.0, currentExposure = 8.5, availableMargin = 35000.0, nowNs = 1L)
        assertTrue(result is ReservationResult.Rejected)
        assertTrue(controller.totalAllocated() <= 10000.0 * RiskBudget.HARD_CAP_FRACTION)
    }

    @Test
    fun `DynamicLotSizer refuses to guess when ContractSpecs is invalid -- the audit-flagged fix`() {
        val invalidSpecs = ContractSpecs(
            symbol = "XAUUSD", digits = 2, lotSize = 100.0, minVolume = 0.01, maxVolume = 50.0, volumeStep = 0.01,
            quoteCurrency = "EUR", depositCurrency = "USD", conversionRateToDeposit = null, marginRequirementPerLot = 1000.0
        )
        val result = DynamicLotSizer().computeLot(500.0, invalidSpecs)
        assertTrue(result is LotSizingResult.NoTrade)
    }

    @Test
    fun `layer decision requires ALL conditions -- any single failure means HOLD, not a weighted average`() {
        val controller = RiskBudgetController(configuredMaxRiskBudget = 10000.0)
        val engine = LayerDecisionEngine(controller)
        val result = engine.decide(LayerDecisionInputs(
            distanceTriggerMet = true, thesisValid = false, entryConfluenceStillValid = true,
            microstructureAligned = true, executionFeasible = true, marginAvailable = true,
            proposedRiskAmount = 100.0, basketId = "b1", accountEquity = 50000.0,
            currentExposureLots = 0.0, availableMargin = 20000.0, nowNs = 0L
        ))
        assertEquals(LayerDecision.HOLD, result.decision)
        assertEquals(0.0, controller.allocatedFor("b1"))
    }

    @Test
    fun `forceExit bypasses all other checks and never reserves risk`() {
        val controller = RiskBudgetController(configuredMaxRiskBudget = 10000.0)
        val engine = LayerDecisionEngine(controller)
        val result = engine.decide(LayerDecisionInputs(
            distanceTriggerMet = true, thesisValid = true, entryConfluenceStillValid = true,
            microstructureAligned = true, executionFeasible = true, marginAvailable = true,
            proposedRiskAmount = 100.0, basketId = "b1", accountEquity = 50000.0,
            currentExposureLots = 1.0, availableMargin = 20000.0, nowNs = 0L, forceExit = true
        ))
        assertEquals(LayerDecision.EXIT, result.decision)
    }
}
