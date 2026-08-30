package com.trading.engine2.zones

import com.trading.engine2.depth.PriceLevelTracker

/**
 * Owner: Analysis / Absorption Detection (Phase C)
 *
 * Absorption = large OBSERVED volume decrease + weak price displacement,
 * relative to what that much volume leaving would typically produce. Never
 * a boolean — [confidence] reflects how clearly the pattern fits, because
 * the data cannot prove real trades absorbed the liquidity vs. it being
 * cancelled for unrelated reasons while price happened to stay still.
 */
data class AbsorptionEvent(
    val symbol: String,
    val side: PriceLevelTracker.Side,
    val observedVolumeChange: Double,  // magnitude, always >= 0 (a decrease)
    val priceDisplacement: Double,     // signed, over the same observation window
    val durationNs: Long,
    /** abs(priceDisplacement) / observedVolumeChange — LOWER means more absorption-like (lots of volume left, price barely moved). */
    val displacementPerVolume: Double,
    val confidence: Double,            // [0,1], see AbsorptionDetector kdoc for the formula
    val zoneId: String                 // "symbol:side:bucketIndex" — stable identity, not a price string that could drift with rounding
)
