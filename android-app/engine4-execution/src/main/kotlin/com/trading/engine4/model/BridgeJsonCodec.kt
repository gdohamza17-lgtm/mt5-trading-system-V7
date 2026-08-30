package com.trading.engine4.model

import org.json.JSONObject

/**
 * Owner: Engine 4
 * Deliberately explicit (no reflection-based serialization library) so the
 * exact wire shape always matches mt5-bridge-protocol.md precisely and any
 * mismatch is a visible compile/parse error, not a silent field rename.
 */
object BridgeJsonCodec {

    fun encodeCommand(cmd: OutboundCommand): String {
        val json = JSONObject()
        json.put("messageType", "EXECUTION_COMMAND")
        json.put("clientCommandId", cmd.clientCommandId)
        json.put("issuedAtMs", cmd.issuedAtMs)

        val commandJson = JSONObject()
        commandJson.put("type", cmd.type.name)
        commandJson.put("symbol", cmd.symbol)
        cmd.direction?.let { commandJson.put("direction", it) }
        cmd.lot?.let { commandJson.put("lot", it) }
        cmd.gridLevel?.let { commandJson.put("gridLevel", it) }
        cmd.positionId?.let { commandJson.put("positionId", it) }
        cmd.fractionToClose?.let { commandJson.put("fractionToClose", it) }
        commandJson.put("reason", cmd.reason)

        json.put("command", commandJson)
        return json.toString()
    }

    fun inboundMessageType(raw: String): InboundMessageType = try {
        when (JSONObject(raw).optString("messageType")) {
            "EXECUTION_RESULT" -> InboundMessageType.EXECUTION_RESULT
            "POSITION_EVENT" -> InboundMessageType.POSITION_EVENT
            "ACCOUNT_SNAPSHOT" -> InboundMessageType.ACCOUNT_SNAPSHOT
            "COMMAND_STATUS_RESPONSE" -> InboundMessageType.COMMAND_STATUS_RESPONSE
            else -> InboundMessageType.UNKNOWN
        }
    } catch (e: Exception) {
        InboundMessageType.UNKNOWN
    }

    fun encodeStatusQuery(clientCommandId: String): String {
        val json = JSONObject()
        json.put("messageType", "QUERY_COMMAND_STATUS")
        json.put("clientCommandId", clientCommandId)
        return json.toString()
    }

    fun decodeStatusResponse(raw: String): CommandStatusResponseMessage {
        val j = JSONObject(raw)
        val resultJson = j.optJSONObject("result")
        val result = resultJson?.let {
            ExecutionResultMessage(
                clientCommandId = it.getString("clientCommandId"),
                status = ExecutionStatus.valueOf(it.getString("status")),
                brokerTicketId = it.optString("brokerTicketId", null),
                filledPrice = if (it.has("filledPrice") && !it.isNull("filledPrice")) it.getDouble("filledPrice") else null,
                filledLot = if (it.has("filledLot") && !it.isNull("filledLot")) it.getDouble("filledLot") else null,
                executedAtMs = it.getLong("executedAtMs"),
                errorReason = it.optString("errorReason", null)
            )
        }
        return CommandStatusResponseMessage(
            clientCommandId = j.getString("clientCommandId"),
            state = CommandStatusState.valueOf(j.getString("state")),
            result = result
        )
    }

    fun decodeExecutionResult(raw: String): ExecutionResultMessage {
        val j = JSONObject(raw)
        return ExecutionResultMessage(
            clientCommandId = j.getString("clientCommandId"),
            status = ExecutionStatus.valueOf(j.getString("status")),
            brokerTicketId = j.optString("brokerTicketId", null),
            filledPrice = if (j.isNull("filledPrice") || !j.has("filledPrice")) null else j.getDouble("filledPrice"),
            filledLot = if (j.isNull("filledLot") || !j.has("filledLot")) null else j.getDouble("filledLot"),
            executedAtMs = j.getLong("executedAtMs"),
            errorReason = j.optString("errorReason", null)
        )
    }

    fun decodePositionEvent(raw: String): PositionEventMessage {
        val j = JSONObject(raw)
        return PositionEventMessage(
            eventType = PositionEventType.valueOf(j.getString("eventType")),
            positionId = j.getString("positionId"),
            symbol = j.getString("symbol"),
            direction = j.optString("direction", null),
            lot = if (j.has("lot") && !j.isNull("lot")) j.getDouble("lot") else null,
            entryPrice = if (j.has("entryPrice") && !j.isNull("entryPrice")) j.getDouble("entryPrice") else null,
            gridLevel = if (j.has("gridLevel") && !j.isNull("gridLevel")) j.getInt("gridLevel") else null,
            currentPnl = if (j.has("currentPnl") && !j.isNull("currentPnl")) j.getDouble("currentPnl") else null,
            asOfMs = j.getLong("asOfMs")
        )
    }

    fun decodeAccountSnapshot(raw: String): AccountSnapshotMessage {
        val j = JSONObject(raw)
        return AccountSnapshotMessage(
            balance = j.getDouble("balance"),
            equity = j.getDouble("equity"),
            freeMargin = j.getDouble("freeMargin"),
            marginLevelPercent = if (j.has("marginLevelPercent") && !j.isNull("marginLevelPercent")) j.getDouble("marginLevelPercent") else null,
            asOfMs = j.getLong("asOfMs")
        )
    }
}
