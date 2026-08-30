package com.trading.engine2.depth

import com.trading.engine2.model.MarketEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * NOTE ON EXECUTION: this project currently has no Gradle build
 * (settings.gradle/gradlew are absent — confirmed by the earlier forensic
 * audit, Section 13). These tests are written to the kotlin.test API (works
 * under JUnit4/5 via kotlin-test-junit or kotlin-test-junit5, whichever the
 * eventual Gradle setup adopts) and are believed correct by manual trace,
 * but have NOT been executed by a Kotlin compiler in this environment — no
 * kotlinc/Gradle toolchain is available here (network egress disabled, so
 * the toolchain cannot be fetched either). Equivalent logic was verified by
 * running a line-for-line Java port of PriceLevelTracker against the same
 * cases (see /phaseA/bench/PriceLevelTrackerBench.java and the Phase A
 * report) — that Java run IS actually executed and its output captured,
 * and gives high confidence this Kotlin source is correct, but running
 * these exact Kotlin tests once Gradle exists is still a real to-do, not
 * assumed-done.
 */
class PriceLevelTrackerTest {

    private fun dl(price: Double, volume: Double) = MarketEvent.DepthLevel(price, volume)

    @Test
    fun `new level is reported with zero previous volume and zero age`() {
        val t = PriceLevelTracker()
        val out = t.onDepthUpdate("XAUUSD", bidLevels = listOf(dl(2400.0, 1.5)), askLevels = emptyList(), nowNs = 1000L)

        assertEquals(1, out.size)
        val s = out.single()
        assertEquals(2400.0, s.price)
        assertEquals(PriceLevelTracker.Side.BID, s.side)
        assertEquals(1.5, s.currentVolume)
        assertEquals(0.0, s.previousVolume)
        assertEquals(1.5, s.volumeAdded)
        assertEquals(0.0, s.volumeRemoved)
        assertEquals(0L, s.ageNs)
        assertFalse(s.isReappeared)
        assertFalse(s.justRemoved)
        assertEquals(1, s.updateCount)
    }

    @Test
    fun `unchanged level between two updates is not re-emitted`() {
        val t = PriceLevelTracker()
        t.onDepthUpdate("XAUUSD", listOf(dl(2400.0, 1.5)), emptyList(), nowNs = 1000L)
        val out = t.onDepthUpdate("XAUUSD", listOf(dl(2400.0, 1.5)), emptyList(), nowNs = 2000L)

        assertTrue(out.isEmpty(), "an unchanged level must not be re-emitted per update")
    }

    @Test
    fun `volume increase on existing level reports correct added, previous and age`() {
        val t = PriceLevelTracker()
        t.onDepthUpdate("XAUUSD", listOf(dl(2400.0, 1.0)), emptyList(), nowNs = 1000L)
        val out = t.onDepthUpdate("XAUUSD", listOf(dl(2400.0, 2.5)), emptyList(), nowNs = 1_500_001_000L) // +1.5s later

        val s = out.single()
        assertEquals(2.5, s.currentVolume)
        assertEquals(1.0, s.previousVolume)
        assertEquals(1.5, s.volumeAdded, 1e-9)
        assertEquals(0.0, s.volumeRemoved)
        assertEquals(1_500_000_000L, s.ageNs) // 1_500_001_000 - 1000 = 1_500_000_000, exact
    }

    @Test
    fun `volume decrease then increase counts exactly one replenishment`() {
        val t = PriceLevelTracker()
        t.onDepthUpdate("XAUUSD", listOf(dl(2400.0, 3.0)), emptyList(), nowNs = 0L)          // create, vol=3.0
        t.onDepthUpdate("XAUUSD", listOf(dl(2400.0, 1.0)), emptyList(), nowNs = 100L)         // decrease -> vol=1.0
        val out = t.onDepthUpdate("XAUUSD", listOf(dl(2400.0, 2.0)), emptyList(), nowNs = 200L) // increase -> vol=2.0 (replenishment #1)

        val s = out.single()
        assertEquals(1, s.replenishmentCount)

        // A second decrease then increase should bump it to 2, not double-count the first.
        t.onDepthUpdate("XAUUSD", listOf(dl(2400.0, 0.5)), emptyList(), nowNs = 300L)
        val out2 = t.onDepthUpdate("XAUUSD", listOf(dl(2400.0, 1.5)), emptyList(), nowNs = 400L)
        assertEquals(2, out2.single().replenishmentCount)
    }

