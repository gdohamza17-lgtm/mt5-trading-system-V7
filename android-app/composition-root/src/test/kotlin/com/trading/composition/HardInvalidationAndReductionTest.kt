package com.trading.composition

import com.trading.engine2.flow.FlowState
import com.trading.engine2.flow.TickDirection
import com.trading.engine2.zones.ZoneStatus
import com.trading.engine3.exitintel.DegradationSeverity
import com.trading.engine3.risk.RiskAllocationMapper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tests for this round's approved Exit specification: hardInvalidation
 * (two paths), Exit Execution Health (spread never a veto), and REDUCE
 * quantity (dynamic target-exposure composition). NOT run by a Kotlin
 * compiler in this environment; written and reviewed against the exact
 * production signatures.
 */
class HardInvalidationAndReductionTest {

    private fun reversingFlow(reversal: Boolean) = FlowState(
        "XAUUSD", TickDirection.DOWN, netPressure = -0.5, consecutiveUpTicks = 0,
        consecutiveDownTicks = 3, burstDetected = false, sampleCount = 10, reversalDetected = reversal
    )

    // --- flowReversalConfirmed ---

    @Test
    fun `flowReversalConfirmed reuses FlowState reversalDetected verbatim`() {
        assertTrue(CompositionRoot.computeFlowReversalConfirmed(reversingFlow(true)))
        assertFalse(CompositionRoot.computeFlowReversalConfirmed(reversingFlow(false)))
        assertFalse(CompositionRoot.computeFlowReversalConfirmed(null))
    }

    // --- hardInvalidation: Path A ---

    @Test
    fun `Path A fires -- origin failed, opposing zone exists, reversal confirmed`() {
        assertTrue(CompositionRoot.computeHardInvalidation(
            originZoneStatus = ZoneStatus.INVALIDATED, opposingEdge = 3.0,
            flowReversalConfirmed = true, thesisSeverity = DegradationSeverity.MILD, severeThesisReversal = false
        ))
    }

    @Test
    fun `Path A fires -- origin failed, opposing zone exists, severity SEVERE (no reversal needed)`() {
        assertTrue(CompositionRoot.computeHardInvalidation(
            originZoneStatus = ZoneStatus.CANCELLED, opposingEdge = 2.0,
            flowReversalConfirmed = false, thesisSeverity = DegradationSeverity.SEVERE, severeThesisReversal = false
        ))
    }

    @Test
    fun `Path A does NOT fire -- origin failed and opposing zone exists, but neither reversal nor severe`() {
        assertFalse(CompositionRoot.computeHardInvalidation(
            originZoneStatus = ZoneStatus.INVALIDATED, opposingEdge = 3.0,
            flowReversalConfirmed = false, thesisSeverity = DegradationSeverity.MODERATE, severeThesisReversal = false
        ))
    }

    @Test
    fun `Path A does NOT fire -- origin failed but no qualifying opposing zone`() {
        assertFalse(CompositionRoot.computeHardInvalidation(
            originZoneStatus = ZoneStatus.INVALIDATED, opposingEdge = null,
            flowReversalConfirmed = true, thesisSeverity = DegradationSeverity.SEVERE, severeThesisReversal = false
        ))
    }

    // --- hardInvalidation: Path B ---

    @Test
    fun `Path B fires -- severe thesis reversal AND flow reversal confirmed`() {
        assertTrue(CompositionRoot.computeHardInvalidation(
            originZoneStatus = ZoneStatus.ACTIVE, opposingEdge = null,
            flowReversalConfirmed = true, thesisSeverity = DegradationSeverity.SEVERE, severeThesisReversal = true
        ))
    }

    @Test
    fun `single OFI-style reversal alone does NOT hard-close -- neither path is a single-signal trigger`() {
        // "single weak microstructure event" proxy: flow reversal alone,
        // nothing else agreeing -- must not fire either path.
        assertFalse(CompositionRoot.computeHardInvalidation(
            originZoneStatus = ZoneStatus.ACTIVE, opposingEdge = null,
            flowReversalConfirmed = true, thesisSeverity = DegradationSeverity.MILD, severeThesisReversal = false
        ))
    }

