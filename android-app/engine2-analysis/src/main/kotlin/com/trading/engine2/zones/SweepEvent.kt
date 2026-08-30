package com.trading.engine2.zones

/**
 * Owner: Analysis / Sweep Detection (Phase C)
 *
 * HONESTY CONSTRAINT (explicit instruction): a volume decrease across
 * several levels is never, by itself, proof of a sweep. cTrader's depth
 * feed cannot distinguish "price traded through these levels" from
 * "several unrelated cancellations happened to occur close together in
 * price and time". Every field here is either directly OBSERVED (prices,
 * durations, level counts) or explicitly labeled as such — there is no
 * field that asserts certainty about *why* volume changed.
 */
enum class SweepDirection {
    /** Best bid falling — consuming BID-side zones from the top down. */
    DOWN,
    /** Best ask rising — consuming ASK-side zones from the bottom up. */
    UP
}

enum class SweepOutcome {
    /**
     * Price traversed the levels AND stayed beyond them for the
     * follow-through window — see [SweepEvent.followThrough].
     */
    SUCCESSFUL,
    /**
     * Levels were depleted and price initially displaced, but price
     * retraced back into (or through most of) the traversed range during
     * the follow-through window — the displacement did not hold.
     */
    FAILED
}

data class SweepEvent(
    val symbol: String,
    val direction: SweepDirection,
    val firstPrice: Double,   // price boundary where the candidate sweep was first detected
    val lastPrice: Double,    // furthest price boundary reached during the candidate window
    val levelsTraversed: Int, // count of distinct zone buckets that went SWEPT within this candidate
    /**
     * Sum of the OBSERVED volume decrease across all traversed zones. Named
     * "Observed", not "Consumed" — this is what disappeared from the book,
     * not a claim that it was necessarily executed against.
     */
    val volumeObservedChanged: Double,
    val durationNs: Long,      // from first traversed zone to the end of the follow-through window
    val priceDisplacement: Double, // signed: negative for DOWN, positive for UP
    /**
     * True only if price stayed beyond the traversed range through the
     * entire follow-through window (see SweepDetector.followThroughWindowNs)
     * — a stronger confirmation than just "outcome == SUCCESSFUL", which
     * only requires NOT retracing past the failure threshold.
     */
    val followThrough: Boolean,
    val outcome: SweepOutcome,
    /** How far price retraced back into the traversed range, as a fraction of total displacement — 0.0 = no retrace, 1.0 = fully retraced. Kept on the event so a caller can see *how close* a SUCCESSFUL call was, not just the binary outcome. */
    val retraceRatio: Double
)
