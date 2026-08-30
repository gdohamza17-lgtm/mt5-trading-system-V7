package com.trading.engine2.normalize

import java.util.concurrent.ConcurrentHashMap

/**
 * Owner: Normalization boundary — lightweight per-symbol order-book cache.
 *
 * REQUIRED (real finding from the official .proto, confirmed literally):
 * ProtoOADepthEvent is INCREMENTAL, not a full snapshot:
 *   "newQuotes" = adds/updates (each with a quote id + price + size)
 *   "deletedQuotes" = quote IDs to remove
 * Without reconstructing the book here, every DepthUpdate MarketEvent
 * passed to DomEngine/LiquidityEngine would only reflect ONE incremental
 * change instead of the full current book — silently wrong DOM analysis
 * from the second update onward. This is a lightweight cache (same
 * category as SymbolState), not a new engine or analysis layer: it does
 * no interpretation, just answers "what does the book look like right now"
 * from a stream of adds/removes.
 */
class DepthBookCache {
    data class QuoteLevel(val price: Double, val volume: Double, val isBid: Boolean)

    // symbol -> (quoteId -> level). ConcurrentHashMap of ConcurrentHashMap for thread-safety
    // without a coarse lock — normalization runs on a single ingress path in
    // practice, but this stays safe if that ever changes.
    private val bookBySymbol = ConcurrentHashMap<String, ConcurrentHashMap<Long, QuoteLevel>>()

    fun applyNewQuote(symbol: String, quoteId: Long, level: QuoteLevel) {
        bookBySymbol.getOrPut(symbol) { ConcurrentHashMap() }[quoteId] = level
    }

    fun applyDeletedQuote(symbol: String, quoteId: Long) {
        bookBySymbol[symbol]?.remove(quoteId)
    }

    /** Best-first (highest price first) bid levels, up to [maxLevels]. */
    fun currentBidLevels(symbol: String, maxLevels: Int = 10): List<QuoteLevel> =
        bookBySymbol[symbol]?.values
            ?.filter { it.isBid }
            ?.sortedByDescending { it.price }
            ?.take(maxLevels)
            ?: emptyList()

    /** Best-first (lowest price first) ask levels, up to [maxLevels]. */
    fun currentAskLevels(symbol: String, maxLevels: Int = 10): List<QuoteLevel> =
        bookBySymbol[symbol]?.values
            ?.filter { !it.isBid }
            ?.sortedBy { it.price }
            ?.take(maxLevels)
            ?: emptyList()

    fun quoteCount(symbol: String): Int = bookBySymbol[symbol]?.size ?: 0
}