    @Test
    fun `no signals at all -- false`() {
        assertFalse(CompositionRoot.computeHardInvalidation(
            originZoneStatus = ZoneStatus.ACTIVE, opposingEdge = null,
            flowReversalConfirmed = false, thesisSeverity = DegradationSeverity.NONE, severeThesisReversal = false
        ))
    }

    // --- Exit Execution Health: spread is never a parameter, never a veto ---

    @Test
    fun `execution health has no spread parameter at all -- structurally cannot veto on spread`() {
        // healthy in every real dimension
        assertTrue(CompositionRoot.computeExitExecutionHealthy(
            bridgeConnected = true, hasUnresolvedCommand = false, hasRecentExecutionFailure = false,
            availableLiquidity = 10.0, requiredLiquidity = 1.0, accountStateValid = true
        ))
        // the function signature itself has no spread input -- a "high
        // spread" scenario is represented by simply NOT passing one, and
        // the result above already proves it can't block anything
    }

    @Test
    fun `execution health false when bridge disconnected -- this is the raw ordinary-health reading, not the dispatch gate`() {
        // computeExitExecutionHealthy() itself has no concept of hard
        // invalidation -- it only reports whether ORDINARY conditions are
        // healthy. Whether that's allowed to block dispatch is a separate
        // question, answered by computeShouldAttemptDispatch() below (P0-1).
        assertFalse(CompositionRoot.computeExitExecutionHealthy(
            bridgeConnected = false, hasUnresolvedCommand = false, hasRecentExecutionFailure = false,
            availableLiquidity = 10.0, requiredLiquidity = 1.0, accountStateValid = true
        ))
    }

    @Test
    fun `execution health false on unresolved command or recent failure`() {
        assertFalse(CompositionRoot.computeExitExecutionHealthy(true, hasUnresolvedCommand = true, hasRecentExecutionFailure = false, availableLiquidity = 10.0, requiredLiquidity = 1.0, accountStateValid = true))
        assertFalse(CompositionRoot.computeExitExecutionHealthy(true, hasUnresolvedCommand = false, hasRecentExecutionFailure = true, availableLiquidity = 10.0, requiredLiquidity = 1.0, accountStateValid = true))
    }

    // --- P0-1: dispatch gate must never suppress a hardTriggered emergency close ---
    //
    // Required adversarial scenarios (forensic finding P0-1):
    //   1. hard invalidation + high spread -> close attempt occurs
    //   2. hard invalidation + temporary liquidity-health failure -> emergency path is attempted/recorded
    //   3. disconnected bridge -> emergency-close intent becomes unresolved/reconcilable, not silently discarded
    //
    // evaluateExit() itself is a private suspend method wired to live
    // collaborators (accountStateLayer, mt5BridgeClient, campaignTracker,
    // ...) with no test harness in this module (consistent with every
    // other file here: decision predicates are extracted to the companion
    // object and tested directly, not the wiring). computeShouldAttemptDispatch
    // is exactly that gate, extracted for this reason -- these tests
    // exercise the actual gate expression used at the `if (!computeShouldAttemptDispatch(...)) return`
    // call site in evaluateExit(), not a reimplementation of it.

    @Test
    fun `P0-1 -- hard invalidation always attempts dispatch even with every ordinary health check failing (spread is not even a parameter)`() {
        // "high spread" has no representation here at all -- same
        // structural guarantee as computeExitExecutionHealthy above --
        // so this scenario is covered by construction. What matters is
        // every OTHER ordinary check failing simultaneously still doesn't
        // block a hardTriggered close.
        val allOrdinaryChecksFailing = CompositionRoot.computeExitExecutionHealthy(
            bridgeConnected = false, hasUnresolvedCommand = true, hasRecentExecutionFailure = true,
            availableLiquidity = 0.0, requiredLiquidity = 10.0, accountStateValid = false
        )
        assertFalse(allOrdinaryChecksFailing) // sanity: ordinary health genuinely reads unhealthy
        assertTrue(CompositionRoot.computeShouldAttemptDispatch(executionHealthy = allOrdinaryChecksFailing, hardTriggered = true))
    }

    @Test
    fun `P0-1 -- hard invalidation attempts dispatch through a temporary liquidity-health failure specifically`() {
        val liquidityStarved = CompositionRoot.computeExitExecutionHealthy(
            bridgeConnected = true, hasUnresolvedCommand = false, hasRecentExecutionFailure = false,
            availableLiquidity = 0.05, requiredLiquidity = 5.0, accountStateValid = true
        )
        assertFalse(liquidityStarved) // sanity: liquidity genuinely insufficient
        assertTrue(CompositionRoot.computeShouldAttemptDispatch(executionHealthy = liquidityStarved, hardTriggered = true))
    }

