package com.trading.engine3.risk

/**
 * Owner: Decision / Layer Decision (Phase F6)
 *
 * Per explicit instruction: distance alone is NEVER sufficient. ALL of the
 * following must hold for ADD — this is a strict AND, not a weighted
 * score that could let one strong factor compensate for a failing one:
 *   distanceTrigger AND thesisValid AND entryConfluenceStillValid AND
 *   microstructureAligned AND executionFeasible AND
 *   sufficientRemainingRiskBudget AND marginAvailable
 *
 * F13 enforcement point: even if every one of the above is true, this
 * class calls [RiskBudgetController.reserve] before returning ADD — if the
 * controller rejects (90% cap), the decision is downgraded to HOLD
 * regardless. No caller of this class can produce an ADD that bypasses the
 * controller, because the reservation call is inside this function, not
 * left to the caller to remember.
 */
enum class LayerDecision { ADD, HOLD, REDUCE, EXIT }

data class LayerDecisionInputs(
    val distanceTriggerMet: Boolean,
    val thesisValid: Boolean,
    val entryConfluenceStillValid: Boolean,
    val microstructureAligned: Boolean,
    val executionFeasible: Boolean,
    val marginAvailable: Boolean,
    val proposedRiskAmount: Double,
    val basketId: String,
    val accountEquity: Double,
    val currentExposureLots: Double,
    val availableMargin: Double,
    val nowNs: Long,
    /** Reasons this layer would need REDUCE/EXIT instead of a fresh ADD evaluation — checked first, see [decide]. */
    val forceExit: Boolean = false,
    val forceReduce: Boolean = false
)

data class LayerDecisionResult(val decision: LayerDecision, val reasons: List<String>, val riskBudgetSnapshot: RiskBudget?)

class LayerDecisionEngine(private val riskBudgetController: RiskBudgetController) {

    fun decide(inputs: LayerDecisionInputs): LayerDecisionResult {
        if (inputs.forceExit) return LayerDecisionResult(LayerDecision.EXIT, listOf("forced exit condition"), null)
        if (inputs.forceReduce) return LayerDecisionResult(LayerDecision.REDUCE, listOf("forced reduce condition"), null)

        val checks = linkedMapOf(
            "distance trigger" to inputs.distanceTriggerMet,
            "thesis valid" to inputs.thesisValid,
            "entry confluence still valid" to inputs.entryConfluenceStillValid,
            "microstructure aligned" to inputs.microstructureAligned,
            "execution feasible" to inputs.executionFeasible,
            "margin available" to inputs.marginAvailable
        )
        val failed = checks.filterValues { !it }.keys.toList()
        if (failed.isNotEmpty()) {
            return LayerDecisionResult(LayerDecision.HOLD, failed.map { "$it not met" }, null)
        }

        // F13: the ONLY path to ADD goes through the centralized controller.
        val reservation = riskBudgetController.reserve(
            basketId = inputs.basketId, amount = inputs.proposedRiskAmount,
            accountEquity = inputs.accountEquity, currentExposure = inputs.currentExposureLots,
            availableMargin = inputs.availableMargin, nowNs = inputs.nowNs
        )

        return when (reservation) {
            is ReservationResult.Reserved -> LayerDecisionResult(LayerDecision.ADD, listOf("all conditions met, risk reserved"), reservation.budget)
            is ReservationResult.Rejected -> LayerDecisionResult(LayerDecision.HOLD, listOf("risk budget rejected: ${reservation.reason}"), reservation.budget)
        }
    }
}
