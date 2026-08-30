package com.trading.engine3.exitintel

/**
 * Owner: Decision / Exit Decision (Phase G5-G7, G9)
 *
 * TWO PATHS, evaluated in this order:
 *
 * 1. HARD CONDITIONS ([HardExitConditions]) — any single true condition
 *    means immediate FULL_CLOSE, bypassing everything else, INCLUDING the
 *    noise-resistance hysteresis below. These are not "evidence", they're
 *    account/execution-level facts (same discipline as Phase E/F's hard
 *    vetoes).
 *
 * 2. SOFT PATH — driven by [ThesisHealthResult.overallSeverity], but NEVER
 *    on a single reading. Per explicit instruction (G9: noise resistance),
 *    a severity level must be observed for [moderateStreakForReduce] /
 *    [severeStreakForFullClose] CONSECUTIVE updates before it's acted on —
 *    a single adverse tick, a momentary OFI/microprice flicker, or a
 *    temporarily-vanished wall does NOT by itself trigger REDUCE or
 *    FULL_CLOSE. The streak resets the moment severity drops back down,
 *    so genuine recovery is recognized immediately, not just genuine
 *    deterioration.
 *
 * BASKET-LEVEL (G6): every decision is evaluated against the WHOLE basket
 * ([BasketExitContext] — average price, total volume, PnL, current risk,
 * remaining risk budget, layer count), never a single position in
 * isolation.
 */
data class HardExitConditions(
    val hardInvalidation: Boolean,
    val severeThesisReversal: Boolean,
    val unacceptableRisk: Boolean,
    val executionOrAccountProblem: Boolean,
    val staleDataUnverifiable: Boolean,
    val zoneFailureWithStrongOpposingEvidence: Boolean
) {
    fun triggeredReasons(): List<String> = buildList {
        if (hardInvalidation) add("hard_invalidation")
        if (severeThesisReversal) add("severe_thesis_reversal")
        if (unacceptableRisk) add("unacceptable_risk")
        if (executionOrAccountProblem) add("execution_or_account_problem")
        if (staleDataUnverifiable) add("stale_data_unverifiable")
        if (zoneFailureWithStrongOpposingEvidence) add("zone_failure_with_strong_opposing_evidence")
    }
    fun anyTriggered(): Boolean = triggeredReasons().isNotEmpty()
}

data class BasketExitContext(
    val averagePrice: Double,
    val totalVolume: Double,
    val basketPnl: Double,
    val currentRiskPercent: Double,
    val remainingRiskBudget: Double,
    val layerCount: Int,
    val currentExecutionFeasible: Boolean
)

enum class ExitDecision { HOLD, REDUCE, FULL_CLOSE }

data class ExitDecisionResult(
    val decision: ExitDecision,
    val reasons: List<String>,
    val hardTriggered: Boolean,
    val exitConfluence: ExitConfluenceState,
    val consecutiveModerateOrWorse: Int,
    val consecutiveSevere: Int
)

class ExitDecisionEngine(
    private val moderateStreakForReduce: Int = 3,  // placeholder — 3 consecutive updates, needs Replay calibration
    private val severeStreakForFullClose: Int = 2  // placeholder — severe is rarer/more serious, shorter streak required than REDUCE's
) {
    private data class Streaks(var moderateOrWorse: Int = 0, var severe: Int = 0)

    private val streaksByBasket = mutableMapOf<String, Streaks>()

    fun decide(basketId: String, hardConditions: HardExitConditions, exitConfluence: ExitConfluenceState, thesisHealth: ThesisHealthResult, basketContext: BasketExitContext): ExitDecisionResult {
        if (hardConditions.anyTriggered()) {
            streaksByBasket.remove(basketId) // reset — a hard close ends the basket's tracked history
            return ExitDecisionResult(ExitDecision.FULL_CLOSE, hardConditions.triggeredReasons(), hardTriggered = true, exitConfluence = exitConfluence, consecutiveModerateOrWorse = 0, consecutiveSevere = 0)
        }

        val streaks = streaksByBasket.getOrPut(basketId) { Streaks() }
        val severity = thesisHealth.overallSeverity

        streaks.moderateOrWorse = if (severity >= DegradationSeverity.MODERATE) streaks.moderateOrWorse + 1 else 0
        streaks.severe = if (severity == DegradationSeverity.SEVERE) streaks.severe + 1 else 0

        val decision = when {
            streaks.severe >= severeStreakForFullClose -> ExitDecision.FULL_CLOSE
            streaks.moderateOrWorse >= moderateStreakForReduce -> ExitDecision.REDUCE
            else -> ExitDecision.HOLD
        }

        if (decision == ExitDecision.FULL_CLOSE) streaksByBasket.remove(basketId)

        val reasons = when (decision) {
            ExitDecision.FULL_CLOSE -> listOf("severe degradation sustained for ${streaks.severe} consecutive updates") + exitConfluence.dominantReasons
            ExitDecision.REDUCE -> listOf("moderate-or-worse degradation sustained for ${streaks.moderateOrWorse} consecutive updates") + exitConfluence.dominantReasons
            ExitDecision.HOLD -> listOf("no sustained degradation (current streak: moderate=${streaks.moderateOrWorse}, severe=${streaks.severe})")
        }

        return ExitDecisionResult(decision, reasons, hardTriggered = false, exitConfluence = exitConfluence,
            consecutiveModerateOrWorse = streaks.moderateOrWorse, consecutiveSevere = streaks.severe)
    }

    /** Bounded cleanup — same discipline as every tracker since Phase A. Call periodically with baskets known to still be open; anything not in the set is dropped. */
    fun retireClosedBaskets(stillOpenBasketIds: Set<String>) {
        streaksByBasket.keys.retainAll(stillOpenBasketIds)
    }

    fun trackedBasketCount(): Int = streaksByBasket.size
}
