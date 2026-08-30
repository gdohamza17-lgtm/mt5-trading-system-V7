package com.trading.engine2.zones

/**
 * Owner: Analysis / Replenishment Tracking (Phase C)
 *
 * Refines Phase B's simple [LiquidityZone.replenishmentScore] (a bare
 * refill count, capped/normalized) into a richer picture: HOW MANY times,
 * HOW OFTEN, and — the part a bare count can't tell you — what price DID
 * after each refill. A refill followed by rejection (price moves away) is
 * a very different signal from a refill followed by continuation (price
 * pushes through anyway) or repeated re-consumption (an ongoing contest at
 * that level) — treating all three the same would throw away the most
 * useful part of the observation.
 */
enum class ReplenishmentPriceResponse {
    /** A refill just happened; not enough time/data yet to classify what price did afterward. */
    PENDING,
    /** Price moved away from the zone after the refill and didn't return — the refill "held". */
    REJECTION,
    /** The zone was crossed (swept/invalidated) shortly after refilling — the refill did not stop the move. */
    CONTINUATION,
    /** The zone was meaningfully consumed again shortly after refilling, without a full crossing — an ongoing back-and-forth. */
    REPEATED_CONSUMPTION
}

data class ReplenishmentProfile(
    val refillCount: Int,
    /** true once refillCount reaches the tracker's persistentRefillThreshold — a single reappearance is NOT persistent replenishment. */
    val isPersistent: Boolean,
    /** null if fewer than 2 refills have been observed (no interval to average yet). */
    val avgIntervalBetweenRefillsNs: Long?,
    val lastPriceResponse: ReplenishmentPriceResponse,
    /**
     * A refined score, distinct from the bare Phase B replenishmentScore —
     * factors in [lastPriceResponse] (REJECTION scores higher than
     * CONTINUATION for "this level matters", by explicit instruction that a
     * rejection can be more significant than a bare reappearance) alongside
     * count/persistence. See ReplenishmentTracker kdoc for the exact
     * formula.
     */
    val refinedScore: Double
)
