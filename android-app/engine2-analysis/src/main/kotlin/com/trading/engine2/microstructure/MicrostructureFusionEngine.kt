package com.trading.engine2.microstructure

import com.trading.engine2.zones.LiquidityZone
import com.trading.engine2.zones.SweepOutcome
import kotlin.math.tanh

/**
 * Owner: Analysis / Microstructure Fusion (Phase D3)
 *
 * NAMING NOTE: the pre-existing `MicrostructureState` (in
 * MicrostructureEngine.kt, since before Phase A) already collapses DOM +
 * Flow + Liquidity into one `pressureScore` — exactly the "rawScore
 * without breakdown" pattern this phase's instructions explicitly reject
 * for the NEW evidence container. To avoid overwriting or colliding with
 * that existing, unmodified class, this phase's richer container is named
 * [MicrostructureFusionState]. The old class is untouched — zero risk to
 * whatever (currently nothing, per the forensic audit) depends on its
 * exact shape.
 *
 * EVERY COMPONENT STAYS NAMED, TYPED, AND SEPARATE. There is no
 * `rawScore` field. A [provisionalFusion] value is available ONLY if the
 * caller explicitly requests one via [MicrostructureFusionConfig] — never
 * computed silently, always carrying its own weights and an explicit
 * "provisional, not optimized" marker.
 */
enum class SweepSummary { NONE, CONFIRMED, FAILED }
enum class ReplenishmentLevel { NONE, LOW, MODERATE, HIGH }

data class MicrostructureFusionState(
    val symbol: String,
    val nowNs: Long,
    // --- Book structure ---
    val domImbalance: Double,          // from DomState.imbalance, as-is
    val queueImbalance: Double,        // QueueImbalanceState.queueImbalance
    // --- Flow-rate metrics ---
    val ofi: Double,                    // OfiState.ofi (normalized)
    val depthAdjustedOfi: Double,       // DepthAdjustedOfi.value
    val flowNetPressure: Double,        // FlowState.netPressure
    val flowPersistence: Double,        // FlowState.persistenceScore
    val flowReversalDetected: Boolean,
    // --- Price-formation ---
    val micropriceBias: Double,         // see MicrostructureFusionEngine.computeMicropriceBias — bounded [-1,1]
    val micropriceVelocity: Double,
    // --- Liquidity-structure evidence (from the most relevant zone, if any was supplied) ---
    val zoneStrength: Double?,
    val wallReliability: Double?,
    val sweep: SweepSummary,
    val absorptionConfidence: Double?,  // null = no absorption evidence, not zero confidence
    val replenishment: ReplenishmentLevel,
    // --- Optional, explicitly provisional fusion ---
    val provisionalFusion: ProvisionalFusionResult?
)

/**
 * Weights are a PLACEHOLDER configuration — explicit instruction: no
 * guessed weights presented as tuned. `equalWeighting()` is the safe
 * default (every supplied component counted equally) precisely BECAUSE it
 * makes no claim of relative importance at all; any other weighting here
 * must be labeled the same way this one is: provisional, pending Replay
 * calibration (Phase J-equivalent).
 */
data class MicrostructureFusionConfig(
    val enableProvisionalFusion: Boolean = false,
    val weights: Map<String, Double> = equalWeighting()
) {
    companion object {
        fun equalWeighting(): Map<String, Double> {
            val components = listOf(
                "domImbalance", "queueImbalance", "ofi", "depthAdjustedOfi",
                "flowNetPressure", "micropriceBias", "zoneStrength", "wallReliability"
            )
            val w = 1.0 / components.size
            return components.associateWith { w }
        }
    }
}

data class ProvisionalFusionResult(
    val value: Double,                 // [-1,1] weighted sum, clamped
    val weights: Map<String, Double>,  // exactly what was used — auditable, not hidden
    val componentsUsed: List<String>,  // components that were actually available this update (missing ones are excluded, not zero-filled silently)
    val isProvisional: Boolean = true  // always true; exists as a field so a caller can assert on it rather than trusting a comment
)

class MicrostructureFusionEngine(private val config: MicrostructureFusionConfig = MicrostructureFusionConfig()) {

