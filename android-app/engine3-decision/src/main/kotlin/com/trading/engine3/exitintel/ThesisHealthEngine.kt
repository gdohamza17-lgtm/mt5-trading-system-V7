package com.trading.engine3.exitintel

import com.trading.engine3.entry.EntryConfluenceState
import com.trading.engine3.entry.EvidenceCategory

/**
 * Owner: Decision / Thesis Health (Phase G1-G2)
 *
 * ADDITIVE, SEPARATE FROM `ExitEngine.kt` (untouched since before Phase A —
 * that class's invalidation-only logic still exists and still works
 * exactly as before; this package sits ALONGSIDE it as a richer layer, not
 * a replacement).
 *
 * CORE PRINCIPLE (explicit instruction): a trade that started with
 * EntryQuality=0.90 is NOT assumed to still be 0.90 — [ThesisHealth] is
 * computed FRESH every update from CURRENT evidence, using the exact same
 * [EntryQualityScoreEngine] machinery from Phase E (re-evaluated with
 * live evidence instead of the frozen entry snapshot), then compared
 * against the frozen origin quality to detect degradation.
 */
enum class DegradationSeverity { NONE, MILD, MODERATE, SEVERE }

data class DegradationSignal(val name: String, val severity: DegradationSeverity, val detail: String)

data class ThesisHealthResult(
    val basketId: String,
    /** [0,1] — current confluence quality, recomputed from LIVE evidence. Distinct from the frozen entryQualityAtOrigin. */
    val thesisHealth: Double,
    val entryQualityAtOrigin: Double,
    /** Positive = health improved since origin, negative = degraded. */
    val healthDelta: Double,
    val signals: List<DegradationSignal>,
    val overallSeverity: DegradationSeverity,
    val currentConfluence: EntryConfluenceState
)

class ThesisHealthEngine {

    /**
     * [currentConfluence] must already be freshly evaluated by
     * [com.trading.engine3.entry.EntryQualityScoreEngine] against LIVE
     * evidence (this class doesn't call it itself — same
     * separation-of-concerns discipline used throughout: this class
     * INTERPRETS a confluence result, it doesn't produce one).
     */
    fun evaluate(basketId: String, entryQualityAtOrigin: Double, currentConfluence: EntryConfluenceState): ThesisHealthResult {
        val thesisHealth = currentConfluence.qualityScore.score
        val delta = thesisHealth - entryQualityAtOrigin

        val signals = buildSignals(entryQualityAtOrigin, currentConfluence, delta)
        val overallSeverity = signals.maxOfOrNull { it.severity } ?: DegradationSeverity.NONE

        return ThesisHealthResult(
            basketId = basketId, thesisHealth = thesisHealth, entryQualityAtOrigin = entryQualityAtOrigin,
            healthDelta = delta, signals = signals, overallSeverity = overallSeverity, currentConfluence = currentConfluence
        )
    }

    private fun buildSignals(originQuality: Double, confluence: EntryConfluenceState, delta: Double): List<DegradationSignal> {
        val signals = ArrayList<DegradationSignal>()

        // gradual weakening -- delta is negative but modest
        if (delta < -0.05 && delta >= -0.20) {
            signals += DegradationSignal("gradual_weakening", DegradationSeverity.MILD, "quality dropped by ${"%.2f".format(-delta)} from origin")
        }
        // sudden reversal -- delta is sharply negative
        if (delta < -0.20) {
            signals += DegradationSignal("sudden_reversal", DegradationSeverity.SEVERE, "quality dropped sharply by ${"%.2f".format(-delta)} from origin")
        }

        // loss of confirming evidence -- fewer confirming items than a healthy minimum
        if (confluence.confirmingCount < LOW_CONFIRMING_THRESHOLD) {
            signals += DegradationSignal("loss_of_confirming_evidence", DegradationSeverity.MODERATE, "only ${confluence.confirmingCount} confirming items remain")
        }

        // emergence of strong contradictory evidence
        if (confluence.hasStrongConflict) {
            signals += DegradationSignal("strong_contradictory_evidence", DegradationSeverity.SEVERE, "hasStrongConflict=true, conflicting=${confluence.conflictingCount}")
        }

        // per-source signals, read directly from the confluence breakdown --
        // liquidity/flow/OFI/microprice/absorption/zone-support all already
        // exist as named items (Phase E's EvidenceItem list) so this class
        // doesn't need to recompute anything Engine 2/3 already produced.
        confluence.items.firstOrNull { it.name == "Flow" }?.let {
            if (it.category == EvidenceCategory.CONFLICTING) signals += DegradationSignal("flow_decay_or_reversal", DegradationSeverity.MODERATE, it.detail)
        }
        confluence.items.firstOrNull { it.name == "OFI" }?.let {
            if (it.category == EvidenceCategory.CONFLICTING) signals += DegradationSignal("ofi_reversal", DegradationSeverity.MODERATE, it.detail)
        }
        confluence.items.firstOrNull { it.name == "Microprice" }?.let {
            if (it.category == EvidenceCategory.CONFLICTING) signals += DegradationSignal("microprice_reversal", DegradationSeverity.MILD, it.detail)
        }
        confluence.items.firstOrNull { it.name == "Absorption" }?.let {
            if (it.category == EvidenceCategory.CONFLICTING) signals += DegradationSignal("adverse_absorption", DegradationSeverity.MODERATE, it.detail)
        }
        confluence.items.firstOrNull { it.name == "LiquidityZone" }?.let {
            if (it.category != EvidenceCategory.CONFIRMING) signals += DegradationSignal("loss_of_zone_support", DegradationSeverity.MODERATE, it.detail)
        }
        confluence.items.firstOrNull { it.name == "WallReliability" }?.let {
            if (it.category == EvidenceCategory.MISSING) signals += DegradationSignal("liquidity_deterioration", DegradationSeverity.MILD, "wall no longer classified as reliable")
        }

        return signals
    }

    companion object {
        private const val LOW_CONFIRMING_THRESHOLD = 3
    }
}
