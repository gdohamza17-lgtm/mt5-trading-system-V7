package com.trading.engine3.entry

import com.trading.accountstate.model.TradeDirection

/**
 * Owner: Decision / Entry Confluence (Phase E3-E5)
 *
 * Every evidence source stays a NAMED, TYPED, SEPARATE field — no
 * `rawScore` without a breakdown (same principle carried over from Phase
 * D3's MicrostructureFusionState). [EvidenceItem.category] is what makes
 * disagreement visible instead of averaged away — see E4/[EntryQualityScoreEngine].
 */
enum class EvidenceDirection { BULLISH, BEARISH, NEUTRAL, MISSING }

/**
 * E4 — the four buckets. A component's category is relative to the
 * opportunity's OWN direction: an item pointing the SAME way is
 * CONFIRMING; pointing the OPPOSITE way is CONFLICTING (or INVALIDATING
 * if it's strong enough to be disqualifying on its own — see
 * [EntryQualityScoreEngine.STRONG_CONFLICT_THRESHOLD]); not observed at
 * all is MISSING (never silently treated as neutral/zero).
 */
enum class EvidenceCategory { CONFIRMING, CONFLICTING, MISSING, INVALIDATING }

data class EvidenceItem(
    val name: String,
    val direction: EvidenceDirection,
    val category: EvidenceCategory,
    /** magnitude in whatever native units/[-1,1] scale the source used — kept so a caller can judge strength, not just direction. */
    val magnitude: Double,
    val detail: String
)

data class EntryConfluenceState(
    val symbol: String,
    val direction: TradeDirection,
    /** Full breakdown, ALWAYS all 13 named sources listed in the request — never a subset silently dropped. */
    val items: List<EvidenceItem>,
    val confirmingCount: Int,
    val conflictingCount: Int,
    val missingCount: Int,
    val invalidatingCount: Int,
    /** True if any single conflicting item's magnitude exceeds the strong-conflict threshold — surfaced independently of the score itself (E4: "وجود contradiction مؤثراً بوضوح"). */
    val hasStrongConflict: Boolean,
    val qualityScore: EntryQualityScoreResult
)

/**
 * PROVISIONAL config (explicit instruction, same as every weighted
 * fusion in this codebase since Phase D3): default weights are EQUAL
 * across all named components, precisely because equal weighting makes no
 * claim of relative importance. Any different weighting used later must
 * carry the same "provisional, pending Replay calibration" label this one
 * does.
 */
data class EntryQualityConfig(
    val weights: Map<String, Double> = defaultWeights(),
    /** A conflicting item whose magnitude exceeds this is promoted to INVALIDATING-level influence on the score (not literally recategorized — see [EntryQualityScoreEngine]). Placeholder, needs Replay calibration. */
    val strongConflictThreshold: Double = 0.6,
    /** Minimum number of CONFIRMING items required before a score is considered meaningful at all — below this, [EntryQualityScoreResult.minimumEvidenceMet] is false regardless of the numeric score. Placeholder. */
    val minimumConfirmingEvidence: Int = 4,
    /** Fraction the final score is multiplied down by, per strong conflicting item — a blunt, explicit, auditable penalty rather than folding conflict into the weighted average where it could be diluted away. Placeholder. */
    val strongConflictPenaltyPerItem: Double = 0.35
) {
    companion object {
        fun defaultWeights(): Map<String, Double> {
            val names = listOf(
                "LiquidityZone", "WallReliability", "OFI", "QueueImbalance", "DepthAdjustedOFI",
                "Sweep", "Absorption", "Replenishment", "Flow", "Microprice",
                "PriceResponse", "Freshness", "Regime"
            )
            val w = 1.0 / names.size
            return names.associateWith { w }
        }
    }
}

data class EntryQualityScoreResult(
    val score: Double, // [0,1]
    val breakdown: Map<String, Double>, // per-component contribution actually used this update
    val conflictPenaltyApplied: Double,  // multiplicative factor actually applied (1.0 = no penalty)
    val minimumEvidenceMet: Boolean,
    val componentsUsed: List<String>,   // present this update — missing ones excluded, never zero-filled
    val isProvisional: Boolean = true
)
