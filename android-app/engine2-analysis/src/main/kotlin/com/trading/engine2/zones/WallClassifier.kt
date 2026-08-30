package com.trading.engine2.zones

/**
 * Owner: Analysis / Wall Intelligence (Phase B)
 *
 * A pure classifier: given a [LiquidityZone] (already computed by
 * [LiquidityZoneEngine]), decides whether it's "wall-worthy" at all (size
 * threshold) and, if so, what TYPE of wall behavior it has shown and how
 * reliable that makes it — SIZE ALONE NEVER DECIDES RELIABILITY, per
 * explicit instruction. A big zone that vanished before price arrived
 * scores LOW; a smaller zone that has proven itself stable/refilled scores
 * higher relative to its own size class.
 *
 * NEVER asserts "spoofing" as fact — cTrader's depth feed cannot
 * distinguish an order being cancelled from it being fully executed
 * against by a trade this system doesn't see the far side of. Every field
 * here is phrased as an observed PATTERN ([cancellationLikeBehavior],
 * [WallAssessment.unreliabilityHint]) rather than a claim about intent.
 *
 * Deliberately stateless / a pure function of one [LiquidityZone] — all the
 * history it needs (age, persistence, peak vs current volume,
 * replenishmentScore, status) is already carried on the zone itself by
 * [LiquidityZoneEngine]. This keeps wall classification trivially testable
 * and keeps [LiquidityZoneEngine] from having to know wall concepts exist
 * (single responsibility, matches the existing codebase's separation
 * between DomEngine/LiquidityEngine/FlowEngine as independent describers).
 */
class WallClassifier(
    /** Placeholder threshold, like every other size cutoff in this codebase — a zone's peakVolume must reach this to be considered "wall-worthy" at all. Must be tuned per-symbol from real data. */
    private val wallMinPeakVolume: Double,
    /** Placeholder — a wall younger than this (monotonic ns) cannot yet be called PERSISTENT, regardless of how solid it looks so far; it's still TEMPORARY (unproven) until it survives this long. */
    private val persistentAgeThresholdNs: Long = 15L * 1_000_000_000L
) {

    /** Returns null if the zone's peak volume never reached wall-worthy size — not every zone is a "wall". */
    fun classify(zone: LiquidityZone): WallAssessment? {
        if (zone.peakVolume < wallMinPeakVolume) return null

        val sizeFactor = (zone.peakVolume / wallMinPeakVolume).coerceIn(0.0, 3.0) / 3.0 // saturates at 3x the minimum
        val ageFactor = (zone.ageNs.toDouble() / persistentAgeThresholdNs).coerceIn(0.0, 1.0)
        val replenishmentFactor = zone.replenishmentScore

        return when (zone.status) {
            ZoneStatus.CANCELLED -> {
                // Scenario B: big + vanished before price ever arrived.
                // Explicitly the case the instruction warns must NOT get
                // treated like a solid wall just because it was large.
                WallAssessment(
                    type = WallType.DISAPPEARING,
                    reliabilityScore = (0.10 * sizeFactor).coerceIn(0.0, 1.0), // heavily discounted regardless of size
                    cancellationLikeBehavior = true,
                    unreliabilityHint = (0.6 + 0.4 * sizeFactor).coerceIn(0.0, 1.0) // bigger + still vanished = stronger hint
                )
            }
            ZoneStatus.SWEPT -> {
                // Scenario D: fully consumed AND price moved through it —
                // genuine consumption, not cancellation-like. It proved real
                // (someone had to trade through it), but it's gone now, so
                // it cannot be called reliable going FORWARD either.
                WallAssessment(
                    type = WallType.DISAPPEARING,
                    reliabilityScore = (0.4 * sizeFactor + 0.1 * ageFactor).coerceIn(0.0, 1.0),
                    cancellationLikeBehavior = false,
                    unreliabilityHint = 0.15 // low — it disappeared via real consumption, not a cancellation pattern
                )
            }
            ZoneStatus.REPLENISHING -> {
                // Scenario C: consumed then refilled, repeatedly — a real
                // pattern of standing interest, not a one-shot print.
                WallAssessment(
                    type = WallType.REPLENISHING,
                    reliabilityScore = (0.3 * sizeFactor + 0.3 * ageFactor + 0.4 * replenishmentFactor).coerceIn(0.0, 1.0),
                    cancellationLikeBehavior = false,
                    unreliabilityHint = 0.1
                )
            }
            ZoneStatus.ACTIVE, ZoneStatus.ABSORBING -> {
                // Scenario A (ACTIVE, old+persistent) and Scenario E
                // (ABSORBING — volume left without proportional price
                // movement, a commonly-cited signature of real standing
                // liquidity, though not provable as such from this data
                // alone) both land here; age is what separates
                // PERSISTENT from TEMPORARY.
                val type = if (zone.ageNs >= persistentAgeThresholdNs) WallType.PERSISTENT else WallType.TEMPORARY
                val absorbingBonus = if (zone.status == ZoneStatus.ABSORBING) 0.1 else 0.0
                WallAssessment(
                    type = type,
                    reliabilityScore = (0.35 * sizeFactor + 0.45 * ageFactor + 0.10 * replenishmentFactor + absorbingBonus).coerceIn(0.0, 1.0),
                    cancellationLikeBehavior = false,
                    unreliabilityHint = 0.0
                )
            }
            ZoneStatus.WEAKENING -> {
                // Still present, but trending down — not yet disappeared, so
                // not scored as harshly as CANCELLED, but not treated as
                // solid either. Type stays whatever age would otherwise say,
                // reliability is pulled down.
                val type = if (zone.ageNs >= persistentAgeThresholdNs) WallType.PERSISTENT else WallType.TEMPORARY
                WallAssessment(
                    type = type,
                    reliabilityScore = (0.25 * sizeFactor + 0.25 * ageFactor).coerceIn(0.0, 1.0),
                    cancellationLikeBehavior = false,
                    unreliabilityHint = 0.3 * zone.depletionScore
                )
            }
            ZoneStatus.INVALIDATED -> {
                // Price already passed it; not forward-relevant, but not a
                // cancellation pattern either (it may still have had volume
                // when passed — see LiquidityZoneEngine's crossed/SWEPT
                // split for the case where it also emptied sharply).
                WallAssessment(
                    type = WallType.UNCLASSIFIED,
                    reliabilityScore = 0.0,
                    cancellationLikeBehavior = false,
                    unreliabilityHint = 0.0
                )
            }
        }
    }
}
