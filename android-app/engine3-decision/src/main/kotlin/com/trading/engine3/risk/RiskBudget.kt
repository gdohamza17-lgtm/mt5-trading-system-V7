package com.trading.engine3.risk

/**
 * Owner: Decision / Risk Budget (Phase F1)
 *
 * CRITICAL DISTINCTION (explicit instruction): the 90% cap is a ceiling on
 * how much of the CONFIGURED risk budget may be ALLOCATED — it is NOT "may
 * lose 90% of account equity". [configuredMaxRiskBudget] is itself a
 * deposit-currency amount the operator sets (e.g. a fraction of equity
 * they're willing to have at risk across everything, in principle much
 * smaller than equity itself) — this class doesn't invent that number, it
 * only enforces the 90% ceiling ON TOP of whatever was configured.
 */
data class RiskBudget(
    val accountEquity: Double,
    val configuredMaxRiskBudget: Double,   // deposit-currency amount representing the operator's own 100% reference — an INPUT, not computed here
    val allocatedRisk: Double,             // sum of risk currently committed across all open layers/baskets
    val remainingRisk: Double,             // configuredMaxRiskBudget * HARD_CAP_FRACTION - allocatedRisk, floored at 0
    val currentExposure: Double,           // total lots currently open, all symbols/baskets
    val availableMargin: Double,
    val basketRisk: Double,                // risk attributable to the specific basket being evaluated right now (subset of allocatedRisk)
    val utilization: Double                // allocatedRisk / (configuredMaxRiskBudget * HARD_CAP_FRACTION), always in [0, 1] by construction (see RiskBudgetController)
) {
    companion object {
        /** THE hard ceiling — 0.90, never configurable higher, per explicit instruction ("لا يمكن تجاوزه حتى لو كانت الإشارة مثالية"). */
        const val HARD_CAP_FRACTION = 0.90
    }
}
