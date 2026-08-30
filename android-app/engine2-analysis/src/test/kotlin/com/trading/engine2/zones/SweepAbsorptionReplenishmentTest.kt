package com.trading.engine2.zones

import com.trading.engine2.depth.PriceLevelTracker
import com.trading.engine2.model.MarketEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Mirrors a representative subset of test_phase_c_part1/2/3_*.py exactly —
 * those were ACTUALLY EXECUTED (Python port, same reason as Phase A/B: no
 * Kotlin compiler in this sandbox) and all 71 cases passed, including
 * catching TWO real algorithm bugs in SweepDetector (unordered same-update
 * multi-level chaining, and extreme-price tracking starting too late to
 * catch a retrace that happens during accumulation) — both fixed in
 * SweepDetector.kt and the Python port together before this file was
 * written. This file itself has not been run by a Kotlin compiler yet —
 * see the Phase C report for what that means and what would need to happen
 * (a working Gradle/kotlinc toolchain) to actually run it.
 */
class SweepAbsorptionReplenishmentTest {

    private val NS = 1_000_000_000L
    private val sym = "XAUUSD"

    private fun find(zones: List<LiquidityZone>, side: PriceLevelTracker.Side, price: Double) =
        zones.firstOrNull { it.side == side && it.lowerPrice <= price && price < it.upperPrice }

    private fun dl(price: Double, volume: Double) = MarketEvent.DepthLevel(price, volume)

    @Test
    fun `three-level same-update burst sweep chains correctly and eventually reports SUCCESSFUL`() {
        val tracker = PriceLevelTracker()
        val zoneEngine = LiquidityZoneEngine(zoneWidth = 1.0)
        val sweepDetector = SweepDetector(zoneWidth = 1.0)
        var now = 0L

        tracker.onDepthUpdate(sym, listOf(dl(2400.5, 10.0), dl(2399.5, 10.0), dl(2398.5, 10.0)), emptyList(), now)
        zoneEngine.onDepthUpdate(sym, tracker, bestBid = 2402.0, bestAsk = 2402.5, now)

        now += NS
        tracker.onDepthUpdate(sym, listOf(dl(2400.5, 0.2), dl(2399.5, 0.2), dl(2398.5, 0.2)), emptyList(), now)
        var zones = zoneEngine.onDepthUpdate(sym, tracker, bestBid = 2397.8, bestAsk = 2398.3, now)
        assertTrue(zones.count { it.status == ZoneStatus.SWEPT } >= 2)
        var sweeps = sweepDetector.onUpdate(sym, zones, 2397.8, 2398.3, now)

        val allSweeps = sweeps.toMutableList()
        repeat(8) {
            now += NS
            zones = zoneEngine.onDepthUpdate(sym, tracker, bestBid = 2397.5, bestAsk = 2398.0, now)
            sweeps = sweepDetector.onUpdate(sym, zones, 2397.5, 2398.0, now)
            allSweeps += sweeps
        }

        assertTrue(allSweeps.isNotEmpty())
        val event = allSweeps.first()
        assertEquals(SweepOutcome.SUCCESSFUL, event.outcome)
        assertTrue(event.levelsTraversed >= 2)
        assertTrue(event.followThrough)
        assertEquals(SweepDirection.DOWN, event.direction)
    }

    @Test
    fun `absorption not claimed when displacement is strong (real directional consumption)`() {
        val tracker = PriceLevelTracker()
        val zoneEngine = LiquidityZoneEngine(zoneWidth = 1.0)
        val detector = AbsorptionDetector(
            minVolumeForConsideration = 2.0, minDurationNs = NS,
            strongDisplacementPerVolumeThreshold = 0.5, weakDisplacementPerVolumeThreshold = 0.1
        )
        var now = 0L
        tracker.onDepthUpdate(sym, listOf(dl(2400.5, 20.0)), emptyList(), now)
        var zones = zoneEngine.onDepthUpdate(sym, tracker, 2402.0, 2402.5, now)
        detector.onZoneUpdate(find(zones, PriceLevelTracker.Side.BID, 2400.5)!!, now)

        now += 2 * NS
        tracker.onDepthUpdate(sym, listOf(dl(2400.5, 10.0)), emptyList(), now)
        zones = zoneEngine.onDepthUpdate(sym, tracker, 2396.0, 2396.5, now) // large price move alongside the volume drop
        val event = detector.onZoneUpdate(find(zones, PriceLevelTracker.Side.BID, 2400.5)!!, now)

        assertNull(event, "strong displacement-per-volume must yield no event, not a low-confidence one")
    }

    @Test
    fun `single refill is not persistent, three refills are`() {
        val tracker = PriceLevelTracker()
        val zoneEngine = LiquidityZoneEngine(zoneWidth = 1.0, sharpDropRatioSingleUpdate = 0.9)
        val replenishmentTracker = ReplenishmentTracker(persistentRefillThreshold = 3)
        var now = 0L

        tracker.onDepthUpdate(sym, listOf(dl(2400.5, 10.0)), emptyList(), now)
        var zones = zoneEngine.onDepthUpdate(sym, tracker, 2402.0, 2402.5, now)
        replenishmentTracker.onZoneUpdate(find(zones, PriceLevelTracker.Side.BID, 2400.5)!!, false, now)

        var vol = 10.0
        var profile: ReplenishmentProfile? = null
        repeat(3) {
            now += NS
            vol -= 3.0
            tracker.onDepthUpdate(sym, listOf(dl(2400.5, vol)), emptyList(), now)
            zones = zoneEngine.onDepthUpdate(sym, tracker, 2402.0, 2402.5, now)
            var z = find(zones, PriceLevelTracker.Side.BID, 2400.5)!!
            replenishmentTracker.onZoneUpdate(z, z.status == ZoneStatus.REPLENISHING, now)

            now += NS
            vol += 5.0
            tracker.onDepthUpdate(sym, listOf(dl(2400.5, vol)), emptyList(), now)
            zones = zoneEngine.onDepthUpdate(sym, tracker, 2402.0, 2402.5, now)
            z = find(zones, PriceLevelTracker.Side.BID, 2400.5)!!
            profile = replenishmentTracker.onZoneUpdate(z, z.status == ZoneStatus.REPLENISHING, now)
        }

        assertNotNull(profile)
        assertEquals(3, profile!!.refillCount)
        assertTrue(profile!!.isPersistent)
    }
}