    fun fuse(
        symbol: String,
        nowNs: Long,
        domImbalance: Double,
        queueImbalance: QueueImbalanceState,
        ofi: OfiState,
        depthAdjustedOfi: DepthAdjustedOfi,
        flow: FlowState,
        microprice: MicropriceState,
        relevantZone: LiquidityZone? = null
    ): MicrostructureFusionState {
        val micropriceBias = computeMicropriceBias(microprice)

        val sweepSummary = when (relevantZone?.sweepEvidence?.outcome) {
            SweepOutcome.SUCCESSFUL -> SweepSummary.CONFIRMED
            SweepOutcome.FAILED -> SweepSummary.FAILED
            null -> SweepSummary.NONE
        }
        val replenishmentLevel = classifyReplenishment(relevantZone)

        val components = mapOf(
            "domImbalance" to domImbalance,
            "queueImbalance" to queueImbalance.queueImbalance,
            "ofi" to ofi.ofi,
            "depthAdjustedOfi" to depthAdjustedOfi.value,
            "flowNetPressure" to flow.netPressure,
            "micropriceBias" to micropriceBias,
            "zoneStrength" to relevantZone?.strength,
            "wallReliability" to relevantZone?.wall?.reliabilityScore
        )

        val provisional = if (config.enableProvisionalFusion) computeProvisionalFusion(components) else null

        return MicrostructureFusionState(
            symbol = symbol, nowNs = nowNs,
            domImbalance = domImbalance, queueImbalance = queueImbalance.queueImbalance,
            ofi = ofi.ofi, depthAdjustedOfi = depthAdjustedOfi.value,
            flowNetPressure = flow.netPressure, flowPersistence = flow.persistenceScore,
            flowReversalDetected = flow.reversalDetected,
            micropriceBias = micropriceBias, micropriceVelocity = microprice.velocity,
            zoneStrength = relevantZone?.strength, wallReliability = relevantZone?.wall?.reliabilityScore,
            sweep = sweepSummary, absorptionConfidence = relevantZone?.absorptionEvidence?.confidence,
            replenishment = replenishmentLevel,
            provisionalFusion = provisional
        )
    }

    /** Deviation from midpoint, normalized by half-spread (a deviation equal to half the spread already saturates the signal) — bounded, explicit, not arbitrary. */
    private fun computeMicropriceBias(microprice: MicropriceState): Double {
        val halfSpread = (microprice.spread / 2.0).coerceAtLeast(EPSILON)
        return tanh(microprice.deviationFromMidpoint / halfSpread).coerceIn(-1.0, 1.0)
    }

    private fun classifyReplenishment(zone: LiquidityZone?): ReplenishmentLevel {
        val profile = zone?.replenishmentProfile ?: return ReplenishmentLevel.NONE
        return when {
            profile.isPersistent -> ReplenishmentLevel.HIGH
            profile.refillCount >= 2 -> ReplenishmentLevel.MODERATE
            profile.refillCount >= 1 -> ReplenishmentLevel.LOW
            else -> ReplenishmentLevel.NONE
        }
    }

    private fun computeProvisionalFusion(components: Map<String, Double?>): ProvisionalFusionResult {
        val available = components.filterValues { it != null }.mapValues { it.value!! }
        if (available.isEmpty()) return ProvisionalFusionResult(0.0, config.weights, emptyList())

        // Re-normalize weights over only the components actually available
        // this update — missing evidence is EXCLUDED, never silently
        // treated as zero/neutral (a zero-filled missing component would
        // quietly bias the sum toward "no signal" instead of honestly
        // reflecting that the evidence simply wasn't there).
        val availableWeightSum = available.keys.sumOf { config.weights[it] ?: 0.0 }
        if (availableWeightSum <= 0.0) return ProvisionalFusionResult(0.0, config.weights, available.keys.toList())

        val weightedSum = available.entries.sumOf { (k, v) -> (config.weights[k] ?: 0.0) * v }
        val value = (weightedSum / availableWeightSum).coerceIn(-1.0, 1.0)

        return ProvisionalFusionResult(value = value, weights = config.weights, componentsUsed = available.keys.toList())
    }

    companion object {
        private const val EPSILON = 1e-9
    }
}
