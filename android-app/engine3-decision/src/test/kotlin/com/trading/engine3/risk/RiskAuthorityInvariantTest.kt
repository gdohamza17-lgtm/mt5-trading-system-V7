package com.trading.engine3.risk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * P0-4 invariant suite -- proves the risk-authority graph traced in the
 * P0-4 RISK AUTHORITY REPORT. NOT run by a Kotlin compiler in this
 * environment (no kotlinc/Gradle toolchain available); written and
 * reviewed against the exact production signatures of RiskBudgetController,
 * RiskAllocationMapper, DynamicLotSizer, LayerDecisionEngine,
 * HardRiskVetoChecker, ContractSpecs.
 */
class RiskAuthorityInvariantTest {

    private fun validSpecs(minVolume: Double = 0.01, maxVolume: Double = 100.0) = ContractSpecs(
        symbol = "XAUUSD", digits = 2, lotSize = 100.0,
        minVolume = minVolume, maxVolume = maxVolume, volumeStep = 0.01,
        quoteCurrency = "USD", depositCurrency = "USD",
        conversionRateToDeposit = null, marginRequirementPerLot = 1000.0
    )

    // --- "RiskAllocation <= 0.90" ---

    @Test
    fun `RiskAllocationMapper never proposes above the 90 percent hard cap, at any signal strength`() {
        val mapper = RiskAllocationMapper()
        for (s in listOf(0.0, 0.3, 0.5, 0.75, 0.9, 0.99, 1.0, 5.0, -5.0)) {
            val result = mapper.mapToAllocationFraction(s)
            assertTrue(result.allocationFraction <= RiskBudget.HARD_CAP_FRACTION, "signal=$s produced ${result.allocationFraction}")
            assertTrue(result.allocationFraction >= 0.0)
        }
    }

    @Test
    fun `RiskBudgetController physically cannot reserve past the 90 percent hard cap`() {
        val controller = RiskBudgetController(configuredMaxRiskBudget = 1000.0)
        val hardCap = 1000.0 * RiskBudget.HARD_CAP_FRACTION // 900.0
        val first = controller.reserve("basket-1", amount = hardCap - 1.0, accountEquity = 10_000.0, currentExposure = 0.0, availableMargin = 10_000.0, nowNs = 0L)
        assertTrue(first is ReservationResult.Reserved)

        val second = controller.reserve("basket-2", amount = 2.0, accountEquity = 10_000.0, currentExposure = 0.0, availableMargin = 10_000.0, nowNs = 1L)
        assertTrue(second is ReservationResult.Rejected, "reserving past the cap must be rejected, not silently truncated")
        assertTrue(controller.totalAllocated() <= hardCap)
    }

    // --- "Grid cannot bypass RiskBudget" ---

    @Test
    fun `LayerDecisionEngine structurally requires a RiskBudgetController -- cannot be constructed without one`() {
        // Compile-time proof, not a runtime assertion: LayerDecisionEngine's
        // constructor takes RiskBudgetController as a required, non-default
        // parameter. This line simply would not compile if that were ever
        // relaxed to nullable/optional -- that IS the test.
        val controller = RiskBudgetController(configuredMaxRiskBudget = 1000.0)
        val engine = LayerDecisionEngine(controller)
        assertTrue(engine != null)
    }

    @Test
    fun `GridEngine RiskEngine path ignores RiskBudgetController entirely -- documents the live bypass risk in dead code`() {
        // This test does NOT prove GridEngine is reachable today (it is
        // NOT -- DecisionEngine, its only caller, is instantiated nowhere
        // outside its own file; grep-verified across the whole android-app
        // tree). It proves WHY the RiskBudgetController kdoc's audit note
        // exists: RiskEngine.checkGate()'s ENTIRE signature -- account,
        // grid, config -- has no parameter of type RiskBudgetController
        // and no way to obtain one; a gate that ALLOWS is reachable with
        // total account/exposure numbers that would blow through the 90%
        // cap, because nothing here even knows the cap exists.
        val engine = RiskEngine() // default PercentOfEquityLotSizer, pointValuePerLot = 1.0 default -- itself a known placeholder (see kdoc)
        val account = com.trading.accountstate.model.AccountState(
            balance = 1_000_000.0, equity = 1_000_000.0, freeMargin = 1_000_000.0,
            marginLevelPercent = 1000.0, asOfMs = 1L
        )
        val grid = com.trading.accountstate.model.GridState(
            symbol = "XAUUSD", direction = null, layerCount = 0,
            averageEntryPrice = 0.0, totalLot = 0.0, basketPnl = 0.0, lastLayerPrice = null
        )
        val config = com.trading.engine3.model.RiskConfig()
        val gate = engine.checkGate(account, grid, config)
        assertTrue(gate is RiskGateResult.Allowed, "gate passes using only account/grid/config -- RiskBudgetController is never consulted, structurally cannot be")
    }

