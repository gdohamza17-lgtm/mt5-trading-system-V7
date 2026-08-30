package com.trading.engine2.normalize

/**
 * Owner: Normalization boundary (Engine 2 ingress)
 * Rejects data that's too old to trust — a quote that arrived 800ms late
 * during a fast market is worse than no quote at all, because acting on it
 * means acting on a price that no longer exists.
 *
 * Different streams get different tolerances: quotes/depth must be very
 * fresh (HOT PATH, fast market), while account/position updates can
 * tolerate more slack since they change less often and the cost of a
 * slightly-stale margin figure is lower than a stale price.
 */
class FreshnessGuard(
    private val quoteMaxAgeMs: Long = 250,
    private val depthMaxAgeMs: Long = 250,
    private val criticalMaxAgeMs: Long = 5_000
) {
    fun isFreshQuote(exchangeOrReceivedTs: Long, nowMs: Long): Boolean =
        nowMs - exchangeOrReceivedTs <= quoteMaxAgeMs

    fun isFreshDepth(exchangeOrReceivedTs: Long, nowMs: Long): Boolean =
        nowMs - exchangeOrReceivedTs <= depthMaxAgeMs

    fun isFreshCritical(exchangeOrReceivedTs: Long, nowMs: Long): Boolean =
        nowMs - exchangeOrReceivedTs <= criticalMaxAgeMs
}