    @Test
    fun `level fully removed emits one zero-volume snapshot and clears internal state`() {
        val t = PriceLevelTracker()
        t.onDepthUpdate("XAUUSD", listOf(dl(2400.0, 1.0)), emptyList(), nowNs = 0L)
        val out = t.onDepthUpdate("XAUUSD", emptyList(), emptyList(), nowNs = 100L) // level gone from book entirely

        assertEquals(1, out.size)
        val s = out.single()
        assertEquals(0.0, s.currentVolume)
        assertEquals(1.0, s.previousVolume)
        assertEquals(1.0, s.volumeRemoved)
        assertTrue(s.justRemoved)

        // No stale continuation: age/persistence for this price must be gone now.
        assertNull(t.ageAndPersistenceNs("XAUUSD", PriceLevelTracker.Side.BID, 2400.0, nowNs = 200L))
        assertEquals(0, t.liveLevelCount("XAUUSD"))
    }

    @Test
    fun `re-add within tombstone horizon is flagged as reappeared with reset age`() {
        val t = PriceLevelTracker(tombstoneHorizonNs = 1_000_000_000L) // 1s horizon for this test
        t.onDepthUpdate("XAUUSD", listOf(dl(2400.0, 1.0)), emptyList(), nowNs = 0L)
        t.onDepthUpdate("XAUUSD", emptyList(), emptyList(), nowNs = 100L) // removed at t=100ns

        val out = t.onDepthUpdate("XAUUSD", listOf(dl(2400.0, 0.8)), emptyList(), nowNs = 200L) // back within horizon
        val s = out.single()
        assertTrue(s.isReappeared, "reappearing shortly after removal must be flagged, not silently treated as continuation")
        assertEquals(0L, s.ageNs, "age must reset on re-add, never carry the old level's age forward")
        assertEquals(0.0, s.previousVolume, "re-add is a fresh record, not a continuation of the deleted one")
    }

    @Test
    fun `re-add after tombstone horizon expires is NOT flagged as reappeared`() {
        val t = PriceLevelTracker(tombstoneHorizonNs = 100L) // tiny horizon
        t.onDepthUpdate("XAUUSD", listOf(dl(2400.0, 1.0)), emptyList(), nowNs = 0L)
        t.onDepthUpdate("XAUUSD", emptyList(), emptyList(), nowNs = 50L) // removed

        // Comes back long after the horizon expired.
        val out = t.onDepthUpdate("XAUUSD", listOf(dl(2400.0, 1.0)), emptyList(), nowNs = 10_000L)
        assertFalse(out.single().isReappeared)
    }

    @Test
    fun `multiple quoteIds at the same price aggregate into one logical level`() {
        // Simulates QuoteNormalizer's current (confirmed, unaggregated) output:
        // two separate DepthLevel entries at the identical price.
        val t = PriceLevelTracker()
        val out = t.onDepthUpdate(
            "XAUUSD",
            bidLevels = listOf(dl(2400.0, 1.0), dl(2400.0, 0.5)),
            askLevels = emptyList(),
            nowNs = 0L
        )
        assertEquals(1, out.size, "two entries at the same price must aggregate into ONE level, not two")
        assertEquals(1.5, out.single().currentVolume)
    }

    @Test
    fun `bid and ask sides at the same numeric price are tracked independently`() {
        val t = PriceLevelTracker()
        val out = t.onDepthUpdate("XAUUSD", listOf(dl(2400.0, 1.0)), listOf(dl(2400.0, 2.0)), nowNs = 0L)
        assertEquals(2, out.size)
        assertTrue(out.any { it.side == PriceLevelTracker.Side.BID && it.currentVolume == 1.0 })
        assertTrue(out.any { it.side == PriceLevelTracker.Side.ASK && it.currentVolume == 2.0 })
    }

    @Test
    fun `age uses supplied monotonic ns only, never wall clock`() {
        // No System.currentTimeMillis()/nanoTime() call anywhere in PriceLevelTracker —
        // this test simply proves age is a pure function of the nowNs values passed in,
        // by using deliberately absurd (non-wall-clock-plausible) ns values.
        val t = PriceLevelTracker()
        t.onDepthUpdate("XAUUSD", listOf(dl(1.0, 1.0)), emptyList(), nowNs = 5L)
        val out = t.onDepthUpdate("XAUUSD", listOf(dl(1.0, 2.0)), emptyList(), nowNs = 9L)
        assertEquals(4L, out.single().ageNs)
    }

    @Test
    fun `symbols are isolated from each other`() {
        val t = PriceLevelTracker()
        t.onDepthUpdate("XAUUSD", listOf(dl(2400.0, 1.0)), emptyList(), nowNs = 0L)
        t.onDepthUpdate("EURUSD", listOf(dl(1.08, 1.0)), emptyList(), nowNs = 0L)
        assertEquals(1, t.liveLevelCount("XAUUSD"))
        assertEquals(1, t.liveLevelCount("EURUSD"))
    }
}