    @Test
    fun `P0-1 -- disconnected bridge does not suppress a hardTriggered attempt at the gate (the intent still reaches sendCommand, which records it unresolved rather than throwing it away)`() {
        val bridgeDown = CompositionRoot.computeExitExecutionHealthy(
            bridgeConnected = false, hasUnresolvedCommand = false, hasRecentExecutionFailure = false,
            availableLiquidity = 10.0, requiredLiquidity = 1.0, accountStateValid = true
        )
        assertFalse(bridgeDown) // sanity: bridge genuinely down
        assertTrue(CompositionRoot.computeShouldAttemptDispatch(executionHealthy = bridgeDown, hardTriggered = true))
        // Downstream (evaluateExit's FULL_CLOSE branch, unchanged by this
        // fix): onExecutionCommand + pendingCommandBaskets.add(basketId)
        // run BEFORE sendCommand() is attempted; sendCommand() throws
        // IllegalStateException while disconnected (Mt5BridgeClient's own
        // Safety Layer check); that's caught and treated as a null result;
        // classifyExecutionOutcome(null) == KEEP_UNRESOLVED, so basketId
        // stays in pendingCommandBaskets -- recorded, reconcilable via
        // reportCommandResolution() / the P1-5 reconnect loop -- instead
        // of the old behavior, where evaluateExit returned before any of
        // that ran and the emergency intent was never recorded at all.
        assertEquals(ExecutionOutcomeAction.KEEP_UNRESOLVED, CompositionRoot.classifyExecutionOutcome(null))
    }

    @Test
    fun `P0-1 -- non-hardTriggered decisions (REDUCE, soft streak-based FULL_CLOSE) still respect the ordinary health gate, unchanged`() {
        val unhealthy = CompositionRoot.computeExitExecutionHealthy(
            bridgeConnected = false, hasUnresolvedCommand = false, hasRecentExecutionFailure = false,
            availableLiquidity = 10.0, requiredLiquidity = 1.0, accountStateValid = true
        )
        assertFalse(unhealthy)
        assertFalse(CompositionRoot.computeShouldAttemptDispatch(executionHealthy = unhealthy, hardTriggered = false))

        val healthy = CompositionRoot.computeExitExecutionHealthy(
            bridgeConnected = true, hasUnresolvedCommand = false, hasRecentExecutionFailure = false,
            availableLiquidity = 10.0, requiredLiquidity = 1.0, accountStateValid = true
        )
        assertTrue(healthy)
        assertTrue(CompositionRoot.computeShouldAttemptDispatch(executionHealthy = healthy, hardTriggered = false))
    }

    // --- REDUCE quantity ---

    private val mapper = RiskAllocationMapper()

    @Test
    fun `reduction is positive and bounded when thesis quality has genuinely dropped -- profitable basket context`() {
        // PnL-agnostic by construction: this function has no basketPnl
        // parameter at all -- "profitable" here just means the caller's
        // context, not an input that changes this computation.
        val reduction = CompositionRoot.computeReductionLots(
            currentAllocatedRisk = 500.0, thesisHealthScore = 0.2, configuredMaxRiskBudget = 1000.0,
            riskAllocationMapper = mapper, tickValuePerLot = 10.0, currentExposureLots = 5.0,
            minVolume = 0.01, maxVolume = 100.0, volumeStep = 0.01
        )
        requireNotNull(reduction)
        assertTrue(reduction > 0.0, "reduction must be positive when actionable")
        assertTrue(reduction <= 5.0, "reduction must never exceed actual current exposure")
    }

    @Test
    fun `reduction is positive and bounded when thesis quality has genuinely dropped -- losing basket context`() {
        // Identical call, proving losing baskets are NOT routed through
        // any profit gate -- this function simply doesn't have one.
        val reduction = CompositionRoot.computeReductionLots(
            currentAllocatedRisk = 500.0, thesisHealthScore = 0.2, configuredMaxRiskBudget = 1000.0,
            riskAllocationMapper = mapper, tickValuePerLot = 10.0, currentExposureLots = 5.0,
            minVolume = 0.01, maxVolume = 100.0, volumeStep = 0.01
        )
        requireNotNull(reduction)
        assertTrue(reduction > 0.0)
    }

