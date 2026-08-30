package com.trading.engine3.risk

import kotlin.math.floor
import kotlin.math.round

/**
 * Owner: Decision / Risk — Dynamic Lot Sizing (Phase F5)
 *
 * ADDITIVE, NOT A REPLACEMENT: the existing `LotSizer` interface (in
 * RiskEngine.kt) returns a bare `Double` — no way to say NO_TRADE, which is
 * exactly what F5 requires when required data is missing. Rather than
 * change that interface's contract (and risk breaking `PercentOfEquityLotSizer`
 * or `GridEngine`, both untouched since before Phase A), this is a
 * SEPARATE, richer entry point. `PercentOfEquityLotSizer` still exists,
 * still compiles, still works exactly as before — it's just no longer
 * what Phase F's LayerDecisionEngine calls.
 */
sealed class LotSizingResult {
    data class Valid(val lot: Double, val marginRequired: Double, val riskAmount: Double) : LotSizingResult()
    data class NoTrade(val reason: String) : LotSizingResult()
}

class DynamicLotSizer {

    /**
     * [riskAmount] is the deposit-currency amount this layer is ALLOWED to
     * risk (comes from [RiskAllocationMapper] via [RiskBudgetController] —
     * this class does not decide how much risk to take, only how to turn a
     * decided amount into a valid, tradeable lot size).
     */
    fun computeLot(riskAmount: Double, specs: ContractSpecs): LotSizingResult {
        val invalidReason = specs.validationFailureReason()
        if (invalidReason != null) return LotSizingResult.NoTrade("invalid ContractSpecs: $invalidReason")

        if (riskAmount <= 0.0) return LotSizingResult.NoTrade("riskAmount must be positive (was $riskAmount)")

        val tickValue = specs.tickValuePerLot() ?: return LotSizingResult.NoTrade("could not derive tickValuePerLot")
        if (tickValue <= 0.0) return LotSizingResult.NoTrade("derived tickValuePerLot is non-positive ($tickValue)")

        val rawLot = riskAmount / tickValue
        val steppedLot = roundToStep(rawLot, specs.volumeStep)

        if (steppedLot < specs.minVolume) return LotSizingResult.NoTrade("computed lot ($steppedLot) below minVolume (${specs.minVolume})")
        if (steppedLot > specs.maxVolume) return LotSizingResult.NoTrade("computed lot ($steppedLot) above maxVolume (${specs.maxVolume})")

        val marginPerLot = specs.marginRequirementPerLot
            ?: return LotSizingResult.NoTrade("marginRequirementPerLot not available -- cannot validate margin, refusing to guess")
        val marginRequired = steppedLot * marginPerLot

        return LotSizingResult.Valid(lot = steppedLot, marginRequired = marginRequired, riskAmount = riskAmount)
    }

    private fun roundToStep(rawLot: Double, step: Double): Double {
        if (step <= 0.0) return rawLot
        return round(rawLot / step) * step
    }
}
