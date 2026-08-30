package com.trading.engine3.risk

/**
 * Owner: Decision / Risk — Contract Specifications (Phase F5)
 *
 * Resolves the ContractSpecs investigation from Phase A (V3 Enhancement
 * Master Plan, section "حسم النقطة المفوَّضة الأولى"): cTrader's
 * `ProtoOASymbol` (via `ProtoOASymbolByIdReq`) provides digits/pipPosition/
 * lotSize/minVolume/maxVolume/stepVolume directly; it does NOT provide a
 * ready-made tickValue/pointValue, and does not even carry its own quote
 * currency (that's only on `ProtoOALightSymbol`). This class is the
 * DOWNSTREAM consumer of whatever eventually assembles those pieces
 * (Engine1 fetching `ProtoOASymbolByIdReq`/`ProtoOALightSymbol` — NOT built
 * yet, still Phase A's open finding) — it does not fetch anything itself,
 * it validates and derives from what it's given.
 */
data class ContractSpecs(
    val symbol: String,
    val digits: Int,
    val lotSize: Double,          // contract size proxy, in the units ProtoOASymbol reports (already de-cent-ed by the caller)
    val minVolume: Double,
    val maxVolume: Double,
    val volumeStep: Double,
    val quoteCurrency: String?,
    val depositCurrency: String?,
    /**
     * Null unless quoteCurrency != depositCurrency and a conversion rate
     * was actually resolved (via ProtoOASymbolsForConversionReq + a live
     * quote — not built yet, per Phase A's finding). When quoteCurrency ==
     * depositCurrency this is irrelevant (rate is implicitly 1.0) — see
     * [effectiveConversionRate].
     */
    val conversionRateToDeposit: Double?,
    /** From ProtoOAExpectedMarginReq if available — null means not fetched, NOT zero margin required. */
    val marginRequirementPerLot: Double?
) {
    val tickSize: Double get() = Math.pow(10.0, -digits.toDouble())

    /** 1.0 if no conversion is needed (same currency), the resolved rate if one exists, or null if a conversion IS needed but wasn't resolved — callers MUST treat null as "cannot proceed", never default to 1.0. */
    val effectiveConversionRate: Double?
        get() = when {
            quoteCurrency != null && depositCurrency != null && quoteCurrency == depositCurrency -> 1.0
            conversionRateToDeposit != null -> conversionRateToDeposit
            else -> null
        }

    /** Tick value per lot, in deposit currency — null if any required input is missing, NEVER a default fallback (this is the direct fix for the audit-flagged `pointValuePerLot = 1.0` risk). */
    fun tickValuePerLot(): Double? {
        val rate = effectiveConversionRate ?: return null
        if (lotSize <= 0.0 || digits < 0) return null
        return tickSize * lotSize * rate
    }

    fun validationFailureReason(): String? = when {
        digits < 0 -> "invalid digits ($digits)"
        lotSize <= 0.0 -> "invalid lotSize ($lotSize)"
        minVolume <= 0.0 -> "invalid minVolume ($minVolume)"
        maxVolume < minVolume -> "maxVolume ($maxVolume) < minVolume ($minVolume)"
        volumeStep <= 0.0 -> "invalid volumeStep ($volumeStep)"
        quoteCurrency == null || depositCurrency == null -> "missing currency info (quote=$quoteCurrency, deposit=$depositCurrency)"
        effectiveConversionRate == null -> "quote currency ($quoteCurrency) != deposit currency ($depositCurrency) and no conversion rate resolved"
        tickValuePerLot() == null -> "could not derive tickValuePerLot"
        else -> null
    }

    fun isValid(): Boolean = validationFailureReason() == null
}
