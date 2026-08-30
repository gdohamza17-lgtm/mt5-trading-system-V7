package com.trading.engine2.microstructure

import kotlin.math.tanh

/**
 * Owner: Analysis / Depth-Adjusted OFI (Phase D0.2)
 *
 * WHY THIS FORMULA (explicit rationale, not a guess):
 * Raw OFI ([OfiState.rawSum]) is a volume count — 50 lots of imbalance
 * means something completely different in a book that typically holds 20
 * lots of resting depth vs one that holds 5,000. [DepthAdjustedOfi] answers
 * "how significant is this flow imbalance RELATIVE TO the liquidity
 * currently resting in the book" — a self-relative, moment-to-moment
 * normalization that adapts as depth itself changes, rather than a fixed
 * per-symbol constant.
 *
 * FORMULA:
 *   ratio = ofiRawSum / (availableDepth + epsilon)
 *   depthAdjustedOfi = tanh(ratio) in [-1, +1]
 *
 * INPUTS:
 *   - ofiRawSum: [OfiState.rawSum] — unsquashed OFI over its own window (volume units)
 *   - availableDepth: total resting volume the caller considers "available"
 *     right now — V3 already computes this shape of number (e.g.
 *     LiquidityState.totalDepth from Phase B); this class does NOT own or
 *     compute depth itself, it only consumes a number the caller supplies,
 *     to avoid duplicating that logic.
 *
 * UNITS: ratio is dimensionless (volume/volume); depthAdjustedOfi is
 * dimensionless, bounded [-1,1].
 *
 * BOUNDS / LIMITATIONS (explicit, not hidden):
 *   - Does NOT solve cross-instrument or cross-time-of-day comparability on
 *     its own — it only removes the CURRENT depth's scale, not any
 *     structural difference in typical order sizes between instruments.
 *   - availableDepth is itself an OBSERVED, not proven-accurate, number
 *     (same caveat as every DOM-derived figure in this codebase — resting
 *     volume can be spoofed/cancelled, see Phase B's WallClassifier
 *     honesty constraints).
 *
 * FAILURE MODES:
 *   - availableDepth == 0 (or near it): ratio would blow up without the
 *     epsilon guard; even with it, a near-zero-depth book means ANY OFI
 *     looks "massive" relative to depth — this is arguably CORRECT
 *     behavior (thin books really are more sensitive to flow), but the
 *     caller should treat a near-zero-depth reading as low-confidence
 *     regardless of what depthAdjustedOfi says, since the denominator
 *     itself is unstable.
 */
class DepthAdjustedOfiCalculator(
    private val epsilon: Double = 1e-6
) {
    fun compute(ofiRawSum: Double, availableDepth: Double): DepthAdjustedOfi {
        val safeDepth = availableDepth.coerceAtLeast(0.0) + epsilon
        val ratio = ofiRawSum / safeDepth
        val value = tanh(ratio).coerceIn(-1.0, 1.0)
        return DepthAdjustedOfi(
            value = value, ratio = ratio,
            ofiRawSum = ofiRawSum, availableDepth = availableDepth,
            lowConfidenceDueToThinDepth = availableDepth < THIN_DEPTH_WARNING_THRESHOLD
        )
    }

    companion object {
        // Placeholder — needs Replay calibration, same as every other threshold.
        private const val THIN_DEPTH_WARNING_THRESHOLD = 1.0
    }
}

data class DepthAdjustedOfi(
    val value: Double,   // [-1, +1]
    val ratio: Double,   // unsquashed, dimensionless
    val ofiRawSum: Double,
    val availableDepth: Double,
    val lowConfidenceDueToThinDepth: Boolean
)
