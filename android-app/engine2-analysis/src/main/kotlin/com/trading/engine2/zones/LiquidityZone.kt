package com.trading.engine2.zones

import com.trading.engine2.depth.PriceLevelTracker

/**
 * Owner: Analysis / Liquidity Zones (Phase B, V3 Microstructure Enhancement)
 *
 * A zone is a cluster of ADJACENT price levels on one side of the book,
 * described over time — NOT a trading signal. Nothing in this file or
 * [LiquidityZoneEngine]/[WallClassifier] produces BUY/SELL. Engine 3's
 * (future, Phase E) EntryConfluenceEngine is the only place a trading
 * decision may consider this data.
 */
enum class ZoneStatus {
    /** Present, no notable recent behavior in either direction. */
    ACTIVE,
    /** Net volume trending down over the recent window, but not yet depleted. */
    WEAKENING,
    /** Volume left the zone recently WITHOUT price moving through/past it — the zone "absorbed" pressure. */
    ABSORBING,
    /** Volume increased after a preceding decrease — the zone is being rebuilt. */
    REPLENISHING,
    /**
     * Volume dropped sharply AND price moved through/past the zone within a
     * short window around that drop — a zone-level signal only (this is NOT
     * the full cross-level SweepDetector planned for Phase C, which will
     * report direction/levelsTraversed/duration/followThrough across
     * multiple zones/levels at once — this is a narrower, single-zone
     * precursor signal).
     */
    SWEPT,
    /**
     * Volume dropped to near-zero WITHOUT price ever reaching the zone.
     * This is the "cancellation-like behavior" case — see
     * [WallClassifier]/[LiquidityZone.unreliabilityHint] for why this is
     * never asserted as proven spoofing.
     */
    CANCELLED,
    /** Price has moved through/past the zone's range — no longer forward-relevant regardless of remaining volume. */
    INVALIDATED
}

/** Zone-level analogue of "did price react when volume left this zone" — computed only from best bid/ask trajectory, nothing invented. */
enum class PriceResponse {
    NONE,               // no notable volume change this update, nothing to evaluate
    PRICE_MOVED_THROUGH, // volume dropped and price crossed the zone around the same time
    PRICE_STALLED_NEARBY // volume dropped meaningfully but price did NOT reach/cross the zone
}

data class LiquidityZone(
    val symbol: String,
    val side: PriceLevelTracker.Side,
    val lowerPrice: Double,
    val upperPrice: Double,
    val totalVolume: Double,     // == currentVolume — kept as its own field to match the requested schema explicitly
    val peakVolume: Double,      // highest currentVolume observed since this zone slot was created (see engine kdoc on peak decay)
    val currentVolume: Double,
    val ageNs: Long,
    val persistenceNs: Long,     // time since currentVolume last changed meaningfully
    val depletionScore: Double,      // [0,1] = 1 - (currentVolume / peakVolume), 0 if peakVolume==0
    val replenishmentScore: Double,  // [0,1], replenishmentCount capped and normalized — see engine kdoc for exact formula
    val distanceToMarket: Double,    // signed price units; >0 = zone not yet reached, <0 = market has passed it
    val priceResponse: PriceResponse,
    /**
     * Phase D territory (Flow integration) — always NOT_EVALUATED in Phase B
     * because no FlowState is wired into this engine yet. Present in the
     * schema now (as requested) rather than omitted, but never fabricated.
     */
    val flowResponse: FlowResponseHint,
    val strength: Double,   // [0,1] — see engine kdoc for the explicit, non-black-box formula
    val status: ZoneStatus,
    /**
     * Wall classification is a SEPARATE, optional enrichment — a zone can
     * exist and be fully described without ever being classified as a wall.
     * Null until [WallClassifier] has evaluated it (Phase B wires this
     * additively in LiquidityZoneEngine's output, same pattern as Phase A's
     * DomEngine+PriceLevelTracker wiring).
     */
    val wall: WallAssessment? = null,
    /**
     * Phase C addition: signed volume delta for THIS update only
     * (currentVolume - previousVolume), 0.0 on the update a zone is
     * created. Exposed so SweepDetector/AbsorptionDetector don't each have
     * to re-derive it — same number LiquidityZoneEngine already computes
     * internally to run its own state machine.
     */
    val volumeChangeThisUpdate: Double = 0.0,
    /**
     * Phase C addition: the most recent [SweepEvent] that involved this
     * zone (as one of its traversed levels), if any, kept for a short
     * bounded window — NOT a live, ever-growing log. Null means either no
     * sweep has touched this zone recently, or evidence isn't wired in
     * (same "null means not yet evaluated OR not applicable" convention as
     * [wall]).
     */
    val sweepEvidence: SweepEvent? = null,
    /**
     * Phase C addition: the most recent [AbsorptionEvent] for this zone, if
     * the observed volume-change/price-displacement pattern qualified as an
     * absorption candidate. Carries [AbsorptionEvent.confidence] rather than
     * a boolean — see AbsorptionDetector kdoc.
     */
    val absorptionEvidence: AbsorptionEvent? = null,
    /**
     * Phase C addition: refined replenishment history — refill count,
     * intervals, and (critically) what price DID after each refill, not
     * just that a refill happened. Supersedes reading [replenishmentScore]
     * alone for anything beyond a coarse magnitude hint.
     */
    val replenishmentProfile: ReplenishmentProfile? = null
)

enum class FlowResponseHint { NOT_EVALUATED }

enum class WallType { PERSISTENT, TEMPORARY, DISAPPEARING, REPLENISHING, UNCLASSIFIED }

/**
 * NEVER call this "spoof detection". cTrader's depth data cannot prove WHY
 * volume left a level/zone (cancelled by the placer vs actually traded
 * through). [unreliabilityHint] / [cancellationLikeBehavior] describe an
 * OBSERVED PATTERN (big, short-lived, vanished before price arrived) —
 * they are behavioral hints for a human or a later confluence model to
 * weigh, never a factual claim about intent.
 */
data class WallAssessment(
    val type: WallType,
    val reliabilityScore: Double,       // [0,1] — see WallClassifier kdoc for the formula, not a black box
    val cancellationLikeBehavior: Boolean, // true if this wall vanished (CANCELLED) before price ever reached it
    val unreliabilityHint: Double       // [0,1], separate from reliabilityScore — see WallClassifier kdoc
)
