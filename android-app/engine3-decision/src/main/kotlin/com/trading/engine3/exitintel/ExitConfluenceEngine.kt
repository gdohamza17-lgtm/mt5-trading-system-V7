package com.trading.engine3.exitintel

/**
 * Owner: Decision / Exit Confluence (Phase G3)
 *
 * Per explicit instruction: never a single flag → exit. Every exit-relevant
 * source gets its own named, severity-graded item — the same breakdown
 * discipline as Phase E's EntryConfluenceState, mirrored for the exit side.
 */
enum class ExitEvidenceSeverity { OK, LOW, MEDIUM, HIGH }

data class ExitEvidenceItem(val name: String, val severity: ExitEvidenceSeverity, val detail: String)

data class ExitConfluenceState(
    val basketId: String,
    val items: List<ExitEvidenceItem>,
    /** [0,1], higher = stronger case to exit. NOT the inverse of EntryQuality — computed independently from exit-specific evidence. */
    val exitQuality: Double,
    val dominantReasons: List<String> // names of items at HIGH severity, surfaced explicitly so a log/caller never has to dig through the full breakdown to see WHY
)

data class ExitConfluenceInputs(
    val thesisHealthResult: ThesisHealthResult,
    val currentSpread: Double,
    val maxAcceptableSpread: Double,
    val liquidityFailureDetected: Boolean, // e.g. from Phase C's zone status turning CANCELLED/SWEPT against the position
    val staleData: Boolean
)

class ExitConfluenceEngine {

    fun evaluate(inputs: ExitConfluenceInputs): ExitConfluenceState {
        val items = ArrayList<ExitEvidenceItem>()

        for (signal in inputs.thesisHealthResult.signals) {
            items += ExitEvidenceItem(mapSignalName(signal.name), mapSeverity(signal.severity), signal.detail)
        }

        items += ExitEvidenceItem("Spread",
            if (inputs.currentSpread > inputs.maxAcceptableSpread) ExitEvidenceSeverity.HIGH else ExitEvidenceSeverity.OK,
            "spread=${inputs.currentSpread}, max=${inputs.maxAcceptableSpread}")

        items += ExitEvidenceItem("LiquidityFailure",
            if (inputs.liquidityFailureDetected) ExitEvidenceSeverity.HIGH else ExitEvidenceSeverity.OK,
            if (inputs.liquidityFailureDetected) "supporting zone failed" else "zone structure intact")

        items += ExitEvidenceItem("StaleData",
            if (inputs.staleData) ExitEvidenceSeverity.HIGH else ExitEvidenceSeverity.OK,
            if (inputs.staleData) "market data considered stale" else "data fresh")

        val exitQuality = computeExitQuality(items)
        val dominant = items.filter { it.severity == ExitEvidenceSeverity.HIGH }.map { it.name }

        return ExitConfluenceState(inputs.thesisHealthResult.basketId, items, exitQuality, dominant)
    }

    private fun mapSignalName(name: String): String = when (name) {
        "ofi_reversal" -> "OFIReversal"
        "flow_decay_or_reversal" -> "FlowDecay"
        "microprice_reversal" -> "MicropriceReversal"
        "adverse_absorption" -> "AdverseAbsorption"
        "loss_of_zone_support" -> "ZoneSupport"
        "sudden_reversal" -> "SuddenReversal"
        "gradual_weakening" -> "GradualWeakening"
        "strong_contradictory_evidence" -> "ContradictoryEvidence"
        "loss_of_confirming_evidence" -> "ConfirmingEvidenceLoss"
        "liquidity_deterioration" -> "LiquidityDeterioration"
        else -> name
    }

    private fun mapSeverity(s: DegradationSeverity): ExitEvidenceSeverity = when (s) {
        DegradationSeverity.NONE -> ExitEvidenceSeverity.OK
        DegradationSeverity.MILD -> ExitEvidenceSeverity.LOW
        DegradationSeverity.MODERATE -> ExitEvidenceSeverity.MEDIUM
        DegradationSeverity.SEVERE -> ExitEvidenceSeverity.HIGH
    }

    /** Explicit, auditable: OK=0, LOW=0.3, MEDIUM=0.6, HIGH=1.0 per item, averaged. Provisional — same as every scoring formula since Phase D3. */
    private fun computeExitQuality(items: List<ExitEvidenceItem>): Double {
        if (items.isEmpty()) return 0.0
        val values = items.map {
            when (it.severity) {
                ExitEvidenceSeverity.OK -> 0.0
                ExitEvidenceSeverity.LOW -> 0.3
                ExitEvidenceSeverity.MEDIUM -> 0.6
                ExitEvidenceSeverity.HIGH -> 1.0
            }
        }
        return values.average().coerceIn(0.0, 1.0)
    }
}
