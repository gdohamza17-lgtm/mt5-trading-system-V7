package com.trading.engine3.entry

/**
 * Owner: Decision / Hard Vetoes (Phase E6)
 *
 * These are NOT weights and cannot be outvoted by a high EntryQualityScore
 * — any single true condition here means NO_TRADE, full stop. Kept as an
 * explicit, auditable list (every triggered reason is reported, not just
 * a boolean) rather than folded into the scoring engine, so a veto is
 * never accidentally diluted by unrelated strong evidence elsewhere.
 */
enum class VetoReason {
    STALE_MARKET_DATA,
    INVALID_DEPTH_STATE,
    INVALID_ZONE,
    SEVERE_SPREAD_DETERIORATION,
    INSUFFICIENT_LIQUIDITY,
    INVALID_CONTRACT_SPECS,
    RISK_GATE_FAILURE,
    SEVERE_CONTRADICTORY_EVIDENCE,
    OPPORTUNITY_EXPIRED,
    EXECUTION_NOT_FEASIBLE
}

data class VetoInputs(
    val marketDataFresh: Boolean,
    val depthStateValid: Boolean,
    val zoneValid: Boolean,
    val currentSpread: Double,
    val maxAcceptableSpread: Double,
    val availableLiquidity: Double,
    val minimumRequiredLiquidity: Double,
    val contractSpecsValid: Boolean,
    val riskGatePassed: Boolean,
    val confluence: EntryConfluenceState,
    val opportunityExpired: Boolean,
    val executionFeasible: Boolean
)

data class VetoCheckResult(val vetoed: Boolean, val reasons: List<VetoReason>)

class HardVetoChecker {

    fun check(inputs: VetoInputs): VetoCheckResult {
        val reasons = ArrayList<VetoReason>()

        if (!inputs.marketDataFresh) reasons += VetoReason.STALE_MARKET_DATA
        if (!inputs.depthStateValid) reasons += VetoReason.INVALID_DEPTH_STATE
        if (!inputs.zoneValid) reasons += VetoReason.INVALID_ZONE
        if (inputs.currentSpread > inputs.maxAcceptableSpread) reasons += VetoReason.SEVERE_SPREAD_DETERIORATION
        if (inputs.availableLiquidity < inputs.minimumRequiredLiquidity) reasons += VetoReason.INSUFFICIENT_LIQUIDITY
        if (!inputs.contractSpecsValid) reasons += VetoReason.INVALID_CONTRACT_SPECS
        if (!inputs.riskGatePassed) reasons += VetoReason.RISK_GATE_FAILURE
        if (inputs.confluence.hasStrongConflict && inputs.confluence.conflictingCount >= SEVERE_CONTRADICTION_MIN_COUNT) {
            reasons += VetoReason.SEVERE_CONTRADICTORY_EVIDENCE
        }
        if (inputs.opportunityExpired) reasons += VetoReason.OPPORTUNITY_EXPIRED
        if (!inputs.executionFeasible) reasons += VetoReason.EXECUTION_NOT_FEASIBLE

        return VetoCheckResult(vetoed = reasons.isNotEmpty(), reasons = reasons)
    }

    companion object {
        // Placeholder — needs Replay calibration like every other threshold.
        // "Severe" contradiction requires BOTH a strong single conflicting
        // item AND at least this many conflicting items overall, so one
        // isolated strong disagreement doesn't veto by itself (that case is
        // already reflected honestly in the score's conflict penalty —
        // this veto is for when contradiction is pervasive, not singular).
        const val SEVERE_CONTRADICTION_MIN_COUNT = 3
    }
}
