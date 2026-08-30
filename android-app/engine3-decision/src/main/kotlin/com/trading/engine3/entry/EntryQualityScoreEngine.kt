package com.trading.engine3.entry

import com.trading.accountstate.model.TradeDirection

/**
 * Owner: Decision / Entry Confluence (Phase E)
 *
 * Input: one [EvidenceSnapshot] per update (already-computed values pulled
 * straight from Engine 2's outputs — this class does NOT recompute
 * anything Engine 2 already produced, per E14's performance requirement).
 * Output: [EntryConfluenceState] with full breakdown + a provisional score
 * that CANNOT hide a strong conflict (E4/E5).
 */
data class EvidenceSnapshot(
    val liquidityZoneConfirmed: Boolean? = null,      // null = missing (no relevant zone this update)
    val wallReliability: Double? = null,               // [0,1], null = no wall classified
    val ofi: Double? = null,                           // [-1,1]
    val queueImbalance: Double? = null,                // [-1,1]
    val depthAdjustedOfi: Double? = null,               // [-1,1]
    val sweepOutcome: String? = null,                   // "CONFIRMED_WITH_DIRECTION" / "FAILED_OPPOSITE" / null — see EntryConfluenceEngine for interpretation
    /**
     * The direction this Sweep evidence IMPLIES for the opportunity — NOT
     * the raw direction of the sweep attempt itself. A FAILED sell-side
     * sweep (price tried to push down through support and failed) implies
     * BUY here, not SELL. Translating "what happened" into "what it
     * implies" is the CALLER's responsibility (e.g. whatever maps
     * LiquidityZone.sweepEvidence into this snapshot) — this class only
     * ever compares the implied direction against the opportunity's own
     * direction. Named explicitly `sweepImpliedDirection` (not just
     * `sweepDirection`) after this exact ambiguity caused a wrong test
     * case during Phase E's own test-writing — see the Phase E report.
     */
    val sweepImpliedDirection: TradeDirection? = null,
    val absorptionDirection: TradeDirection? = null,    // direction the absorption implies held (null = no absorption evidence)
    val absorptionConfidence: Double? = null,
    val replenishmentLevel: String? = null,             // "NONE"/"LOW"/"MODERATE"/"HIGH", null = no zone
    val replenishmentDirection: TradeDirection? = null,
    val flowNetPressure: Double? = null,                // [-1,1]
    val micropriceBias: Double? = null,                 // [-1,1]
    val priceResponseConfirmed: Boolean? = null,         // did price actually react as implied, null = not evaluated
    val freshnessValid: Boolean? = null,                 // null = unknown
    val regimeValid: Boolean? = null                     // e.g. not in an excluded regime; null = unknown
)

class EntryQualityScoreEngine(private val config: EntryQualityConfig = EntryQualityConfig()) {

    companion object {
        /**
         * The exact sign-agreement primitive classifySigned already used,
         * extracted verbatim (zero behavior change) so it can be reused
         * elsewhere -- e.g. CompositionRoot's microstructureAligned gate
         * -- instead of duplicating this rule a second time.
         */
        fun signAgreesWithDirection(value: Double, directionSign: Double): Boolean =
            kotlin.math.sign(value) == directionSign
    }

    fun evaluate(symbol: String, direction: TradeDirection, evidence: EvidenceSnapshot): EntryConfluenceState {
        val items = buildItems(direction, evidence)

        val confirming = items.count { it.category == EvidenceCategory.CONFIRMING }
        val conflicting = items.count { it.category == EvidenceCategory.CONFLICTING }
        val missing = items.count { it.category == EvidenceCategory.MISSING }
        val invalidating = items.count { it.category == EvidenceCategory.INVALIDATING }
        val hasStrongConflict = items.any {
            it.category == EvidenceCategory.CONFLICTING && kotlin.math.abs(it.magnitude) >= config.strongConflictThreshold
        }

        val score = computeScore(items, confirming, hasStrongConflict)

        return EntryConfluenceState(
            symbol = symbol, direction = direction, items = items,
            confirmingCount = confirming, conflictingCount = conflicting,
            missingCount = missing, invalidatingCount = invalidating,
            hasStrongConflict = hasStrongConflict, qualityScore = score
        )
    }

