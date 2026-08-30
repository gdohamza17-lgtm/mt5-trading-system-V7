package com.trading.engine2.zones

import com.trading.engine2.depth.PriceLevelTracker
import kotlin.math.abs
import kotlin.math.floor

/**
 * Owner: Analysis / Sweep Detection (Phase C)
 *
 * Builds on [LiquidityZoneEngine]'s per-zone [ZoneStatus.SWEPT] signal
 * (Phase B, single-zone) to detect a genuine MULTI-level sweep: several
 * ADJACENT zones on the same side going SWEPT within a short window, with
 * price actually displacing through them and — critically — STAYING there
 * for a follow-through window, rather than snapping back.
 *
 * WHY THIS ISN'T JUST "COUNT THE SWEPT ZONES": per explicit instruction,
 * several levels changing is never on its own proof of a sweep. This
 * detector requires ALL of:
 *  1. >= [minLevelsForSweep] zones, on the SAME side, in STRICTLY ADJACENT
 *     price buckets (bucket index moving monotonically in the sweep
 *     direction — a scattered set of unrelated zones emptying across the
 *     book, e.g. from a depth reset, will not satisfy this).
 *  2. All within [maxSweepWindowNs] of each other (a slow, unrelated
 *     depletion spread over minutes does not qualify — test scenario 3).
 *  3. A minimum actual price displacement ([minPriceDisplacementForSweep])
 *     — guards against a very small zoneWidth producing "many adjacent
 *     buckets swept" for a genuinely tiny, insignificant move.
 *  4. A follow-through check: AFTER the last zone in the candidate goes
 *     SWEPT, price is watched for [followThroughWindowNs]. If it retraces
 *     back into the traversed range by >= [retraceFailureRatio] of the
 *     total displacement, the event is FAILED, not SUCCESSFUL — this is
 *     what correctly separates a genuine breakout from a stop-run/rejection
 *     (explicit test scenario 2).
 *
 * DEFENSIVE, NOT PRIMARY, DATA-QUALITY GUARD: this class also drops any
 * update whose `nowNs` is not strictly greater than the last one seen for
 * that symbol (stale/duplicate/out-of-order). Primary responsibility for
 * that filtering belongs upstream (Engine1/2's existing FreshnessGuard/
 * SequenceTracker, confirmed present by the earlier forensic audit) — this
 * is a cheap backstop, not a replacement for that.
 */
