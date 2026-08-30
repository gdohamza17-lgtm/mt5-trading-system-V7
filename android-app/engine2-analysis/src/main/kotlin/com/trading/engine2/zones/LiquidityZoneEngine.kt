package com.trading.engine2.zones

import com.trading.engine2.depth.PriceLevelTracker
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max

/**
 * Owner: Analysis / Liquidity Zones (Phase B)
 *
 * Turns [PriceLevelTracker]'s per-price-level history into ZONES — clusters
 * of adjacent price levels described over time. This engine DESCRIBES the
 * book; it makes no trading decision (no BUY/SELL, no "should I enter"
 * logic anywhere in this file — per explicit instruction, that only ever
 * happens later, in Engine 3's EntryConfluenceEngine, Phase E).
 *
 * ZONE IDENTITY (a deliberate, documented design choice): a zone is
 * identified by a fixed PRICE BUCKET — `bucketIndex = floor(price /
 * zoneWidth)` — not by dynamic clustering of whatever levels happen to be
 * present right now. This trades a small amount of flexibility (a level
 * near a bucket edge could, in principle, jump buckets if price shifts by
 * a hair) for something much more valuable for Phase B's purpose: STABLE
 * identity across updates, which is what makes age/persistence/peakVolume/
 * replenishmentCount/status-transitions meaningful and testable at all. A
 * fully dynamic clustering algorithm (recompute cluster boundaries fresh
 * every update) would need its own identity-matching heuristic between
 * successive updates' clusters anyway — bucketing gets that for free.
 *
 * ZONE WIDTH is a placeholder constructor parameter, not a validated
 * constant — like every other threshold in this codebase introduced ahead
 * of real replay data (see MicrostructureEngine.ScoreWeights,
 * DomEngine.REPLENISH_THRESHOLD, etc.), it must be tuned per-symbol once
 * real data exists (and, per the Phase A ContractSpecs findings, could
 * eventually be derived from ProtoOASymbol.digits/pipPosition rather than
 * hand-picked — that wiring is not built yet).
 *
 * STATE MACHINE — evaluated in this fixed priority order every update a
 * zone bucket has (or recently had) volume:
 *   1. Price crossed through/past the zone this update:
 *        - if volume ALSO just dropped sharply around the same time -> SWEPT
 *        - otherwise -> INVALIDATED
 *      (zone record is retired immediately after emitting this snapshot —
 *      see "RETIREMENT" below)
 *   2. Volume just became near-zero (was meaningfully present last update,
 *      isn't now) AND price has NOT crossed -> CANCELLED (cancellation-like:
 *      it disappeared before price ever got there)
 *   3. Volume increased meaningfully after a preceding decrease -> REPLENISHING
 *   4. A single-update sharp volume decrease (not a gradual trend) with no
 *      price movement toward/through the zone -> ABSORBING
 *   5. Gradual net decline over the recent rolling window, not yet
 *      near-zero -> WEAKENING
 *   6. Otherwise -> ACTIVE
 *
 * RETIREMENT (memory bound, requirement #8): a zone record is deleted
 * outright the update it goes INVALIDATED/SWEPT (price already passed it —
 * no longer forward-relevant, keeping it would only cost memory for no
 * analytical value), or after sitting at near-zero volume for longer than
 * [emptyRetirementHorizonNs] (a CANCELLED zone that never refills). A hard
 * cap [maxZonesPerSymbolSide] additionally evicts the least-recently-changed
 * zone if ever exceeded, exactly mirroring PriceLevelTracker's own bound —
 * same rationale: defense-in-depth, not expected to trigger in normal use
 * given zoneWidth bucketing already keeps the live zone count small and
 * bounded by the (already-bounded) input level count.
 */