    private fun buildItems(direction: TradeDirection, e: EvidenceSnapshot): List<EvidenceItem> {
        val sign = if (direction == TradeDirection.BUY) 1.0 else -1.0
        val items = ArrayList<EvidenceItem>()

        items += classify("LiquidityZone", e.liquidityZoneConfirmed?.let { if (it) sign else 0.0 }, direction,
            detail = if (e.liquidityZoneConfirmed == true) "zone confirms direction" else if (e.liquidityZoneConfirmed == false) "zone does not confirm" else "no relevant zone")

        items += classify("WallReliability", e.wallReliability, direction,
            magnitudeOverride = e.wallReliability, // reliability itself isn't directional; treat presence as confirming when high, neutral/missing otherwise
            detail = "wall reliability score")

        items += classifySigned("OFI", e.ofi, sign, "order flow imbalance")
        items += classifySigned("QueueImbalance", e.queueImbalance, sign, "top-of-book queue imbalance")
        items += classifySigned("DepthAdjustedOFI", e.depthAdjustedOfi, sign, "depth-adjusted OFI")
        items += classifySigned("Flow", e.flowNetPressure, sign, "tick-rule inferred flow pressure")
        items += classifySigned("Microprice", e.micropriceBias, sign, "microprice deviation bias")

        items += classifyDirectional("Sweep", e.sweepImpliedDirection, direction, e.sweepOutcome ?: "no sweep evidence")
        items += classifyDirectional("Absorption", e.absorptionDirection, direction,
            e.absorptionConfidence?.let { "confidence=$it" } ?: "no absorption evidence",
            magnitude = e.absorptionConfidence)
        items += classifyDirectional("Replenishment", e.replenishmentDirection, direction, e.replenishmentLevel ?: "no replenishment evidence")

        items += classifyBoolean("PriceResponse", e.priceResponseConfirmed, "price reacted as implied")
        items += classifyBoolean("Freshness", e.freshnessValid, "market data freshness")
        items += classifyBoolean("Regime", e.regimeValid, "market regime permits entry")

        return items
    }

    private fun classify(name: String, signedValue: Double?, direction: TradeDirection, magnitudeOverride: Double? = null, detail: String): EvidenceItem {
        if (signedValue == null) return EvidenceItem(name, EvidenceDirection.MISSING, EvidenceCategory.MISSING, 0.0, detail)
        val evidenceDirection = if (signedValue > 0.0) EvidenceDirection.BULLISH else if (signedValue < 0.0) EvidenceDirection.BEARISH else EvidenceDirection.NEUTRAL
        val agrees = (evidenceDirection == EvidenceDirection.BULLISH && direction == TradeDirection.BUY) ||
            (evidenceDirection == EvidenceDirection.BEARISH && direction == TradeDirection.SELL)
        val category = when {
            evidenceDirection == EvidenceDirection.NEUTRAL -> EvidenceCategory.MISSING
            agrees -> EvidenceCategory.CONFIRMING
            else -> EvidenceCategory.CONFLICTING
        }
        return EvidenceItem(name, evidenceDirection, category, magnitudeOverride ?: signedValue, detail)
    }

    private fun classifySigned(name: String, value: Double?, directionSign: Double, detail: String): EvidenceItem {
        if (value == null) return EvidenceItem(name, EvidenceDirection.MISSING, EvidenceCategory.MISSING, 0.0, detail)
        val evidenceDirection = if (value > 0.0) EvidenceDirection.BULLISH else if (value < 0.0) EvidenceDirection.BEARISH else EvidenceDirection.NEUTRAL
        val agrees = signAgreesWithDirection(value, directionSign)
        val category = when {
            value == 0.0 -> EvidenceCategory.MISSING
            agrees -> EvidenceCategory.CONFIRMING
            else -> EvidenceCategory.CONFLICTING
        }
        return EvidenceItem(name, evidenceDirection, category, value, detail)
    }

