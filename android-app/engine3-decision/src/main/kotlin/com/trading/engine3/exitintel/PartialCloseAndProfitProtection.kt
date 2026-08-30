package com.trading.engine3.exitintel

/**
 * Owner: Decision / Partial Close Sizing (Phase G4)
 *
 * PROVISIONAL mapping (explicit instruction): fraction scales with how
 * strong the exit case is AND how far thesis health has fallen — not a
 * fixed percentage. The formula and its two weights are placeholders
 * pending Replay calibration, same as every mapping in this codebase.
 */
data class PartialCloseConfig(
    val minFraction: Double = 0.2,
    val maxFraction: Double = 0.75,
    val exitQualityWeight: Double = 0.6,
    val thesisWeaknessWeight: Double = 0.4
)

data class PartialCloseDecision(
    val fraction: Double,          // ∈ [minFraction, maxFraction]
    val remainingRiskFraction: Double,   // 1 - fraction, applied to caller's currentRisk
    val remainingExposureFraction: Double,
    val remainingThesisQuality: Double,
    val isProvisional: Boolean = true
)

class PartialCloseCalculator(private val config: PartialCloseConfig = PartialCloseConfig()) {
    fun compute(thesisHealth: Double, exitQuality: Double): PartialCloseDecision {
        val thesisWeakness = (1.0 - thesisHealth.coerceIn(0.0, 1.0))
        val raw = exitQuality.coerceIn(0.0, 1.0) * config.exitQualityWeight + thesisWeakness * config.thesisWeaknessWeight
        val fraction = raw.coerceIn(config.minFraction, config.maxFraction)
        return PartialCloseDecision(
            fraction = fraction, remainingRiskFraction = 1.0 - fraction,
            remainingExposureFraction = 1.0 - fraction, remainingThesisQuality = thesisHealth
        )
    }
}

/**
 * Owner: Decision / Profit Protection (Phase G8)
 *
 * Explicit instruction: NOT "smartProfitLock" as a name/feature borrowed
 * from elsewhere — built purely from V3's own evidence: basket PnL,
 * thesis health, and current microstructure/liquidity condition (already
 * available via [ThesisHealthResult] and [ExitConfluenceState] — this
 * class composes those, it doesn't invent new signal sources).
 */
enum class ProfitProtectionAction { NONE, RECOMMEND_PARTIAL_LOCK, RECOMMEND_FULL_LOCK }

data class ProfitProtectionConfig(
    val partialLockExitQualityThreshold: Double = 0.4,
    val fullLockExitQualityThreshold: Double = 0.7
)

data class ProfitProtectionResult(val action: ProfitProtectionAction, val reason: String, val suggestedLockFraction: Double)

class ProfitProtectionEngine(private val config: ProfitProtectionConfig = ProfitProtectionConfig()) {

    fun evaluate(basketPnl: Double, thesisHealth: ThesisHealthResult, exitConfluence: ExitConfluenceState, partialCloseCalculator: PartialCloseCalculator = PartialCloseCalculator()): ProfitProtectionResult {
        if (basketPnl <= 0.0) {
            return ProfitProtectionResult(ProfitProtectionAction.NONE, "no open profit to protect", 0.0)
        }

        return when {
            thesisHealth.overallSeverity == DegradationSeverity.SEVERE || exitConfluence.exitQuality >= config.fullLockExitQualityThreshold ->
                ProfitProtectionResult(ProfitProtectionAction.RECOMMEND_FULL_LOCK,
                    "profit is open (${basketPnl}) and evidence has deteriorated severely (severity=${thesisHealth.overallSeverity}, exitQuality=${exitConfluence.exitQuality}) -- protect rather than risk a full reversal", 1.0)

            thesisHealth.overallSeverity == DegradationSeverity.MODERATE || exitConfluence.exitQuality >= config.partialLockExitQualityThreshold -> {
                val decision = partialCloseCalculator.compute(thesisHealth.thesisHealth, exitConfluence.exitQuality)
                ProfitProtectionResult(ProfitProtectionAction.RECOMMEND_PARTIAL_LOCK,
                    "profit is open and evidence is weakening (severity=${thesisHealth.overallSeverity}) -- lock part of the gain, not the whole position", decision.fraction)
            }

            else -> ProfitProtectionResult(ProfitProtectionAction.NONE, "profit open, evidence still healthy -- no protective action needed", 0.0)
        }
    }
}
