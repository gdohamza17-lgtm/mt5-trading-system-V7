package com.trading.engine3.risk

/**
 * Owner: Decision / Hard Risk Vetoes (Phase F3)
 *
 * Same discipline as Phase E's HardVetoChecker: these are NOT weights and
 * cannot be outvoted by a perfect EntryQuality=1.0. Deliberately a
 * SEPARATE class from Phase E's HardVetoChecker (which covers
 * market/opportunity-level vetoes) — this one is capital/account-level,
 * checked at the risk-budgeting stage, right before a lot size would
 * actually be committed.
 */
enum class RiskVetoReason {
    CONTRACT_SPECS_INVALID,
    INSUFFICIENT_MARGIN,
    EXPOSURE_LIMIT_EXCEEDED,
    BASKET_RISK_EXCEEDED,
    SPREAD_OR_EXECUTION_FAILURE,
    STALE_DATA,
    INVALID_ACCOUNT_STATE,
    INVALID_VOLUME,
    UNRESOLVED_POSITION_STATE
}

data class RiskVetoInputs(
    val contractSpecs: ContractSpecs,
    val availableMargin: Double,
    val requiredMargin: Double,
    val currentExposureLots: Double,
    val maxExposureLots: Double,
    val basketRiskPercent: Double,
    val maxBasketRiskPercent: Double,
    val executionFeasible: Boolean,
    val marketDataFresh: Boolean,
    val accountStateValid: Boolean,
    val proposedVolume: Double,
    /** True if a previously-sent command's fill/rejection hasn't been confirmed yet — never stack a new layer on top of an unresolved one. */
    val hasUnresolvedPositionState: Boolean
)

data class RiskVetoResult(val vetoed: Boolean, val reasons: List<RiskVetoReason>)

class HardRiskVetoChecker {
    fun check(inputs: RiskVetoInputs): RiskVetoResult {
        val reasons = ArrayList<RiskVetoReason>()

        if (!inputs.contractSpecs.isValid()) reasons += RiskVetoReason.CONTRACT_SPECS_INVALID
        if (inputs.availableMargin < inputs.requiredMargin) reasons += RiskVetoReason.INSUFFICIENT_MARGIN
        if (inputs.currentExposureLots >= inputs.maxExposureLots) reasons += RiskVetoReason.EXPOSURE_LIMIT_EXCEEDED
        if (inputs.basketRiskPercent >= inputs.maxBasketRiskPercent) reasons += RiskVetoReason.BASKET_RISK_EXCEEDED
        if (!inputs.executionFeasible) reasons += RiskVetoReason.SPREAD_OR_EXECUTION_FAILURE
        if (!inputs.marketDataFresh) reasons += RiskVetoReason.STALE_DATA
        if (!inputs.accountStateValid) reasons += RiskVetoReason.INVALID_ACCOUNT_STATE
        if (inputs.proposedVolume <= 0.0 || inputs.proposedVolume < inputs.contractSpecs.minVolume || inputs.proposedVolume > inputs.contractSpecs.maxVolume) {
            reasons += RiskVetoReason.INVALID_VOLUME
        }
        if (inputs.hasUnresolvedPositionState) reasons += RiskVetoReason.UNRESOLVED_POSITION_STATE

        return RiskVetoResult(vetoed = reasons.isNotEmpty(), reasons = reasons)
    }
}
