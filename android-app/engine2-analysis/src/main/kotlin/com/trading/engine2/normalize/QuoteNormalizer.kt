package com.trading.engine2.normalize

import com.trading.engine1.codec.ProtoOAPayloadTypes
import com.trading.engine1.core.RawWireEvent
import com.trading.engine1.symbols.SymbolRegistry
import com.trading.engine2.model.MarketEvent
import com.xtrader.protocol.openapi.v2.ProtoOADepthEvent
import com.xtrader.protocol.openapi.v2.ProtoOASpotEvent

/**
 * Owner: Normalization boundary (Engine 2 ingress) — THE ONLY place allowed
 * to turn a RawWireEvent into a MarketEvent (per master spec section 15).
 *
 * REAL BINDING (per audit — protoc output confirmed, field names verified
 * literally against the official .proto source before writing this):
 *
 *   1. symbolId -> symbolName via [[SymbolRegistry]] (populated by Engine 1
 *      before any subscription).
 *   2. Fixed-point price (uint64, "123000 means 1.23" per the official
 *      .proto comment) -> real double via PRICE_SCALE.
 *   3. ProtoOADepthQuote.size ("in cents" per the official .proto comment)
 *      -> real volume via VOLUME_SCALE.
 *   4. ProtoOADepthEvent is INCREMENTAL (newQuotes = add/update,
 *      deletedQuotes = remove by id) — [[DepthBookCache]] reconstructs the
 *      current full book before this class emits a DepthUpdate.
 *   5. ProtoOASpotEvent carries NO volume field — [[SymbolState]] caches
 *      the latest known top-of-book volume from depth updates so QuoteTick
 *      still gets a real (not always-zero) value for its volume-weighted
 *      microprice.
 */
class QuoteNormalizer(
    private val freshnessGuard: FreshnessGuard,
    private val sequenceTracker: SequenceTracker,
    private val symbolRegistry: SymbolRegistry,
    private val symbolState: SymbolState,
    private val depthBookCache: DepthBookCache
) {
    fun normalize(raw: RawWireEvent, nowMs: Long): MarketEvent? {
        val seqResult = sequenceTracker.onEvent(raw.envelope.streamId, raw.envelope.sequenceId)
        if (seqResult == SequenceResult.OUT_OF_ORDER) return null

        return when (raw) {
            is RawWireEvent.UnmappedProto -> when (raw.payloadType) {
                ProtoOAPayloadTypes.SPOT_EVENT -> normalizeSpotEvent(raw, nowMs)
                ProtoOAPayloadTypes.DEPTH_EVENT -> normalizeDepthEvent(raw, nowMs)
                else -> null // not a market data type this class handles
            }
            is RawWireEvent.Heartbeat -> null
            is RawWireEvent.ConnectionSignal -> null
        }
    }

    private fun normalizeSpotEvent(raw: RawWireEvent.UnmappedProto, nowMs: Long): MarketEvent.QuoteTick? {
        val decoded = ProtoOASpotEvent.parseFrom(raw.rawBytes)
        val symbolName = symbolRegistry.nameFor(decoded.symbolId) ?: return null // unresolvable id — drop + would log in production, never guess a name

        if (!freshnessGuard.isFreshQuote(raw.envelope.receivedAtMs, nowMs)) return null

        // Both bid and ask are `optional` per the .proto — a single spot
        // event might update only one side. We require both to build a
        // complete QuoteTick; a partial update is dropped rather than
        // guessing the missing side from stale state.
        if (!decoded.hasBid() || !decoded.hasAsk()) return null

        val (cachedBidVol, cachedAskVol) = symbolState.latestVolumes(symbolName)

        return MarketEvent.QuoteTick(
            envelope = raw.envelope,
            symbol = symbolName,
            bid = fixedPointToPrice(decoded.bid),
            ask = fixedPointToPrice(decoded.ask),
            bidVolume = cachedBidVol,
            askVolume = cachedAskVol
        )
    }

    private fun normalizeDepthEvent(raw: RawWireEvent.UnmappedProto, nowMs: Long): MarketEvent.DepthUpdate? {
        val decoded = ProtoOADepthEvent.parseFrom(raw.rawBytes)
        val symbolName = symbolRegistry.nameFor(decoded.symbolId) ?: return null

        for (quote in decoded.newQuotesList) {
            val isBid = quote.hasBid()
            val isAsk = quote.hasAsk()
            if (!isBid && !isAsk) continue // malformed entry — neither side set, skip rather than guess
            val price = fixedPointToPrice(if (isBid) quote.bid else quote.ask)
            val volume = centsToVolume(quote.size)
            depthBookCache.applyNewQuote(symbolName, quote.id, DepthBookCache.QuoteLevel(price, volume, isBid))
        }
        for (deletedId in decoded.deletedQuotesList) {
            depthBookCache.applyDeletedQuote(symbolName, deletedId)
        }

        val bidLevels = depthBookCache.currentBidLevels(symbolName).map { MarketEvent.DepthLevel(it.price, it.volume) }
        val askLevels = depthBookCache.currentAskLevels(symbolName).map { MarketEvent.DepthLevel(it.price, it.volume) }

        // Feed SymbolState so a QuoteTick built moments later (or before,
        // depending on arrival order) has a real top-of-book volume to use.
        symbolState.updateFromDepth(
            symbol = symbolName,
            bestBidVolume = bidLevels.firstOrNull()?.volume ?: 0.0,
            bestAskVolume = askLevels.firstOrNull()?.volume ?: 0.0,
            nowMs = nowMs
        )

        return MarketEvent.DepthUpdate(raw.envelope, symbolName, bidLevels, askLevels)
    }

    /** Confirmed from the official .proto comment: "123000 means 1.23, 53423782 means 534.23782". */
    fun fixedPointToPrice(rawValue: Long): Double = rawValue / PRICE_SCALE

    /** ProtoOADepthQuote.size documented as "in cents" — same fixed-point pattern as price. */
    fun centsToVolume(rawSize: Long): Double = rawSize / VOLUME_SCALE

    companion object {
        const val PRICE_SCALE = 100_000.0
        const val VOLUME_SCALE = 100.0
    }
}