    private fun classifyDirectional(name: String, impliedDirection: TradeDirection?, opportunityDirection: TradeDirection, detail: String, magnitude: Double? = null): EvidenceItem {
        if (impliedDirection == null) return EvidenceItem(name, EvidenceDirection.MISSING, EvidenceCategory.MISSING, 0.0, detail)
        val evidenceDirection = if (impliedDirection == TradeDirection.BUY) EvidenceDirection.BULLISH else EvidenceDirection.BEARISH
        val category = if (impliedDirection == opportunityDirection) EvidenceCategory.CONFIRMING else EvidenceCategory.CONFLICTING
        return EvidenceItem(name, evidenceDirection, category, magnitude ?: 1.0, detail)
    }

    private fun classifyBoolean(name: String, value: Boolean?, detail: String): EvidenceItem {
        if (value == null) return EvidenceItem(name, EvidenceDirection.MISSING, EvidenceCategory.MISSING, 0.0, detail)
        // Booleans like Freshness/Regime aren't "bullish/bearish" — false is
        // treated as INVALIDATING (they gate entry entirely, not just lean
        // against it), true as CONFIRMING.
        val category = if (value) EvidenceCategory.CONFIRMING else EvidenceCategory.INVALIDATING
        return EvidenceItem(name, EvidenceDirection.NEUTRAL, category, if (value) 1.0 else -1.0, detail)
    }

    private fun computeScore(items: List<EvidenceItem>, confirmingCount: Int, hasStrongConflict: Boolean): EntryQualityScoreResult {
        val available = items.filter { it.category != EvidenceCategory.MISSING }
        if (available.isEmpty()) {
            return EntryQualityScoreResult(0.0, emptyMap(), 1.0, false, emptyList())
        }

        val availableWeightSum = available.sumOf { config.weights[it.name] ?: 0.0 }
        val breakdown = LinkedHashMap<String, Double>()
        var weightedSum = 0.0
        for (item in available) {
            val w = config.weights[item.name] ?: 0.0
            // Confirming/invalidating contribute their magnitude sign-correctly;
            // conflicting items contribute NEGATIVELY (they are evidence AGAINST
            // this direction) rather than being averaged in as if they were mild
            // support — this is what keeps a strong conflict from being diluted
            // into invisibility by several weak confirmations.
            val contribution = when (item.category) {
                EvidenceCategory.CONFIRMING -> kotlin.math.abs(item.magnitude)
                EvidenceCategory.CONFLICTING -> -kotlin.math.abs(item.magnitude)
                EvidenceCategory.INVALIDATING -> -1.0
                EvidenceCategory.MISSING -> 0.0
            }
            breakdown[item.name] = w * contribution
            weightedSum += w * contribution
        }
        val rawScore = if (availableWeightSum > 0.0) (weightedSum / availableWeightSum) else 0.0
        val normalizedScore = ((rawScore + 1.0) / 2.0).coerceIn(0.0, 1.0) // map [-1,1] -> [0,1]

        val strongConflictCount = items.count { it.category == EvidenceCategory.CONFLICTING && kotlin.math.abs(it.magnitude) >= config.strongConflictThreshold }
        val conflictPenalty = Math.pow(1.0 - config.strongConflictPenaltyPerItem, strongConflictCount.toDouble()).coerceIn(0.0, 1.0)
        val finalScore = (normalizedScore * conflictPenalty).coerceIn(0.0, 1.0)

        val minimumEvidenceMet = confirmingCount >= config.minimumConfirmingEvidence

        return EntryQualityScoreResult(
            score = finalScore, breakdown = breakdown, conflictPenaltyApplied = conflictPenalty,
            minimumEvidenceMet = minimumEvidenceMet, componentsUsed = available.map { it.name }
        )
    }
}
