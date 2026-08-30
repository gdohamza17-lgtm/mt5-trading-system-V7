package com.trading.engine3.risk

/**
 * Owner: Decision / Risk Allocation (Phase F2)
 *
 * Maps signal strength to a FRACTION OF THE CONFIGURED RISK BUDGET (never
 * raw lot size directly — that's [DynamicLotSizer]'s job, downstream of
 * this). PROVISIONAL, explicit: [RiskAllocationConfig]'s breakpoints are
 * placeholders establishing a monotonic weak→strong→exceptional shape, not
 * numbers derived from any calibration. The mapping is deliberately a
 * simple piecewise-linear function — auditable and easy to re-tune from
 * Replay data later, rather than something opaque.
 */
data class RiskAllocationConfig(
    /** Composite signal strength [0,1] below which allocation is the floor — a signal this weak still passed E6's hard vetoes and minimumEvidenceMet, but isn't strong enough to deserve more than a token allocation. */
    val weakThreshold: Double = 0.5,
    val strongThreshold: Double = 0.75,
    val exceptionalThreshold: Double = 0.90,
    val floorAllocationFraction: Double = 0.05,
    val strongAllocationFraction: Double = 0.40,
    val exceptionalAllocationFraction: Double = RiskBudget.HARD_CAP_FRACTION // the cap itself is the ceiling exceptional signals approach, never exceed
)

class RiskAllocationMapper(private val config: RiskAllocationConfig = RiskAllocationConfig()) {

    /**
     * [compositeSignalStrength] is a caller-supplied [0,1] combination of
     * OpportunityQuality/EntryQuality/confirmation strength/conflict
     * severity/zone strength/wall reliability/OFI/Flow/Microprice/execution
     * quality — this class does NOT recombine those itself (that
     * composition is Engine 3's own business logic, kept separate so this
     * mapper stays a single-responsibility, easily-retuned function of one
     * number).
     */
    fun mapToAllocationFraction(compositeSignalStrength: Double): AllocationMappingResult {
        val clamped = compositeSignalStrength.coerceIn(0.0, 1.0)

        val fraction = when {
            clamped < config.weakThreshold ->
                lerp(0.0, config.floorAllocationFraction, clamped / config.weakThreshold.coerceAtLeast(EPSILON))
            clamped < config.strongThreshold ->
                lerp(config.floorAllocationFraction, config.strongAllocationFraction,
                    (clamped - config.weakThreshold) / (config.strongThreshold - config.weakThreshold).coerceAtLeast(EPSILON))
            clamped < config.exceptionalThreshold ->
                lerp(config.strongAllocationFraction, config.exceptionalAllocationFraction,
                    (clamped - config.strongThreshold) / (config.exceptionalThreshold - config.strongThreshold).coerceAtLeast(EPSILON))
            else -> config.exceptionalAllocationFraction
        }

        // Hard cap enforced HERE too (defense in depth) — the real
        // enforcement authority is RiskBudgetController (F13), but this
        // mapper never even PROPOSES exceeding the cap in the first place.
        val cappedFraction = fraction.coerceIn(0.0, RiskBudget.HARD_CAP_FRACTION)

        return AllocationMappingResult(
            allocationFraction = cappedFraction,
            tier = when {
                clamped >= config.exceptionalThreshold -> AllocationTier.EXCEPTIONAL
                clamped >= config.strongThreshold -> AllocationTier.STRONG
                clamped >= config.weakThreshold -> AllocationTier.MODERATE
                else -> AllocationTier.WEAK
            },
            isProvisional = true
        )
    }

    private fun lerp(a: Double, b: Double, t: Double): Double = a + (b - a) * t.coerceIn(0.0, 1.0)

    companion object {
        private const val EPSILON = 1e-9
    }
}

enum class AllocationTier { WEAK, MODERATE, STRONG, EXCEPTIONAL }

data class AllocationMappingResult(
    val allocationFraction: Double, // ∈ [0, 0.90] by construction, never higher
    val tier: AllocationTier,
    val isProvisional: Boolean
)
