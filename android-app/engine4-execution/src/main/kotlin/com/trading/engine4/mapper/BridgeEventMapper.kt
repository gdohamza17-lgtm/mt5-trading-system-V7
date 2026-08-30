package com.trading.engine4.mapper

import com.trading.accountstate.model.CriticalEvent
import com.trading.accountstate.model.TradeDirection
import com.trading.engine1.core.EventEnvelope
import com.trading.engine4.model.AccountSnapshotMessage
import com.trading.engine4.model.PositionEventMessage
import com.trading.engine4.model.PositionEventType

/**
 * Owner: Engine 4 egress into Account State Layer.
 *
 * IMPORTANT ARCHITECTURAL NOTE (per the corrected design): AccountState/
 * GridState truth now comes from MT5 (via this bridge), NOT from cTrader.
 * This mapper reuses accountstate.model.CriticalEvent — the SAME contract
 * Account State Layer already exposed — so AccountStateLayer itself needed
 * no new types, only a new event source calling into it. See
 * AccountStateLayer.ingest() (updated) for the ingress point this feeds.
 */
object BridgeEventMapper {

    private var sequenceCounter = 0L

    fun toCriticalEvent(msg: PositionEventMessage): CriticalEvent {
        val envelope = envelopeFor(msg.asOfMs, streamId = "mt5-bridge-position")
        return when (msg.eventType) {
            PositionEventType.OPENED -> CriticalEvent.PositionOpened(
                envelope = envelope,
                positionId = msg.positionId,
                symbol = msg.symbol,
                direction = TradeDirection.valueOf(requireNotNull(msg.direction) { "OPENED position event missing direction" }),
                lot = requireNotNull(msg.lot) { "OPENED position event missing lot" },
                entryPrice = requireNotNull(msg.entryPrice) { "OPENED position event missing entryPrice" },
                gridLevel = requireNotNull(msg.gridLevel) { "OPENED position event missing gridLevel" }
            )
            PositionEventType.UPDATED -> CriticalEvent.PositionUpdated(
                envelope = envelope,
                positionId = msg.positionId,
                currentPnl = requireNotNull(msg.currentPnl) { "UPDATED position event missing currentPnl" },
                lot = msg.lot // P0-5: nullable by design -- see CriticalEvent.PositionUpdated kdoc
            )
            PositionEventType.CLOSED -> CriticalEvent.PositionClosed(
                envelope = envelope,
                positionId = msg.positionId
            )
        }
    }

    fun toCriticalEvent(msg: AccountSnapshotMessage): CriticalEvent =
        CriticalEvent.AccountSnapshot(
            envelope = envelopeFor(msg.asOfMs, streamId = "mt5-bridge-account"),
            balance = msg.balance,
            equity = msg.equity,
            freeMargin = msg.freeMargin,
            marginLevelPercent = msg.marginLevelPercent
        )

    private fun envelopeFor(asOfMs: Long, streamId: String): EventEnvelope<Unit> = EventEnvelope(
        exchangeTs = asOfMs, // MT5-side timestamp, closest equivalent to "exchange time" here
        receivedAtMs = System.currentTimeMillis(),
        receivedAtNs = System.nanoTime(),
        sequenceId = sequenceCounter++,
        streamId = streamId,
        payload = Unit
    )
}
