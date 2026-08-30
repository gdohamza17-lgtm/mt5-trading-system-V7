package com.trading.engine2.zones

import com.trading.engine2.depth.PriceLevelTracker
import java.util.ArrayDeque
import kotlin.math.abs

/**
 * Owner: Analysis / Absorption Detection (Phase C)
 *
 * Watches each zone's OWN rolling (volume, bestPrice, time) history —
 * bounded to [historyWindowSize] samples, same convention as every other
 * engine's rolling window — and asks: over this window, did a meaningful
 * amount of volume disappear from this zone while the relevant best price
 * barely moved? That is the absorption signature. The inverse (volume
 * disappeared AND price moved a lot) is normal directional consumption,
 * NOT absorption, and this detector must say so by emitting nothing
 * (returning null), not by emitting a low-confidence event — a "weak
 * event" and "not this pattern at all" are different claims, and
 * conflating them would make the [confidence] field misleading for the
 * strong-displacement case specifically (test scenario 6).
 *
 * CONFIDENCE FORMULA (explicit, not a black box):
 *   displacementPerVolume = abs(priceDisplacement) / observedVolumeChange
 *   - if displacementPerVolume >= strongDisplacementPerVolumeThreshold:
 *       NOT absorption at all -> return null (test 6)
 *   - if displacementPerVolume <= weakDisplacementPerVolumeThreshold:
 *       baseConfidence = 1 - displacementPerVolume/weakDisplacementPerVolumeThreshold  (closer to 0 displacement -> closer to 1)
 *   - otherwise (ambiguous middle zone):
 *       baseConfidence = 0.5 * (strong - displacementPerVolume) / (strong - weak), capped low
 *   - REPEAT BOOST: this zone bucket's own recent candidate count (bounded,
 *     capped at repeatBoostCap) adds up to +0.3 to confidence — a pattern
 *     that recurs is more convincing than one instance (test 8), but the
 *     cap keeps repetition from alone driving confidence to 1.0 regardless
 *     of how weak each individual instance was.
 *
 * NOISE FLOOR (test 9): if observedVolumeChange < minVolumeForConsideration
 * OR the window's elapsed duration < minDurationNs, returns null outright
 * — a brief, tiny fluctuation is not evidence of anything.
 */
class AbsorptionDetector(
    private val historyWindowSize: Int = 5,
    private val minVolumeForConsideration: Double,
    private val minDurationNs: Long,
    private val strongDisplacementPerVolumeThreshold: Double,
    private val weakDisplacementPerVolumeThreshold: Double,
    private val repeatBoostCap: Int = 3,
    private val repeatBoostPerRepeat: Double = 0.1,
    private val maxTrackedZones: Int = 200 // memory bound — see kdoc on enforceMemoryBound
) {
    private data class Sample(val nowNs: Long, val volume: Double, val bestPrice: Double)
    private data class ZoneRecord(val history: ArrayDeque<Sample> = ArrayDeque(), var repeatCount: Int = 0, var lastSeenNs: Long = 0L)

    private val records = LinkedHashMap<String, ZoneRecord>() // key = zoneId ("symbol:side:bucketPrice")

    /** Call once per zone per update (typically iterated over LiquidityZoneEngine's output). Returns null if no absorption-candidate pattern applies right now. */
    fun onZoneUpdate(zone: LiquidityZone, nowNs: Long): AbsorptionEvent? {
        val zoneId = zoneId(zone)
        val record = records.getOrPut(zoneId) { ZoneRecord() }
        record.lastSeenNs = nowNs
        record.history.addLast(Sample(nowNs, zone.currentVolume, currentBestPrice(zone)))
        while (record.history.size > historyWindowSize) record.history.removeFirst()
        enforceMemoryBound()

        if (record.history.size < 2) return null

        val first = record.history.first()
        val last = record.history.last()
        val observedVolumeChange = (first.volume - last.volume).let { if (it > 0.0) it else return null } // only decreases are candidates
        val durationNs = last.nowNs - first.nowNs
        if (observedVolumeChange < minVolumeForConsideration || durationNs < minDurationNs) return null

        val priceDisplacement = last.bestPrice - first.bestPrice
        val displacementPerVolume = abs(priceDisplacement) / observedVolumeChange

        if (displacementPerVolume >= strongDisplacementPerVolumeThreshold) return null // real directional move, not absorption

        val baseConfidence = if (displacementPerVolume <= weakDisplacementPerVolumeThreshold) {
            (1.0 - displacementPerVolume / weakDisplacementPerVolumeThreshold).coerceIn(0.0, 1.0)
        } else {
            val span = strongDisplacementPerVolumeThreshold - weakDisplacementPerVolumeThreshold
            (0.5 * (strongDisplacementPerVolumeThreshold - displacementPerVolume) / span).coerceIn(0.0, 0.5)
        }

        record.repeatCount = (record.repeatCount + 1).coerceAtMost(repeatBoostCap)
        val boost = record.repeatCount * repeatBoostPerRepeat
        val confidence = (baseConfidence + boost).coerceIn(0.0, 1.0)

        return AbsorptionEvent(
            symbol = zone.symbol, side = zone.side,
            observedVolumeChange = observedVolumeChange, priceDisplacement = priceDisplacement,
            durationNs = durationNs, displacementPerVolume = displacementPerVolume,
            confidence = confidence, zoneId = zoneId
        )
    }

    private fun currentBestPrice(zone: LiquidityZone): Double =
        // The zone doesn't carry bestPrice directly; distanceToMarket does
        // (see LiquidityZoneEngine.emitZone) — reconstruct bestPrice from it
        // rather than requiring a redundant parameter on every call.
        when (zone.side) {
            PriceLevelTracker.Side.BID -> zone.upperPrice + zone.distanceToMarket
            PriceLevelTracker.Side.ASK -> zone.lowerPrice - zone.distanceToMarket
        }

    private fun zoneId(zone: LiquidityZone): String = "${zone.symbol}:${zone.side}:${zone.lowerPrice}"

    /** Memory bound: evict the least-recently-seen zone records beyond the cap — same defense-in-depth pattern as PriceLevelTracker/LiquidityZoneEngine. */
    private fun enforceMemoryBound() {
        if (records.size <= maxTrackedZones) return
        val excess = records.size - maxTrackedZones
        records.entries
            .sortedBy { it.value.lastSeenNs }
            .take(excess)
            .forEach { records.remove(it.key) }
    }

    fun trackedZoneCount(): Int = records.size
}
