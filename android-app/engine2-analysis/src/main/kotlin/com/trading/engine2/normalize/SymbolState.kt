package com.trading.engine2.normalize

import java.util.concurrent.ConcurrentHashMap

/**
 * Owner: Normalization boundary (Engine 2 ingress) — a lightweight CACHE,
 * not a new engine or analysis layer. Its only job: remember the most
 * recently known top-of-book bid/ask volume per symbol, so QuoteNormalizer
 * can populate QuoteTick.bidVolume/askVolume with real data instead of
 * always defaulting to 0.0.
 *
 * WHY THIS EXISTS (real gap found reviewing the official .proto files):
 * ProtoOASpotEvent carries bid/ask PRICE only — no volume field at all.
 * Volume only ever arrives via ProtoOADepthEvent. Without this cache,
 * every QuoteTick's microprice would silently collapse to a plain mid-price
 * forever, quietly defeating the volume-weighted microprice signal that
 * MicrostructureEngine assigns a real weight to (10%, per the agreed
 * scoring design). This cache is what makes that weight meaningful.
 *
 * Deliberately scoped to "last known top-of-book volume", nothing more —
 * it does NOT track full depth, history, or anything DomEngine/LiquidityEngine
 * already own. If a symbol has no depth data yet, latestVolumes() returns
 * (0.0, 0.0), and QuoteTick's own microprice getter already falls back to
 * a safe simple mid-price in that case — no crash, no bad data, just a
 * degraded-but-correct result until the first DepthUpdate arrives.
 */
class SymbolState {
    private data class TopOfBook(val bidVolume: Double, val askVolume: Double, val updatedAtMs: Long)

    private val topOfBookBySymbol = ConcurrentHashMap<String, TopOfBook>()

    /** Call this every time a DepthUpdate is normalized, BEFORE the corresponding QuoteTick (if any) is built for the same tick. */
    fun updateFromDepth(symbol: String, bestBidVolume: Double, bestAskVolume: Double, nowMs: Long) {
        topOfBookBySymbol[symbol] = TopOfBook(bestBidVolume, bestAskVolume, nowMs)
    }

    /** Returns (bidVolume, askVolume) — (0.0, 0.0) if no depth has been seen yet for this symbol. */
    fun latestVolumes(symbol: String): Pair<Double, Double> {
        val tob = topOfBookBySymbol[symbol] ?: return 0.0 to 0.0
        return tob.bidVolume to tob.askVolume
    }

    /** Age of the cached top-of-book volume, for staleness checks — null if never seen. */
    fun ageMs(symbol: String, nowMs: Long): Long? =
        topOfBookBySymbol[symbol]?.let { nowMs - it.updatedAtMs }
}
