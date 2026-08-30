package com.trading.engine2.zones

import java.util.ArrayDeque

/**
 * Owner: Analysis / Replenishment Tracking (Phase C)
 *
 * Per zone bucket, keeps a BOUNDED (see maxRefillsRemembered) history of
 * refill timestamps, and — for the most recent refill — watches what
 * happens next (within [priceResponseWindowNs]) to classify
 * [ReplenishmentPriceResponse]. A zone must reach [persistentRefillThreshold]
 * refills (default 3, placeholder) before [ReplenishmentProfile.isPersistent]
 * is true — one reappearance is explicitly NOT "persistent replenishment".
 *
 * SCORE FORMULA (explicit): refinedScore starts from a count-based term
 * (same shape as Phase B's replenishmentScore: count capped and
 * normalized), then applies a response-dependent multiplier —
 * REJECTION x1.3, REPEATED_CONSUMPTION x1.1, CONTINUATION x0.6, PENDING x1.0
 * — reflecting the instruction that a rejection can matter MORE than a
 * bare refill, while a refill immediately followed by the level breaking
 * anyway (CONTINUATION) should count for LESS, not the same, as one that
 * held. Result is clamped to [0,1]. These multipliers are placeholders
 * like every other weight in this codebase pending real replay data.
 */
class ReplenishmentTracker(
    private val persistentRefillThreshold: Int = 3,
    private val priceResponseWindowNs: Long = 3_000_000_000L, // placeholder, 3s
    private val maxRefillsRemembered: Int = 10,
    private val maxTrackedZones: Int = 200
) {
    private data class RefillRecord(
        val refillTimestamps: ArrayDeque<Long> = ArrayDeque(),
        var watchingSinceNs: Long? = null,
        var lastPriceResponse: ReplenishmentPriceResponse = ReplenishmentPriceResponse.PENDING,
        var lastSeenNs: Long = 0L
    )

    private val records = LinkedHashMap<String, RefillRecord>()

    /**
     * Call once per zone per update. [justReplenished] should be true only
     * on the update where the zone's status is REPLENISHING (Phase B
     * signal) — that's what starts/extends the refill history. Every call
     * (replenished or not) lets an in-progress watch observe the zone's
     * current status to classify the outcome.
     */
    fun onZoneUpdate(zone: LiquidityZone, justReplenished: Boolean, nowNs: Long): ReplenishmentProfile? {
        val zoneId = "${zone.symbol}:${zone.side}:${zone.lowerPrice}"
        val record = records.getOrPut(zoneId) { RefillRecord() }
        record.lastSeenNs = nowNs
        enforceMemoryBound()

        if (justReplenished) {
            record.refillTimestamps.addLast(nowNs)
            while (record.refillTimestamps.size > maxRefillsRemembered) record.refillTimestamps.removeFirst()
            record.watchingSinceNs = nowNs
            record.lastPriceResponse = ReplenishmentPriceResponse.PENDING
        } else {
            val watchStart = record.watchingSinceNs
            if (watchStart != null) {
                when (zone.status) {
                    ZoneStatus.SWEPT, ZoneStatus.INVALIDATED -> {
                        record.lastPriceResponse = ReplenishmentPriceResponse.CONTINUATION
                        record.watchingSinceNs = null
                    }
                    ZoneStatus.ABSORBING, ZoneStatus.WEAKENING, ZoneStatus.CANCELLED -> {
                        record.lastPriceResponse = ReplenishmentPriceResponse.REPEATED_CONSUMPTION
                        record.watchingSinceNs = null
                    }
                    else -> {
                        if (nowNs - watchStart >= priceResponseWindowNs) {
                            // Held through the whole window without being consumed or crossed again -> rejection.
                            record.lastPriceResponse = ReplenishmentPriceResponse.REJECTION
                            record.watchingSinceNs = null
                        }
                        // else: still within the window, still PENDING — no change yet.
                    }
                }
            }
        }

        if (record.refillTimestamps.isEmpty()) return null // never replenished — nothing to report

        val refillCount = record.refillTimestamps.size
        val isPersistent = refillCount >= persistentRefillThreshold
        val avgInterval = if (refillCount >= 2) {
            val ts = record.refillTimestamps.toList()
            val gaps = (1 until ts.size).map { ts[it] - ts[it - 1] }
            gaps.sum() / gaps.size
        } else null

        val countTerm = (refillCount.toDouble() / persistentRefillThreshold).coerceIn(0.0, 1.0)
        val multiplier = when (record.lastPriceResponse) {
            ReplenishmentPriceResponse.REJECTION -> 1.3
            ReplenishmentPriceResponse.REPEATED_CONSUMPTION -> 1.1
            ReplenishmentPriceResponse.CONTINUATION -> 0.6
            ReplenishmentPriceResponse.PENDING -> 1.0
        }
        val refinedScore = (countTerm * multiplier).coerceIn(0.0, 1.0)

        return ReplenishmentProfile(
            refillCount = refillCount, isPersistent = isPersistent,
            avgIntervalBetweenRefillsNs = avgInterval, lastPriceResponse = record.lastPriceResponse,
            refinedScore = refinedScore
        )
    }

    private fun enforceMemoryBound() {
        if (records.size <= maxTrackedZones) return
        val excess = records.size - maxTrackedZones
        records.entries.sortedBy { it.value.lastSeenNs }.take(excess).forEach { records.remove(it.key) }
    }

    fun trackedZoneCount(): Int = records.size
}