class SweepDetector(
    private val zoneWidth: Double, // MUST match the LiquidityZoneEngine instance feeding this detector
    private val maxSweepWindowNs: Long = 2_000_000_000L,       // placeholder, 2s
    private val followThroughWindowNs: Long = 3_000_000_000L,  // placeholder, 3s
    private val minLevelsForSweep: Int = 2,
    private val retraceFailureRatio: Double = 0.5,
    private val minPriceDisplacementForSweep: Double = 0.0 // placeholder; 0.0 = no extra floor beyond zoneWidth*minLevels
) {
    private data class Candidate(
        val symbol: String,
        val direction: SweepDirection,
        val zonesTraversed: MutableList<LiquidityZone>,
        val startNs: Long,
        var lastZoneEventNs: Long,
        var lastBucketIndex: Long,
        var watchingSinceNs: Long? = null,
        var extremePriceDuringWatch: Double = Double.NaN // furthest DOWN (min) or furthest UP (max) price seen
    )

    private val candidates = HashMap<Pair<String, SweepDirection>, Candidate>()
    private val lastSeenNs = HashMap<String, Long>()

    /** Call once per DepthUpdate, after LiquidityZoneEngine has produced this update's [zones]. */
    fun onUpdate(symbol: String, zones: List<LiquidityZone>, bestBid: Double, bestAsk: Double, nowNs: Long): List<SweepEvent> {
        val last = lastSeenNs[symbol]
        if (last != null && nowNs <= last) return emptyList() // stale/duplicate/out-of-order — defensive backstop only
        lastSeenNs[symbol] = nowNs

        val finalized = ArrayList<SweepEvent>()

        // Track the extreme (furthest-displaced) price for EVERY live
        // candidate of this symbol on EVERY call, starting from candidate
        // creation — NOT only once the "watching" phase begins. Real bug
        // found during Phase C testing (scenario 2, a failed-sweep case
        // where price retraced DURING the accumulation window, before
        // watching even started): the original version only began tracking
        // the extreme once watching began, so any retrace that happened
        // earlier was invisible — retraceRatio came out 0.0 for a case that
        // should have been a clear FAILED sweep. Fixed here and in the
        // Python port together.
        for ((_, candidate) in candidates) {
            if (candidate.symbol != symbol) continue
            val currentPrice = if (candidate.direction == SweepDirection.DOWN) bestBid else bestAsk
            candidate.extremePriceDuringWatch = if (candidate.extremePriceDuringWatch.isNaN()) {
                currentPrice
            } else if (candidate.direction == SweepDirection.DOWN) {
                minOf(candidate.extremePriceDuringWatch, currentPrice)
            } else {
                maxOf(candidate.extremePriceDuringWatch, currentPrice)
            }
        }

        // 1) Feed newly-SWEPT zones into candidates (start new or extend existing).
        // MUST process them in traversal order (bucket index descending for DOWN,
        // ascending for UP) — LiquidityZoneEngine's internal bucket iteration is
        // NOT guaranteed ordered (it comes from a Set union), so a multi-level
        // burst sweep (several zones going SWEPT in the SAME update — a
        // legitimate fast-sweep signature, not an edge case to special-case
        // away) could otherwise get chained in the wrong order and silently
        // fragment into multiple 1-2 level candidates instead of one real
        // multi-level one. Caught by this exact scenario during Phase C
        // testing (scenario 1, a 3-level same-update sweep) — see Phase C
        // report.
        val sweptZonesThisUpdate = zones.filter { it.status == ZoneStatus.SWEPT }
        val sortedByDirection = sweptZonesThisUpdate.sortedWith(compareBy(
            { if (it.side == PriceLevelTracker.Side.BID) -it.lowerPrice else it.lowerPrice }
        ))
        for (zone in sortedByDirection) {
            val direction = if (zone.side == PriceLevelTracker.Side.BID) SweepDirection.DOWN else SweepDirection.UP
            val bucketIndex = floor(zone.lowerPrice / zoneWidth).let {
                // recover the exact bucket index robustly regardless of floating rounding
                Math.round(zone.lowerPrice / zoneWidth)
            }
            val key = symbol to direction
            val existing = candidates[key]

            if (existing == null) {
                candidates[key] = Candidate(
                    symbol = symbol, direction = direction,
                    zonesTraversed = mutableListOf(zone),
                    startNs = nowNs, lastZoneEventNs = nowNs, lastBucketIndex = bucketIndex
                )
            } else {
                val expectedNextBucket = if (direction == SweepDirection.DOWN) existing.lastBucketIndex - 1 else existing.lastBucketIndex + 1
                val withinWindow = (nowNs - existing.lastZoneEventNs) <= maxSweepWindowNs
                val alreadyWatching = existing.watchingSinceNs != null
                if (!alreadyWatching && withinWindow && bucketIndex == expectedNextBucket) {
                    existing.zonesTraversed.add(zone)
                    existing.lastZoneEventNs = nowNs
                    existing.lastBucketIndex = bucketIndex
                } else if (!alreadyWatching && !withinWindow) {
                    // Too much time passed since the last traversed zone — finalize
                    // (or discard, if it never reached the minimum) and start fresh.
                    finalizeOrDiscard(existing, bestBid, bestAsk, nowNs)?.let { finalized.add(it) }
                    candidates[key] = Candidate(
                        symbol = symbol, direction = direction,
                        zonesTraversed = mutableListOf(zone),
                        startNs = nowNs, lastZoneEventNs = nowNs, lastBucketIndex = bucketIndex
                    )
                }
                // else: non-adjacent bucket while still accumulating, or already
                // watching -> ignore this particular zone for this candidate
                // (it belongs to a different, unrelated part of the book).
            }
        }

        // 2) Transition accumulating candidates whose window has lapsed into
        // "watching" phase (extreme price is already tracked continuously
        // above — this step now only flips the phase).
        for ((key, candidate) in candidates) {
            if (candidate.symbol != symbol) continue
            if (candidate.watchingSinceNs == null && (nowNs - candidate.lastZoneEventNs) > maxSweepWindowNs) {
                candidate.watchingSinceNs = nowNs
            }
        }

        // 3) Finalize watching candidates whose watch window is done.
        val toRemove = ArrayList<Pair<String, SweepDirection>>()
        for ((key, candidate) in candidates) {
            if (candidate.symbol != symbol) continue
            val watchStart = candidate.watchingSinceNs ?: continue
            val currentPrice = if (candidate.direction == SweepDirection.DOWN) bestBid else bestAsk

            if (nowNs - watchStart >= followThroughWindowNs) {
                finalizeCandidate(candidate, currentPrice, nowNs)?.let { finalized.add(it) }
                toRemove.add(key)
            }
        }
        toRemove.forEach { candidates.remove(it) }

        return finalized
    }

    /** Called when a candidate's accumulation window lapses without ever entering the watch phase (e.g. immediately below minLevels — just discard, no event). */
    private fun finalizeOrDiscard(candidate: Candidate, bestBid: Double, bestAsk: Double, nowNs: Long): SweepEvent? {
        if (candidate.zonesTraversed.size < minLevelsForSweep) return null
        val currentPrice = if (candidate.direction == SweepDirection.DOWN) bestBid else bestAsk
        return finalizeCandidate(candidate, currentPrice, nowNs)
    }

    private fun finalizeCandidate(candidate: Candidate, currentPriceAtEnd: Double, nowNs: Long): SweepEvent? {
        if (candidate.zonesTraversed.size < minLevelsForSweep) return null

        val first = candidate.zonesTraversed.first()
        val last = candidate.zonesTraversed.last()
        val firstPrice = if (candidate.direction == SweepDirection.DOWN) first.upperPrice else first.lowerPrice
        val lastPrice = if (candidate.direction == SweepDirection.DOWN) last.lowerPrice else last.upperPrice
        val totalDisplacement = abs(firstPrice - lastPrice)
        if (totalDisplacement < minPriceDisplacementForSweep) return null

        val volumeObservedChanged = candidate.zonesTraversed.sumOf { abs(it.volumeChangeThisUpdate).let { v -> if (v > 0.0) v else it.currentVolume } }
        val extreme = if (candidate.extremePriceDuringWatch.isNaN()) lastPrice else candidate.extremePriceDuringWatch
        val furthestDisplacement = abs(firstPrice - extreme)
        val retrace = abs(extreme - currentPriceAtEnd)
        val retraceRatio = if (furthestDisplacement > 0.0) (retrace / furthestDisplacement).coerceIn(0.0, 1.0) else 0.0

        val outcome = if (retraceRatio >= retraceFailureRatio) SweepOutcome.FAILED else SweepOutcome.SUCCESSFUL
        val followThrough = retraceRatio < FOLLOW_THROUGH_STRONG_RATIO

        val signedDisplacement = if (candidate.direction == SweepDirection.DOWN) -furthestDisplacement else furthestDisplacement

        return SweepEvent(
            symbol = candidate.symbol, direction = candidate.direction,
            firstPrice = firstPrice, lastPrice = extreme,
            levelsTraversed = candidate.zonesTraversed.size,
            volumeObservedChanged = volumeObservedChanged,
            durationNs = nowNs - candidate.startNs,
            priceDisplacement = signedDisplacement,
            followThrough = followThrough,
            outcome = outcome,
            retraceRatio = retraceRatio
        )
    }

    companion object {
        private const val FOLLOW_THROUGH_STRONG_RATIO = 0.2
    }
}
