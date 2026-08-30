package com.trading.engine1

import com.trading.engine1.core.EventBus
import com.trading.engine1.core.RawWireEvent

/**
 * Owner: Receiving region (per master spec section 15)
 *
 * Deliberately exposes TWO separate entry points instead of one combined
 * function — this split is intentional and must not be merged:
 *   - onRawMarketEvent   : quotes / depth      -> EventBus.market (non-blocking)
 *   - onRawCriticalEvent : account/position/order -> EventBus.critical (suspend, no drops)
 *
 * This class does NOT normalize, analyze, or interpret anything. It only
 * routes a decoded RawWireEvent to the correct EventBus lane. Turning
 * RawWireEvent into a MarketEvent (QuoteTick, DepthUpdate, etc) is
 * QuoteNormalizer's job, one boundary further down — not this class's job.
 *
 * FIX (per audit — real protoc binding): the old PayloadCategory-based
 * isCritical() classifier was removed. It was designed around cTrader
 * account/position/order events being routed to the critical lane — but
 * per the confirmed execution-venue decision, AccountState/GridState truth
 * now comes from the MT5 Bridge (Engine 4), not cTrader. CTraderSocketClient
 * currently routes everything non-handshake through onRawMarketEvent only
 * (see its routeAsRawWireEvent() doc comment). If cTrader-side account/
 * position events are ever needed again for some other purpose, reintroduce
 * a real Int-based classifier here using the actual ProtoOAPayloadTypes
 * constants for those message types — do not resurrect the old enum.
 */
class MarketDataLayer(private val eventBus: EventBus) {

    /**
     * Route for quotes/depth. Non-blocking by design — this function must
     * never suspend, since it sits directly in the HOT PATH read loop.
     */
    fun onRawMarketEvent(event: RawWireEvent) {
        val delivered = eventBus.publishMarket(event)
        if (!delivered) {
            // Overflow buffer briefly full — by policy (section 37) we accept
            // dropping the oldest buffered *market* event rather than blocking
            // the read loop. This must never happen for critical events —
            // see onRawCriticalEvent below, which is suspend and never drops.
        }
    }

    /**
     * Route for account/position/order/execution events. Suspends under
     * backpressure rather than ever silently dropping data. Currently
     * unused by CTraderSocketClient (see class doc) but kept available —
     * the EventBus.critical lane contract itself hasn't changed.
     */
    suspend fun onRawCriticalEvent(event: RawWireEvent) {
        eventBus.publishCritical(event)
    }
}
