package com.trading.engine2.zones

import com.trading.engine2.depth.PriceLevelTracker
import com.trading.engine2.model.MarketEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Mirrors test_zones.py / test_wall_scenarios.py / test_memory_bounds.py
 * exactly (same cases, same numbers) — those were ACTUALLY EXECUTED (via a
 * Python port, since no Kotlin compiler exists in this sandbox — see
 * PriceLevelTrackerTest.kt's kdoc for the full explanation, unchanged in
 * Phase B) and all passed, including catching one real algorithm bug in
 * isTrendingDown() that is already fixed in LiquidityZoneEngine.kt before
 * this file was written. This file itself has not been run by a Kotlin
 * compiler yet — see the Phase B report for what that means and what would
 * need to happen (a working Gradle/kotlinc toolchain) to actually run it.
 */
class LiquidityZoneEngineTest {

    private val NS = 1_000_000_000L

    private fun tracker() = PriceLevelTracker()

    private fun find(zones: List<LiquidityZone>, side: PriceLevelTracker.Side, price: Double) =
        zones.firstOrNull { it.side == side && it.lowerPrice <= price && price < it.upperPrice }

    @Test
    fun `gradual decline transitions ACTIVE to WEAKENING to CANCELLED`() {
        val t = tracker()
        val engine = LiquidityZoneEngine(zoneWidth = 1.0, weakeningRatioOverWindow = 0.2)
        val symbol = "XAUUSD"
        val price = 2400.5
        var now = 0L

        t.onDepthUpdate(symbol, listOf(MarketEvent.DepthLevel(price, 10.0)), emptyList(), now)
        var zones = engine.onDepthUpdate(symbol, t, bestBid = 2402.0, bestAsk = 2402.5, now)
        assertEquals(ZoneStatus.ACTIVE, find(zones, PriceLevelTracker.Side.BID, price)?.status)

        for (v in listOf(9.0, 8.0, 7.0, 6.5)) {
            now += NS
            t.onDepthUpdate(symbol, listOf(MarketEvent.DepthLevel(price, v)), emptyList(), now)
            zones = engine.onDepthUpdate(symbol, t, bestBid = 2402.0, bestAsk = 2402.5, now)
        }
        assertEquals(ZoneStatus.WEAKENING, find(zones, PriceLevelTracker.Side.BID, price)?.status)

        now += NS
        t.onDepthUpdate(symbol, listOf(MarketEvent.DepthLevel(price, 0.2)), emptyList(), now)
        zones = engine.onDepthUpdate(symbol, t, bestBid = 2402.0, bestAsk = 2402.5, now)
        val z = find(zones, PriceLevelTracker.Side.BID, price)
        assertEquals(ZoneStatus.CANCELLED, z?.status)
        assertTrue((z?.distanceToMarket ?: -1.0) > 0.0, "cancelled while still ahead of price, not reached")
    }

    @Test
    fun `decrease then increase transitions to REPLENISHING then settles back to ACTIVE`() {
        val t = tracker()
        val engine = LiquidityZoneEngine(zoneWidth = 1.0, sharpDropRatioSingleUpdate = 0.4)
        val symbol = "XAUUSD"
        val price = 2400.5
        var now = 0L

        t.onDepthUpdate(symbol, listOf(MarketEvent.DepthLevel(price, 10.0)), emptyList(), now)
        engine.onDepthUpdate(symbol, t, 2402.0, 2402.5, now)

        now += NS
        t.onDepthUpdate(symbol, listOf(MarketEvent.DepthLevel(price, 6.0)), emptyList(), now)
        var zones = engine.onDepthUpdate(symbol, t, 2402.0, 2402.5, now)
        assertEquals(ZoneStatus.ABSORBING, find(zones, PriceLevelTracker.Side.BID, price)?.status)

        now += NS
        t.onDepthUpdate(symbol, listOf(MarketEvent.DepthLevel(price, 8.0)), emptyList(), now)
        zones = engine.onDepthUpdate(symbol, t, 2402.0, 2402.5, now)
        assertEquals(ZoneStatus.REPLENISHING, find(zones, PriceLevelTracker.Side.BID, price)?.status)

        now += NS
        t.onDepthUpdate(symbol, listOf(MarketEvent.DepthLevel(price, 8.0)), emptyList(), now)
        zones = engine.onDepthUpdate(symbol, t, 2402.0, 2402.5, now)
        assertEquals(ZoneStatus.ACTIVE, find(zones, PriceLevelTracker.Side.BID, price)?.status)
    }

    @Test
    fun `sharp drop with price crossing is SWEPT, gradual crossing without sharp drop is INVALIDATED`() {
        val symbol = "XAUUSD"
        val price = 2400.5

        val t1 = tracker()
        val engine1 = LiquidityZoneEngine(zoneWidth = 1.0, sharpDropRatioSingleUpdate = 0.4)
        t1.onDepthUpdate(symbol, listOf(MarketEvent.DepthLevel(price, 10.0)), emptyList(), 0L)
        engine1.onDepthUpdate(symbol, t1, 2402.0, 2402.5, 0L)
        t1.onDepthUpdate(symbol, listOf(MarketEvent.DepthLevel(price, 0.5)), emptyList(), NS)
        val sweptZones = engine1.onDepthUpdate(symbol, t1, bestBid = 2399.8, bestAsk = 2400.3, NS)
        assertEquals(ZoneStatus.SWEPT, find(sweptZones, PriceLevelTracker.Side.BID, price)?.status)

        val t2 = tracker()
        val engine2 = LiquidityZoneEngine(zoneWidth = 1.0, sharpDropRatioSingleUpdate = 0.4)
        t2.onDepthUpdate(symbol, listOf(MarketEvent.DepthLevel(price, 10.0)), emptyList(), 0L)
        engine2.onDepthUpdate(symbol, t2, 2402.0, 2402.5, 0L)
        t2.onDepthUpdate(symbol, listOf(MarketEvent.DepthLevel(price, 9.8)), emptyList(), NS)
        val invalidatedZones = engine2.onDepthUpdate(symbol, t2, bestBid = 2399.8, bestAsk = 2400.3, NS)
        assertEquals(ZoneStatus.INVALIDATED, find(invalidatedZones, PriceLevelTracker.Side.BID, price)?.status)
    }

    @Test
    fun `wall reliability - big wall that cancels before price arrives scores low despite size`() {
        val t = tracker()
        val engine = LiquidityZoneEngine(zoneWidth = 1.0, nearZeroRatio = 0.05)
        val classifier = WallClassifier(wallMinPeakVolume = 5.0)
        val symbol = "XAUUSD"
        val price = 2400.5

        t.onDepthUpdate(symbol, listOf(MarketEvent.DepthLevel(price, 20.0)), emptyList(), 0L)
        engine.onDepthUpdate(symbol, t, 2402.0, 2402.5, 0L)
        t.onDepthUpdate(symbol, listOf(MarketEvent.DepthLevel(price, 0.0)), emptyList(), NS)
        val zones = engine.onDepthUpdate(symbol, t, 2402.0, 2402.5, NS)
        val z = find(zones, PriceLevelTracker.Side.BID, price)!!
        val wall = classifier.classify(z)!!

        assertEquals(ZoneStatus.CANCELLED, z.status)
        assertEquals(WallType.DISAPPEARING, wall.type)
        assertTrue(wall.reliabilityScore < 0.2)
        assertTrue(wall.cancellationLikeBehavior)
    }
}
