package com.trading.engine3.entry

/**
 * Owner: Decision / Risk Interface (Phase E11)
 *
 * EXPLICIT SCOPE LIMIT (instruction): this is the LAST class in Phase E.
 * It produces INFORMATION for whatever risk-sizing phase comes next — it
 * does NOT compute a lot size, a risk budget percentage, or a layer count.
 * Those remain entirely unimplemented here on purpose.
 */
enum class RecommendedUrgency { LOW, MEDIUM, HIGH }

data class RiskInterfaceInfo(
    val opportunityQuality: Double,   // from OpportunityState.quality
    val entryQuality: Double,         // from EntryQualityScoreResult.score
    val confidence: Double,           // derived, see RiskInterfaceBuilder
    val recommendedUrgency: RecommendedUrgency,
    val zoneStrength: Double,
    val marketState: String           // brief descriptor, e.g. "REPLENISHING support, confluence 0.78, no strong conflict"
)

class RiskInterfaceBuilder {
    fun build(opportunity: OpportunityState, confluence: EntryConfluenceState): RiskInterfaceInfo {
        val confidence = computeConfidence(confluence)
        val urgency = when {
            confluence.hasStrongConflict -> RecommendedUrgency.LOW
            confluence.qualityScore.score >= 0.75 && confluence.qualityScore.minimumEvidenceMet -> RecommendedUrgency.HIGH
            confluence.qualityScore.minimumEvidenceMet -> RecommendedUrgency.MEDIUM
            else -> RecommendedUrgency.LOW
        }
        val marketState = buildString {
            append(confluence.direction).append(" opportunity, ")
            append("confluence=${"%.2f".format(confluence.qualityScore.score)}, ")
            append("confirming=${confluence.confirmingCount}, conflicting=${confluence.conflictingCount}")
            if (confluence.hasStrongConflict) append(", STRONG CONFLICT PRESENT")
        }

        return RiskInterfaceInfo(
            opportunityQuality = opportunity.quality,
            entryQuality = confluence.qualityScore.score,
            confidence = confidence,
            recommendedUrgency = urgency,
            zoneStrength = opportunity.zone?.zoneStrength ?: 0.0,
            marketState = marketState
        )
    }

    /** A simple, explicit, auditable combination — NOT a calibrated confidence model (needs Replay). Penalizes missing evidence and conflict, rewards a high, evidence-backed score. */
    private fun computeConfidence(confluence: EntryConfluenceState): Double {
        val evidenceCompletenessFactor = confluence.items.count { it.category != com.trading.engine3.entry.EvidenceCategory.MISSING }
            .toDouble() / confluence.items.size.coerceAtLeast(1)
        val conflictFactor = confluence.qualityScore.conflictPenaltyApplied
        return (confluence.qualityScore.score * evidenceCompletenessFactor * conflictFactor).coerceIn(0.0, 1.0)
    }
}
