package com.trading.engine4.mapper

import com.trading.engine3.model.ExecutionCommand
import com.trading.engine4.model.BridgeCommandType
import com.trading.engine4.model.OutboundCommand
import java.util.UUID

/**
 * Owner: Engine 4 ingress from Engine 3.
 * Engine 3 never knows this mapping exists — it only produces
 * ExecutionCommand (Bridge 5 contract) and knows nothing about MT5, JSON,
 * or WebSockets. This mapper is the ONLY place that translates Decision's
 * abstract command into the concrete wire format for one specific
 * execution venue (MT5 bridge). Swapping execution venues later means
 * writing a new mapper here, not touching Engine 3 at all.
 */
object ExecutionCommandMapper {

    fun toOutbound(command: ExecutionCommand, nowMs: Long, clientCommandId: String = command.clientCommandId): OutboundCommand? =
        when (command) {
            is ExecutionCommand.OpenPosition -> OutboundCommand(
                clientCommandId = clientCommandId,
                issuedAtMs = nowMs,
                type = BridgeCommandType.OPEN_POSITION,
                symbol = command.symbol,
                direction = command.direction.name,
                lot = command.lot,
                gridLevel = command.gridLevel,
                positionId = null,
                fractionToClose = null,
                reason = command.reason
            )

            is ExecutionCommand.ClosePosition -> OutboundCommand(
                clientCommandId = clientCommandId,
                issuedAtMs = nowMs,
                type = BridgeCommandType.CLOSE_POSITION,
                symbol = "", // resolved by the bridge/EA from positionId — symbol not strictly needed here
                direction = null,
                lot = null,
                gridLevel = null,
                positionId = command.positionId,
                fractionToClose = null,
                reason = command.reason
            )

            is ExecutionCommand.CloseBasket -> OutboundCommand(
                clientCommandId = clientCommandId,
                issuedAtMs = nowMs,
                type = BridgeCommandType.CLOSE_BASKET,
                symbol = command.symbol,
                direction = command.direction.name, // P0-3 fix: previously hardcoded null -- see OutboundCommand.direction's updated comment
                lot = null,
                gridLevel = null,
                positionId = null,
                fractionToClose = null,
                reason = command.reason
            )

            is ExecutionCommand.PartialCloseBasket -> OutboundCommand(
                clientCommandId = clientCommandId,
                issuedAtMs = nowMs,
                type = BridgeCommandType.PARTIAL_CLOSE_BASKET,
                symbol = command.symbol,
                direction = command.direction.name, // P0-3 fix: previously hardcoded null
                lot = null,
                gridLevel = null,
                positionId = null,
                fractionToClose = command.fractionToClose,
                reason = command.reason
            )

            // NoAction never reaches the wire — there is nothing to send.
            // Handled explicitly (returns null) rather than falling through,
            // so a future new ExecutionCommand subtype causes a compile
            // error here instead of being silently ignored.
            is ExecutionCommand.NoAction -> null
        }
}