class LiquidityZoneEngine(
    private val zoneWidth: Double,
    private val historyWindowSize: Int = 5,
    private val nearZeroRatio: Double = 0.05,
    private val sharpDropRatioSingleUpdate: Double = 0.4,
    private val weakeningRatioOverWindow: Double = 0.2,
    private val strengthPersistenceReferenceNs: Long = 30L * 1_000_000_000L,
    private val replenishmentScoreCap: Int = 5,
    private val emptyRetirementHorizonNs: Long = 5L * 60 * 1_000_000_000L,
    private val maxZonesPerSymbolSide: Int = 20
) {
    private data class ZoneKey(val symbol: String, val side: PriceLevelTracker.Side, val bucketIndex: Long)

    private class ZoneRecord(
        val bucketIndex: Long,
        var currentVolume: Double,
        var peakVolume: Double,
        val firstSeenAtNs: Long,
        var lastChangedAtNs: Long,
        var replenishmentCount: Int,
        var lastDirectionWasDecrease: Boolean,
        val volumeHistory: ArrayDeque<Double>,
        var emptySinceNs: Long?
    )

    private val zones = LinkedHashMap<ZoneKey, ZoneRecord>()

    /**
     * Call once per DepthUpdate, alongside DomEngine/LiquidityEngine (same
     * cadence). [priceLevelTracker] must already have processed this same
     * update (call this AFTER DomEngine.onDepthUpdate if it owns the
     * tracker) so [PriceLevelTracker.snapshotAll] reflects current state.
     */
    fun onDepthUpdate(
        symbol: String,
        priceLevelTracker: PriceLevelTracker,
        bestBid: Double,
        bestAsk: Double,
        nowNs: Long
    ): List<LiquidityZone> {
        val levels = priceLevelTracker.snapshotAll(symbol, nowNs)
        val bidZones = buildSide(symbol, PriceLevelTracker.Side.BID, levels, bestBid, nowNs)
        val askZones = buildSide(symbol, PriceLevelTracker.Side.ASK, levels, bestAsk, nowNs)
        enforceMemoryBound(symbol, PriceLevelTracker.Side.BID)
        enforceMemoryBound(symbol, PriceLevelTracker.Side.ASK)
        return bidZones + askZones
    }

    private fun buildSide(
        symbol: String,
        side: PriceLevelTracker.Side,
        allLevels: List<PriceLevelTracker.PriceLevelSnapshot>,
        bestPrice: Double,
        nowNs: Long
    ): List<LiquidityZone> {
        val levelsThisSide = allLevels.filter { it.side == side }
        val volumeByBucket: Map<Long, Double> = levelsThisSide
            .groupingBy { bucketOf(it.price) }
            .fold(0.0) { acc, l -> acc + l.currentVolume }

        // Every bucket that currently has volume, OR has a live (possibly
        // just-emptied) record from a prior update, needs evaluating this
        // update — the latter is how CANCELLED/WEAKENING-to-empty and
        // retirement get detected even on the update where volume hits 0.
        val bucketsToEvaluate: Set<Long> = volumeByBucket.keys +
            zones.keys.filter { it.symbol == symbol && it.side == side }.map { it.bucketIndex }

        val out = ArrayList<LiquidityZone>()
        val toRetire = ArrayList<ZoneKey>()

        for (bucketIndex in bucketsToEvaluate) {
            val newVolume = volumeByBucket[bucketIndex] ?: 0.0
            val key = ZoneKey(symbol, side, bucketIndex)
            val existing = zones[key]

            if (existing == null) {
                if (newVolume <= 0.0) continue // nothing to create a record for
                val record = ZoneRecord(
                    bucketIndex = bucketIndex, currentVolume = newVolume, peakVolume = newVolume,
                    firstSeenAtNs = nowNs, lastChangedAtNs = nowNs, replenishmentCount = 0,
                    lastDirectionWasDecrease = false, volumeHistory = ArrayDeque(), emptySinceNs = null
                )
                record.volumeHistory.addLast(newVolume)
                zones[key] = record
                out += emitZone(symbol, side, bucketIndex, record, ZoneStatus.ACTIVE, PriceResponse.NONE, bestPrice, nowNs, volumeChangeThisUpdate = newVolume)
                continue
            }

            val previousVolume = existing.currentVolume
            val lowerPrice = bucketIndex * zoneWidth
            val upperPrice = (bucketIndex + 1) * zoneWidth
            val crossed = hasCrossed(side, lowerPrice, upperPrice, bestPrice)

            existing.currentVolume = newVolume
            existing.peakVolume = max(existing.peakVolume, newVolume)
            if (newVolume != previousVolume) existing.lastChangedAtNs = nowNs
            existing.volumeHistory.addLast(newVolume)
            while (existing.volumeHistory.size > historyWindowSize) existing.volumeHistory.removeFirst()

            val peakRef = max(existing.peakVolume, EPSILON)
            val wasNearZero = previousVolume <= nearZeroRatio * peakRef
            val isNearZero = newVolume <= nearZeroRatio * peakRef
            val justBecameNearZero = isNearZero && !wasNearZero
            val singleUpdateDrop = (previousVolume - newVolume) / peakRef
            val isIncreaseAfterDecrease = newVolume > previousVolume && existing.lastDirectionWasDecrease

            val status: ZoneStatus
            val priceResponse: PriceResponse

            if (crossed) {
                status = if (justBecameNearZero || singleUpdateDrop >= sharpDropRatioSingleUpdate) ZoneStatus.SWEPT else ZoneStatus.INVALIDATED
                priceResponse = PriceResponse.PRICE_MOVED_THROUGH
                toRetire += key // price already passed this zone — no longer forward-relevant, free it
            } else if (justBecameNearZero) {
                status = ZoneStatus.CANCELLED
                priceResponse = PriceResponse.PRICE_STALLED_NEARBY
                existing.emptySinceNs = nowNs
            } else if (isIncreaseAfterDecrease) {
                status = ZoneStatus.REPLENISHING
                existing.replenishmentCount++
                existing.emptySinceNs = null
                priceResponse = PriceResponse.NONE
            } else if (!isNearZero && singleUpdateDrop >= sharpDropRatioSingleUpdate) {
                status = ZoneStatus.ABSORBING
                priceResponse = PriceResponse.PRICE_STALLED_NEARBY
            } else if (isTrendingDown(existing.volumeHistory, peakRef)) {
                status = ZoneStatus.WEAKENING
                priceResponse = if (newVolume < previousVolume) PriceResponse.PRICE_STALLED_NEARBY else PriceResponse.NONE
            } else {
                status = ZoneStatus.ACTIVE
                priceResponse = PriceResponse.NONE
                existing.emptySinceNs = null
            }

            existing.lastDirectionWasDecrease = newVolume < previousVolume

            // Retirement of long-empty (CANCELLED and never refilled) zones —
            // evaluated even when this update didn't just transition to
            // CANCELLED, so a zone doesn't linger forever at near-zero.
            val emptySince = existing.emptySinceNs
            if (emptySince != null && isNearZero && (nowNs - emptySince) > emptyRetirementHorizonNs) {
                toRetire += key
            }

            out += emitZone(symbol, side, bucketIndex, existing, status, priceResponse, bestPrice, nowNs, volumeChangeThisUpdate = newVolume - previousVolume)
        }

        toRetire.forEach { zones.remove(it) }
        return out
    }

    private fun emitZone(
        symbol: String,
        side: PriceLevelTracker.Side,
        bucketIndex: Long,
        record: ZoneRecord,
        status: ZoneStatus,
        priceResponse: PriceResponse,
        bestPrice: Double,
        nowNs: Long,
        volumeChangeThisUpdate: Double
    ): LiquidityZone {
        val lowerPrice = bucketIndex * zoneWidth
        val upperPrice = (bucketIndex + 1) * zoneWidth
        val peakRef = max(record.peakVolume, EPSILON)
        val depletionScore = (1.0 - record.currentVolume / peakRef).coerceIn(0.0, 1.0)
        val replenishmentScore = (record.replenishmentCount.toDouble() / replenishmentScoreCap).coerceIn(0.0, 1.0)
        val persistenceNs = nowNs - record.lastChangedAtNs
        val ageNs = nowNs - record.firstSeenAtNs
        val distanceToMarket = when (side) {
            PriceLevelTracker.Side.BID -> bestPrice - upperPrice
            PriceLevelTracker.Side.ASK -> lowerPrice - bestPrice
        }
        val persistenceFactor = (persistenceNs.toDouble() / strengthPersistenceReferenceNs).coerceIn(0.0, 1.0)
        val volumeFactor = (record.currentVolume / peakRef).coerceIn(0.0, 1.0)
        // Explicit, documented formula — NOT a validated/black-box weighting
        // (same caveat as MicrostructureEngine.ScoreWeights): a zone is
        // "strong" if it still holds most of its peak volume AND has been
        // stable for a while, weighted 60/40 toward current volume vs
        // persistence. Revisit with real replay data.
        val strength = (0.6 * volumeFactor + 0.4 * persistenceFactor).coerceIn(0.0, 1.0)

        return LiquidityZone(
            symbol = symbol, side = side, lowerPrice = lowerPrice, upperPrice = upperPrice,
            totalVolume = record.currentVolume, peakVolume = record.peakVolume, currentVolume = record.currentVolume,
            ageNs = ageNs, persistenceNs = persistenceNs,
            depletionScore = depletionScore, replenishmentScore = replenishmentScore,
            distanceToMarket = distanceToMarket, priceResponse = priceResponse,
            flowResponse = FlowResponseHint.NOT_EVALUATED, strength = strength, status = status,
            volumeChangeThisUpdate = volumeChangeThisUpdate
        )
    }

    private fun hasCrossed(side: PriceLevelTracker.Side, lowerPrice: Double, upperPrice: Double, bestPrice: Double): Boolean =
        when (side) {
            PriceLevelTracker.Side.BID -> bestPrice < lowerPrice
            PriceLevelTracker.Side.ASK -> bestPrice > upperPrice
        }

    /**
     * A zone is "trending down" only if the recent window is a genuine,
     * roughly-monotonic decline (each step non-increasing) AND the net drop
     * over the window is meaningful — NOT just "oldest vs newest value in
     * the window", which was an earlier, buggy version of this check: a
     * dip-then-recovery (e.g. 10 -> 6 -> 8 -> 8, which already replenished
     * back up) would wrongly compare the original 10 against the latest 8
     * and call that "weakening" even though the zone had already stabilized
     * after replenishing. Caught by PriceLevelTrackerTest-style state-
     * transition testing (Phase B test suite, case "2c") — see Phase B
     * report for how this was found.
     */
    private fun isTrendingDown(history: ArrayDeque<Double>, peakRef: Double): Boolean {
        if (history.size < 2) return false
        val values = history.toList()
        val isNonIncreasing = (1 until values.size).all { values[it] <= values[it - 1] }
        if (!isNonIncreasing) return false
        val first = values.first()
        val last = values.last()
        return (first - last) / peakRef >= weakeningRatioOverWindow
    }

    private fun bucketOf(price: Double): Long = floor(price / zoneWidth).toLong()

    private fun enforceMemoryBound(symbol: String, side: PriceLevelTracker.Side) {
        val keysForSide = zones.keys.filter { it.symbol == symbol && it.side == side }
        if (keysForSide.size <= maxZonesPerSymbolSide) return
        val excess = keysForSide.size - maxZonesPerSymbolSide
        keysForSide
            .sortedBy { zones[it]?.lastChangedAtNs ?: 0L }
            .take(excess)
            .forEach { zones.remove(it) }
    }

    /** For tests/inspection: how many zone records this engine currently holds for a symbol (both sides). */
    fun liveZoneCount(symbol: String): Int = zones.keys.count { it.symbol == symbol }

    companion object {
        private const val EPSILON = 1e-9
    }
}