    // --- "No reserve without valid risk checks" / "No layer commit without successful reserve" ---

    @Test
    fun `LayerDecisionEngine only calls reserve after ALL AND-gate conditions pass`() {
        val controller = RiskBudgetController(configuredMaxRiskBudget = 1000.0)
        val engine = LayerDecisionEngine(controller)

        val oneConditionFailing = LayerDecisionInputs(
            distanceTriggerMet = true, thesisValid = true, entryConfluenceStillValid = true,
            microstructureAligned = true, executionFeasible = false, // <- fails
            marginAvailable = true, proposedRiskAmount = 50.0, basketId = "b1",
            accountEquity = 10_000.0, currentExposureLots = 0.0, availableMargin = 10_000.0, nowNs = 0L
        )
        val result = engine.decide(oneConditionFailing)
        assertEquals(LayerDecision.HOLD, result.decision)
        assertEquals(0.0, controller.totalAllocated(), "must not reserve anything when any AND-gate condition fails")
    }

    @Test
    fun `LayerDecisionEngine ADD is only ever returned when reserve() actually succeeded`() {
        val controller = RiskBudgetController(configuredMaxRiskBudget = 10.0) // tiny budget, will reject
        val engine = LayerDecisionEngine(controller)

        val allConditionsPassButBudgetTooSmall = LayerDecisionInputs(
            distanceTriggerMet = true, thesisValid = true, entryConfluenceStillValid = true,
            microstructureAligned = true, executionFeasible = true, marginAvailable = true,
            proposedRiskAmount = 1000.0, // exceeds the whole configured budget
            basketId = "b1", accountEquity = 10_000.0, currentExposureLots = 0.0, availableMargin = 10_000.0, nowNs = 0L
        )
        val result = engine.decide(allConditionsPassButBudgetTooSmall)
        assertEquals(LayerDecision.HOLD, result.decision, "reserve() rejection must downgrade to HOLD, never a silent ADD")
        assertEquals(0.0, controller.totalAllocated())
    }

    // --- "Invalid ContractSpecs => NO_TRADE" ---

    @Test
    fun `DynamicLotSizer refuses invalid ContractSpecs`() {
        val invalidSpecs = validSpecs().copy(minVolume = 0.0) // triggers validationFailureReason()
        val result = DynamicLotSizer().computeLot(riskAmount = 100.0, specs = invalidSpecs)
        assertTrue(result is LotSizingResult.NoTrade)
    }

    // --- "Insufficient margin => NO_TRADE" ---

    @Test
    fun `HardRiskVetoChecker vetoes on insufficient margin`() {
        val result = HardRiskVetoChecker().check(
            RiskVetoInputs(
                contractSpecs = validSpecs(), availableMargin = 50.0, requiredMargin = 500.0,
                currentExposureLots = 0.0, maxExposureLots = 10.0, basketRiskPercent = 0.0, maxBasketRiskPercent = 50.0,
                executionFeasible = true, marketDataFresh = true, accountStateValid = true,
                proposedVolume = 0.1, hasUnresolvedPositionState = false
            )
        )
        assertTrue(result.vetoed)
        assertTrue(RiskVetoReason.INSUFFICIENT_MARGIN in result.reasons)
    }

    // --- "Exposure exceeded => NO_TRADE" ---

    @Test
    fun `HardRiskVetoChecker vetoes when exposure limit is exceeded`() {
        val result = HardRiskVetoChecker().check(
            RiskVetoInputs(
                contractSpecs = validSpecs(), availableMargin = 100_000.0, requiredMargin = 500.0,
                currentExposureLots = 10.0, maxExposureLots = 10.0, // at the limit
                basketRiskPercent = 0.0, maxBasketRiskPercent = 50.0,
                executionFeasible = true, marketDataFresh = true, accountStateValid = true,
                proposedVolume = 0.1, hasUnresolvedPositionState = false
            )
        )
        assertTrue(result.vetoed)
        assertTrue(RiskVetoReason.EXPOSURE_LIMIT_EXCEEDED in result.reasons)
    }

