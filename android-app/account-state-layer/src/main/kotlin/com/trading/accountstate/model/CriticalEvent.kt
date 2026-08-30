package com.trading.accountstate.model

import com.trading.engine1.core.EventEnvelope

/**
 * Owner: Account State Layer ingress (CriticalEventNormalizer produces these
 * from RawWireEvent — mirrors how QuoteNormalizer produces MarketEvent for
 * Engine 2, but for the CRITICAL lane of EventBus instead of the market lane).
 */
sealed class CriticalEvent {
    abstract val envelope: EventEnvelope<Unit>

    data class AccountSnapshot(
        override val envelope: EventEnvelope<Unit>,
        val balance: Double,
        val equity: Double,
        val freeMargin: Double,
        val marginLevelPercent: Double?
    ) : CriticalEvent()

    data class PositionOpened(
        override val envelope: EventEnvelope<Unit>,
        val positionId: String,
        val symbol: String,
        val direction: TradeDirection,
        val lot: Double,
        val entryPrice: Double,
        val gridLevel: Int
    ) : CriticalEvent()

    data class PositionUpdated(
        override val envelope: EventEnvelope<Unit>,
        val positionId: String,
        val currentPnl: Double,
        // P0-5 fix: previously this event could only ever carry PnL, so a
        // partial close (which sends an UPDATED, not a fresh OPENED) had
        // no way to tell PositionStore the position's volume had changed
        // -- the stored lot silently stayed at its original, pre-partial-
        // close value forever. Null means "this particular UPDATED didn't
        // report a volume" (e.g. a pure PnL-drift refresh from a source
        // that doesn't resend it) -- NOT "volume is now zero/unknown".
        val lot: Double? = null
    ) : CriticalEvent()

    data class PositionClosed(
        override val envelope: EventEnvelope<Unit>,
        val positionId: String
    ) : CriticalEvent()
}
