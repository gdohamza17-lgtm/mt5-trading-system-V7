package com.trading.engine2.model

import com.trading.engine1.core.EventEnvelope

/**
 * Owner: Normalization boundary (Engine 2 ingress)
 * Contract: this is the ONLY thing that crosses Bridge 2 (Normalization -> Analysis).
 * Every DOM/Flow/Liquidity/Microstructure engine below consumes ONLY this
 * type — none of them are allowed to see RawWireEvent or know Engine 1 exists.
 */
sealed class MarketEvent {
    abstract val envelope: EventEnvelope<Unit>
    abstract val symbol: String

    data class QuoteTick(
        override val envelope: EventEnvelope<Unit>,
        override val symbol: String,
        val bid: Double,
        val ask: Double,
        val bidVolume: Double,
        val askVolume: Double
    ) : MarketEvent() {
        val spread: Double get() = ask - bid
        /** Volume-weighted microprice — a truer "fair price" than the mid when the book is imbalanced. */
        val microprice: Double get() =
            if (bidVolume + askVolume == 0.0) (bid + ask) / 2.0
            else (bid * askVolume + ask * bidVolume) / (bidVolume + askVolume)
    }

    data class DepthLevel(val price: Double, val volume: Double)

    data class DepthUpdate(
        override val envelope: EventEnvelope<Unit>,
        override val symbol: String,
        val bidLevels: List<DepthLevel>, // best-first
        val askLevels: List<DepthLevel>  // best-first
    ) : MarketEvent()
}