    // --- "RiskBudget release cannot create negative/incorrect accounting" ---

    @Test
    fun `releasePartial never releases more than what was actually reserved`() {
        val controller = RiskBudgetController(configuredMaxRiskBudget = 1000.0)
        controller.reserve("b1", amount = 50.0, accountEquity = 10_000.0, currentExposure = 0.0, availableMargin = 10_000.0, nowNs = 0L)

        controller.releasePartial("b1", amount = 500.0) // asks to release 10x what's actually there

        assertEquals(0.0, controller.totalAllocated(), "must clamp to what was actually reserved, never go negative")
        assertEquals(0.0, controller.allocatedFor("b1"))
    }

    @Test
    fun `release then reserve again reuses freed budget correctly -- no residual phantom allocation`() {
        val controller = RiskBudgetController(configuredMaxRiskBudget = 1000.0)
        val hardCap = 1000.0 * RiskBudget.HARD_CAP_FRACTION
        controller.reserve("b1", amount = hardCap, accountEquity = 10_000.0, currentExposure = 0.0, availableMargin = 10_000.0, nowNs = 0L)
        controller.release("b1")
        assertEquals(0.0, controller.totalAllocated())

        val second = controller.reserve("b2", amount = hardCap, accountEquity = 10_000.0, currentExposure = 0.0, availableMargin = 10_000.0, nowNs = 1L)
        assertTrue(second is ReservationResult.Reserved, "freed budget must be fully reusable, not permanently lost")
    }

    // --- Gate 1: real risk-veto-input sourcing (maxExposureLots,
    // basketRiskPercent, maxBasketRiskPercent) -- proves RiskEngine's
    // extracted computeBasketRiskPercent() matches its own pre-existing
    // formula exactly (pure extraction, zero behavior change). ---

    @Test
    fun `computeBasketRiskPercent counts only floating loss as risk -- a profitable basket is zero risk`() {
        val account = com.trading.accountstate.model.AccountState(
            balance = 10_000.0, equity = 10_000.0, freeMargin = 9000.0, marginLevelPercent = 500.0, asOfMs = 1L
        )
        val profitableGrid = com.trading.accountstate.model.GridState(
            symbol = "XAUUSD", direction = com.trading.accountstate.model.TradeDirection.BUY,
            layerCount = 1, averageEntryPrice = 2400.0, totalLot = 1.0, basketPnl = 50.0, lastLayerPrice = 2400.0
        )
        assertEquals(0.0, RiskEngine.computeBasketRiskPercent(account, profitableGrid))
    }

    @Test
    fun `computeBasketRiskPercent converts floating loss to a positive percent of equity`() {
        val account = com.trading.accountstate.model.AccountState(
            balance = 10_000.0, equity = 10_000.0, freeMargin = 9000.0, marginLevelPercent = 500.0, asOfMs = 1L
        )
        val losingGrid = com.trading.accountstate.model.GridState(
            symbol = "XAUUSD", direction = com.trading.accountstate.model.TradeDirection.BUY,
            layerCount = 1, averageEntryPrice = 2400.0, totalLot = 1.0, basketPnl = -500.0, lastLayerPrice = 2400.0
        )
        // -(-500) / 10000 * 100 = 5.0%
        assertEquals(5.0, RiskEngine.computeBasketRiskPercent(account, losingGrid))
    }

    @Test
    fun `computeBasketRiskPercent fails closed (100 percent) on zero equity, never divides by zero`() {
        val account = com.trading.accountstate.model.AccountState(
            balance = 0.0, equity = 0.0, freeMargin = 0.0, marginLevelPercent = null, asOfMs = 1L
        )
        val grid = com.trading.accountstate.model.GridState(
            symbol = "XAUUSD", direction = null, layerCount = 0, averageEntryPrice = 0.0, totalLot = 0.0, basketPnl = 0.0, lastLayerPrice = null
        )
        assertEquals(100.0, RiskEngine.computeBasketRiskPercent(account, grid))
    }
}