    @Test
    fun `no reduction when current allocation is already within what current thesis quality justifies`() {
        val reduction = CompositionRoot.computeReductionLots(
            currentAllocatedRisk = 100.0, thesisHealthScore = 0.9, configuredMaxRiskBudget = 1000.0,
            riskAllocationMapper = mapper, tickValuePerLot = 10.0, currentExposureLots = 1.0,
            minVolume = 0.01, maxVolume = 100.0, volumeStep = 0.01
        )
        assertNull(reduction, "must never fabricate a reduction when the thesis still justifies the current allocation")
    }

    @Test
    fun `reduction never exceeds actual current exposure even if the risk math implies more`() {
        val reduction = CompositionRoot.computeReductionLots(
            currentAllocatedRisk = 5000.0, thesisHealthScore = 0.0, configuredMaxRiskBudget = 1000.0,
            riskAllocationMapper = mapper, tickValuePerLot = 1.0, currentExposureLots = 0.5, // tiny actual exposure
            minVolume = 0.01, maxVolume = 100.0, volumeStep = 0.01
        )
        requireNotNull(reduction)
        assertTrue(reduction <= 0.5, "must never exceed actual current exposure ($reduction)")
    }

    @Test
    fun `reduction respects broker volume step -- rounds down, never up`() {
        val reduction = CompositionRoot.computeReductionLots(
            currentAllocatedRisk = 517.0, thesisHealthScore = 0.1, configuredMaxRiskBudget = 1000.0,
            riskAllocationMapper = mapper, tickValuePerLot = 10.0, currentExposureLots = 5.0,
            minVolume = 0.1, maxVolume = 100.0, volumeStep = 0.1
        )
        requireNotNull(reduction)
        val steps = reduction / 0.1
        val nearestInt = kotlin.math.round(steps)
        assertTrue(kotlin.math.abs(steps - nearestInt) < 1e-6, "reduction ($reduction) must land on a broker volume-step boundary")
    }

    @Test
    fun `reduction below broker minimum returns null, never a fabricated tiny value`() {
        val reduction = CompositionRoot.computeReductionLots(
            currentAllocatedRisk = 10.01, thesisHealthScore = 1.0, configuredMaxRiskBudget = 1000.0,
            riskAllocationMapper = mapper, tickValuePerLot = 1000.0, currentExposureLots = 5.0,
            minVolume = 0.5, maxVolume = 100.0, volumeStep = 0.01
        )
        assertNull(reduction)
    }

    @Test
    fun `two consecutive reductions -- second call uses the smaller post-reduction allocation, converging toward target`() {
        val first = CompositionRoot.computeReductionLots(
            currentAllocatedRisk = 800.0, thesisHealthScore = 0.3, configuredMaxRiskBudget = 1000.0,
            riskAllocationMapper = mapper, tickValuePerLot = 10.0, currentExposureLots = 5.0,
            minVolume = 0.01, maxVolume = 100.0, volumeStep = 0.01
        )
        requireNotNull(first)
        // simulate the reservation having been reduced by the first call's outcome
        val remainingAllocation = 800.0 - (first * 10.0)
        val second = CompositionRoot.computeReductionLots(
            currentAllocatedRisk = remainingAllocation, thesisHealthScore = 0.3, configuredMaxRiskBudget = 1000.0,
            riskAllocationMapper = mapper, tickValuePerLot = 10.0, currentExposureLots = 5.0 - first,
            minVolume = 0.01, maxVolume = 100.0, volumeStep = 0.01
        )
        // second reduction, if any, must be smaller than or equal to the first (converging, not diverging)
        if (second != null) assertTrue(second <= first, "consecutive reductions must converge toward target, not overshoot")
    }

    @Test
    fun `missing tickValuePerLot returns null, never a fabricated reduction`() {
        assertNull(CompositionRoot.computeReductionLots(500.0, 0.2, 1000.0, mapper, null, 5.0, 0.01, 100.0, 0.01))
    }

