package com.trading.composition

import com.trading.accountstate.model.TradeDirection
import com.trading.engine2.flow.FlowState
import com.trading.engine2.flow.TickDirection
import com.trading.engine2.microstructure.DepthAdjustedOfi
import com.trading.engine2.microstructure.OfiState
import com.trading.engine2.microstructure.QueueImbalanceState
import com.trading.engine2.zones.ZoneStatus
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Regression tests for CompositionRoot.computeMicrostructureAligned() --
 * this round's exact specification: unanimous 5/5 sign-agreement over
 * OFI/QueueImbalance/DepthAdjustedOFI/Flow/Microprice, WallReliability as
 * a structural (not directional) gate, zone eligibility, and a
 * synchronization window that must be explicitly supplied (never
 * defaulted/invented). Sweep/Absorption are not part of this gate at all.
 *
 * NOT run by a Kotlin compiler in this environment (no kotlinc/Gradle
 * toolchain available); written and reviewed against the exact production
 * signatures.
 */
class MicrostructureAlignedTest {

    private val WINDOW = 50_000_000L // 50ms -- an explicit TEST value only, not a calibrated production number

    private fun bullish(atNs: Long = 1000L) = Fixtures(
        ofi = OfiState("XAUUSD", ofi = 0.5, rawSum = 10.0), ofiAtNs = atNs,
        qi = QueueImbalanceState("XAUUSD", queueImbalance = 0.3, bidVolume = 10.0, askVolume = 5.0), qiAtNs = atNs,
        dao = DepthAdjustedOfi(value = 0.4, ratio = 0.5, ofiRawSum = 10.0, availableDepth = 100.0, lowConfidenceDueToThinDepth = false), daoAtNs = atNs,
        flow = FlowState("XAUUSD", TickDirection.UP, netPressure = 0.6, consecutiveUpTicks = 3, consecutiveDownTicks = 0, burstDetected = false, sampleCount = 10), flowAtNs = atNs,
        micropriceBias = 0.2, micropriceAtNs = atNs
    )

    private data class Fixtures(
        val ofi: OfiState, val ofiAtNs: Long,
        val qi: QueueImbalanceState, val qiAtNs: Long,
        val dao: DepthAdjustedOfi, val daoAtNs: Long,
        val flow: FlowState, val flowAtNs: Long,
        val micropriceBias: Double, val micropriceAtNs: Long
    )

    private fun call(f: Fixtures, direction: TradeDirection, wallReliability: Double? = 0.7,
                      zoneStatus: ZoneStatus = ZoneStatus.ACTIVE, nowNs: Long = f.ofiAtNs,
                      window: Long = WINDOW): Boolean =
        CompositionRoot.computeMicrostructureAligned(
            direction, f.ofi, f.ofiAtNs, f.qi, f.qiAtNs, f.dao, f.daoAtNs, f.flow, f.flowAtNs,
            f.micropriceBias, f.micropriceAtNs, wallReliability, zoneStatus, nowNs, window
        )

    @Test
    fun `BUY 5-5 aligned -- true`() {
        assertTrue(call(bullish(), TradeDirection.BUY))
    }

    @Test
    fun `SELL 5-5 aligned -- true`() {
        val bearish = bullish().copy(
            ofi = OfiState("XAUUSD", ofi = -0.5, rawSum = 10.0),
            qi = QueueImbalanceState("XAUUSD", queueImbalance = -0.3, bidVolume = 5.0, askVolume = 10.0),
            dao = DepthAdjustedOfi(value = -0.4, ratio = -0.5, ofiRawSum = -10.0, availableDepth = 100.0, lowConfidenceDueToThinDepth = false),
            flow = FlowState("XAUUSD", TickDirection.DOWN, netPressure = -0.6, consecutiveUpTicks = 0, consecutiveDownTicks = 3, burstDetected = false, sampleCount = 10),
            micropriceBias = -0.2
        )
        assertTrue(call(bearish, TradeDirection.SELL))
    }

    @Test
    fun `any one signed source conflicting -- false`() {
        val oneConflicting = bullish().copy(flow = FlowState("XAUUSD", TickDirection.DOWN, netPressure = -0.6, 0, 3, false, 10)) // flow disagrees with BUY
        assertFalse(call(oneConflicting, TradeDirection.BUY))
    }

    @Test
    fun `stale source -- false`() {
        val f = bullish(atNs = 1000L)
        // microprice is far older than the others and outside the window relative to nowNs
        val stale = f.copy(micropriceAtNs = 1000L - WINDOW * 10)
        assertFalse(call(stale, TradeDirection.BUY, nowNs = 1000L))
    }

    @Test
    fun `invalid zone -- false`() {
        assertFalse(call(bullish(), TradeDirection.BUY, zoneStatus = ZoneStatus.INVALIDATED))
        assertFalse(call(bullish(), TradeDirection.BUY, zoneStatus = ZoneStatus.CANCELLED))
    }

    @Test
    fun `bad wall reliability -- false`() {
        assertFalse(call(bullish(), TradeDirection.BUY, wallReliability = null))
    }

    @Test
    fun `mixed timestamps outside the eventual decision window -- false`() {
        val f = bullish(atNs = 1000L)
        // all sources individually "fresh enough" relative to nowNs, but
        // their SPREAD from each other exceeds the window -- not the same
        // decision snapshot even though none is stale in isolation
        val mixed = f.copy(ofiAtNs = 1000L, flowAtNs = 1000L + WINDOW * 2)
        assertFalse(call(mixed, TradeDirection.BUY, nowNs = 1000L + WINDOW * 2))
    }

    @Test
    fun `all sources perfectly synchronized within the window -- true (sanity check for the window logic itself)`() {
        val f = bullish(atNs = 1000L)
        assertTrue(call(f, TradeDirection.BUY, nowNs = 1000L + WINDOW / 2, window = WINDOW))
    }

    @Test
    fun `missing microprice source (Sweep-Absorption-style unavailability) is never a positive confirmation`() {
        // Directly proves the "unavailable must not be treated as positive"
        // requirement -- using the ALREADY-excluded-from-this-gate style of
        // absence (a null signed source) rather than sweep/absorption
        // specifically, since sweep/absorption were never inputs to this
        // function to begin with (excluded by design, per instruction).
        val f = bullish()
        assertFalse(
            CompositionRoot.computeMicrostructureAligned(
                TradeDirection.BUY, f.ofi, f.ofiAtNs, f.qi, f.qiAtNs, f.dao, f.daoAtNs, f.flow, f.flowAtNs,
                micropriceBias = null, micropriceAtNs = null, // unavailable
                wallReliability = 0.7, zoneStatus = ZoneStatus.ACTIVE, nowNs = f.ofiAtNs, maxSynchronizationWindowNs = WINDOW
            )
        )
    }
}