    @Test
    fun `P0-2 -- second REDUCE uses ACTUAL remaining exposure (0_60), not stale prior exposure (0_80), after a partial fill`() {
        // Mirrors the required adversarial scenario directly: actual
        // exposure 0.80 lots, broker fills only 0.20 of the first REDUCE,
        // leaving 0.60 actual. currentExposureLots and currentAllocatedRisk
        // are both live reads in evaluateExit() (grid.totalLot from
        // accountStateLayer.gridState(), and riskBudgetController.allocatedFor()
        // updated by releasePartial() using the broker's actual filled lot)
        // -- never cached -- so a second call naturally receives the
        // post-fill state. This test proves the function itself, given
        // that live 0.60 input, computes a materially different (smaller)
        // result than it would from the stale 0.80 -- i.e. plumbing a
        // stale value in would silently produce a wrong, larger reduction.
        val thesisHealthScore = 0.1 // low quality -> real excess vs. target in both cases
        val fromStaleActualExposure = CompositionRoot.computeReductionLots(
            currentAllocatedRisk = 480.0, thesisHealthScore = thesisHealthScore, configuredMaxRiskBudget = 1000.0,
            riskAllocationMapper = mapper, tickValuePerLot = 10.0, currentExposureLots = 0.80, // STALE -- pre-fill
            minVolume = 0.01, maxVolume = 100.0, volumeStep = 0.01
        )
        val fromActualRemainingExposure = CompositionRoot.computeReductionLots(
            currentAllocatedRisk = 480.0, thesisHealthScore = thesisHealthScore, configuredMaxRiskBudget = 1000.0,
            riskAllocationMapper = mapper, tickValuePerLot = 10.0, currentExposureLots = 0.60, // ACTUAL -- post partial-fill
            minVolume = 0.01, maxVolume = 100.0, volumeStep = 0.01
        )
        requireNotNull(fromStaleActualExposure)
        requireNotNull(fromActualRemainingExposure)
        // The clamp is coerceAtMost(currentExposureLots): feeding the
        // stale, larger 0.80 exposure permits a larger reduction than the
        // real 0.60 remaining position could ever support --
        // demonstrating exactly why this input must never be stale.
        assertTrue(fromActualRemainingExposure <= 0.60, "must never exceed the ACTUAL remaining exposure (0.60)")
        assertTrue(fromStaleActualExposure > fromActualRemainingExposure,
            "using stale pre-fill exposure (0.80) must not silently produce the same, smaller-correct answer -- " +
            "proving evaluateExit's fresh reads (grid.totalLot, allocatedFor()) are what keeps this correct, not this function alone")
    }

    @Test
    fun `P0-2 -- MISSING_SPECIFICATION regression lock -- excess dollar risk divided by per-tick-per-lot value has no risk-distance term`() {
        // This test does NOT assert the formula is correct -- see the
        // P0-2 AUDIT FINDING block on computeReductionLots(): the
        // conversion from a deposit-currency risk-budget excess to a lot
        // count, via a bare division by tickValuePerLot (deposit-currency
        // value of ONE TICK for ONE LOT), has no risk-distance / price-
        // excursion term anywhere in this codebase and is flagged
        // MISSING_SPECIFICATION, not patched, per this round's explicit
        // "stop and report, do not invent a risk-distance formula"
        // instruction. This test exists to make the CURRENT, flagged
        // behavior visible and regression-locked (so a future change to
        // this formula is a deliberate, reviewed decision, not a silent
        // drift) rather than to assert it is dimensionally sound.
        //
        // $300 excess risk budget / $10 per tick per lot = 30.0 "lots" by
        // the current formula, for a basket whose ACTUAL exposure is only
        // 5.0 lots -- the coerceAtMost(currentExposureLots) clamp is the
        // ONLY thing preventing this from proposing an unexecutable,
        // wildly-oversized reduction. That clamp existing at all is
        // evidence the raw division is not trusted to land in a sane lot
        // range on its own.
        val reduction = CompositionRoot.computeReductionLots(
            currentAllocatedRisk = 500.0, thesisHealthScore = 0.0, configuredMaxRiskBudget = 1000.0,
            riskAllocationMapper = mapper, tickValuePerLot = 10.0, currentExposureLots = 5.0,
            minVolume = 0.01, maxVolume = 100.0, volumeStep = 0.01
        )
        requireNotNull(reduction)
        // Without the exposure clamp, the raw division here would be 30.0
        // lots against a 5.0-lot actual position -- 6x oversized. The
        // clamp saves this call from being unexecutable, but the excess
        // magnitude itself (30.0 vs 5.0) is the visible symptom of the
        // missing risk-distance term, not a sign the formula is correctly
        // scaled to begin with.
        assertEquals(5.0, reduction, "clamped to actual exposure -- the raw (unclamped) division would have been 30.0 lots, 6x the real position")
    }

    // --- P0-2 APPROVED FIX: computeReductionLotsFromExposureFraction, driven by PartialCloseCalculator ---

    private val partialCloseCalculator = com.trading.engine3.exitintel.PartialCloseCalculator()

    @Test
    fun `P0-2 -- required scenario -- fraction 0_375 on 0_80 actual exposure requests 0_30, matching thesis-quality inputs produce exactly that fraction`() {
        // thesisHealth = 0.625 (thesisWeakness = 0.375), exitQuality = 0.375.
        // Default weights (exitQualityWeight=0.6, thesisWeaknessWeight=0.4)
        // applied to two EQUAL inputs collapse to raw = x*(0.6+0.4) = x,
        // so this pair is not cherry-picked to dodge the weights -- it's
        // the natural way to land exactly on 0.375 through the real formula.
        val decision = partialCloseCalculator.compute(thesisHealth = 0.625, exitQuality = 0.375)
        assertEquals(0.375, decision.fraction, 1e-9)
        assertTrue(decision.isProvisional, "PartialCloseDecision.isProvisional must stay true -- never silently presented as a final strategy constant")

        val requestedReduction = CompositionRoot.computeReductionLotsFromExposureFraction(
            reductionFraction = decision.fraction, currentExposureLots = 0.80,
            minVolume = 0.01, maxVolume = 100.0, volumeStep = 0.01
        )
        requireNotNull(requestedReduction)
        assertEquals(0.30, requestedReduction, 1e-9, "0.375 * 0.80 = 0.30, the required scenario's requested reduction")
    }

    @Test
    fun `P0-2 -- required scenario -- second REDUCE (fraction 0_375) calculates from ACTUAL remaining exposure 0_60, never stale 0_80, after a 0_20 partial fill`() {
        // Scenario: initial exposure 0.80, fraction 0.375, requested
        // reduction 0.30 (previous test). Broker fills only 0.20, leaving
        // actual exposure 0.60 (0.80 - 0.20). grid.totalLot is a live read
        // in evaluateExit() (accountStateLayer.gridState(), re-derived
        // fresh from open positions every call -- see PositionStore.
        // gridState()'s own kdoc: "pure read-time computation, never
        // stored independently, so it can never drift out of sync"), so a
        // second evaluateExit() tick naturally passes the post-fill 0.60,
        // never the stale 0.80.
        val fraction = 0.375
        val fromActualRemaining = CompositionRoot.computeReductionLotsFromExposureFraction(
            reductionFraction = fraction, currentExposureLots = 0.60, // ACTUAL, post partial-fill
            minVolume = 0.01, maxVolume = 100.0, volumeStep = 0.01
        )
        val fromStalePriorExposure = CompositionRoot.computeReductionLotsFromExposureFraction(
            reductionFraction = fraction, currentExposureLots = 0.80, // STALE -- what a caching bug would wrongly reuse
            minVolume = 0.01, maxVolume = 100.0, volumeStep = 0.01
        )
        requireNotNull(fromActualRemaining)
        requireNotNull(fromStalePriorExposure)
        assertTrue(fromActualRemaining <= 0.60, "must never exceed the ACTUAL remaining exposure (0.60)")
        assertTrue(fromActualRemaining < fromStalePriorExposure,
            "the second REDUCE (0.375 * 0.60 ≈ 0.22) must be smaller than what a stale-0.80 calculation would " +
            "wrongly produce (0.375 * 0.80 = 0.30) -- proving this depends on live currentExposureLots, not a cached value")
    }

    @Test
    fun `P0-2 -- required invariant -- 0 lessThan reductionLots lessOrEqual actualCurrentExposureLots holds structurally across the full fraction range`() {
        // minFraction=0.2 and maxFraction=0.75 (PartialCloseConfig defaults)
        // bound fraction strictly inside (0,1) by construction, so
        // reductionLots = fraction * currentExposureLots can never reach 0
        // or exceed currentExposureLots for any thesisHealth/exitQuality
        // input -- checked at both ends of the achievable fraction range.
        val config = com.trading.engine3.exitintel.PartialCloseConfig()
        assertEquals(0.2, config.minFraction)
        assertEquals(0.75, config.maxFraction)

        val weakestCase = partialCloseCalculator.compute(thesisHealth = 1.0, exitQuality = 0.0) // thesisWeakness=0 -> raw=0 -> clamped to minFraction
        val strongestCase = partialCloseCalculator.compute(thesisHealth = 0.0, exitQuality = 1.0) // thesisWeakness=1 -> raw=1.0 -> clamped to maxFraction
        assertEquals(config.minFraction, weakestCase.fraction, 1e-9)
        assertEquals(config.maxFraction, strongestCase.fraction, 1e-9)

        val exposure = 3.33
        val minReduction = CompositionRoot.computeReductionLotsFromExposureFraction(weakestCase.fraction, exposure, 0.01, 100.0, 0.01)
        val maxReduction = CompositionRoot.computeReductionLotsFromExposureFraction(strongestCase.fraction, exposure, 0.01, 100.0, 0.01)
        requireNotNull(minReduction); requireNotNull(maxReduction)
        assertTrue(minReduction > 0.0 && minReduction <= exposure)
        assertTrue(maxReduction > 0.0 && maxReduction <= exposure)
        assertTrue(minReduction < maxReduction)
    }

    @Test
    fun `P0-2 -- no profit gate -- identical thesisHealth and exitQuality produce the identical fraction regardless of basketPnl`() {
        // PartialCloseCalculator.compute(thesisHealth, exitQuality) has no
        // basketPnl parameter at all -- there is structurally no way for
        // this call to branch on profit/loss. This test makes that
        // visible: two baskets with opposite PnL (one deep in loss, one
        // deep in profit) but the SAME thesisHealth/exitQuality reach the
        // identical fraction, and therefore the identical reductionLots
        // for the same exposure.
        val losingBasketThesisHealth = 0.4
        val losingBasketExitQuality = 0.5
        val profitableBasketThesisHealth = 0.4 // same inputs -- the only two the function accepts
        val profitableBasketExitQuality = 0.5

        val losingDecision = partialCloseCalculator.compute(losingBasketThesisHealth, losingBasketExitQuality)
        val profitableDecision = partialCloseCalculator.compute(profitableBasketThesisHealth, profitableBasketExitQuality)
        assertEquals(losingDecision.fraction, profitableDecision.fraction, 1e-12,
            "no basketPnl input exists anywhere in this chain -- a losing and a profitable basket with the same " +
            "thesisHealth/exitQuality MUST reduce by the identical fraction")

        val exposure = 1.20
        val losingReduction = CompositionRoot.computeReductionLotsFromExposureFraction(losingDecision.fraction, exposure, 0.01, 100.0, 0.01)
        val profitableReduction = CompositionRoot.computeReductionLotsFromExposureFraction(profitableDecision.fraction, exposure, 0.01, 100.0, 0.01)
        assertEquals(losingReduction, profitableReduction)
    }

    @Test
    fun `P0-2 -- defensive re-validation rejects a fraction outside (0,1) rather than trusting the collaborator blindly`() {
        assertNull(CompositionRoot.computeReductionLotsFromExposureFraction(0.0, 1.0, 0.01, 100.0, 0.01))
        assertNull(CompositionRoot.computeReductionLotsFromExposureFraction(1.0, 1.0, 0.01, 100.0, 0.01))
        assertNull(CompositionRoot.computeReductionLotsFromExposureFraction(-0.1, 1.0, 0.01, 100.0, 0.01))
        assertNull(CompositionRoot.computeReductionLotsFromExposureFraction(1.1, 1.0, 0.01, 100.0, 0.01))
    }

    @Test
    fun `P0-2 -- zero or negative actual exposure returns null, never a fabricated reduction`() {
        assertNull(CompositionRoot.computeReductionLotsFromExposureFraction(0.5, 0.0, 0.01, 100.0, 0.01))
        assertNull(CompositionRoot.computeReductionLotsFromExposureFraction(0.5, -1.0, 0.01, 100.0, 0.01))
    }
}
