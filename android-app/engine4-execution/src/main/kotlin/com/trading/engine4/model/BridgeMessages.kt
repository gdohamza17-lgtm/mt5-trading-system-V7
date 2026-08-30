package com.trading.engine4.model

/**
 * Owner: Engine 4 (Execution) — mirrors mt5-bridge-protocol.md exactly.
 * These are plain Kotlin data classes; JSON (de)serialization happens in
 * BridgeJsonCodec using org.json (already bundled on Android, no extra
 * dependency needed).
 */

// --- Outbound: Android -> Bridge Service -> EA ---

enum class BridgeCommandType { OPEN_POSITION, CLOSE_POSITION, CLOSE_BASKET, PARTIAL_CLOSE_BASKET }

data class OutboundCommand(
    val clientCommandId: String, // UUID — REQUIRED for idempotency, see protocol doc section 4.1
    val issuedAtMs: Long,
    val type: BridgeCommandType,
    val symbol: String,
    val direction: String?,       // "BUY" / "SELL". null only for CLOSE_POSITION (resolved from positionId by the bridge/EA). P0-3 fix (this round): CLOSE_BASKET and PARTIAL_CLOSE_BASKET now populate this -- previously always null for both, which is exactly what let a basket-close ambiguously affect both directions on the same symbol.
    val lot: Double?,
    val gridLevel: Int?,
    val positionId: String?,      // for CLOSE_POSITION
    val fractionToClose: Double?, // for PARTIAL_CLOSE_BASKET
    val reason: String
)

// --- Inbound: EA -> Bridge Service -> Android ---

enum class ExecutionStatus { FILLED, REJECTED, PARTIAL_FILL, FAILED }

data class ExecutionResultMessage(
    val clientCommandId: String,
    val status: ExecutionStatus,
    val brokerTicketId: String?,
    val filledPrice: Double?,
    val filledLot: Double?,
    val executedAtMs: Long,
    val errorReason: String?
)

enum class PositionEventType { OPENED, UPDATED, CLOSED }

data class PositionEventMessage(
    val eventType: PositionEventType,
    val positionId: String,
    val symbol: String,
    val direction: String?,   // present for OPENED
    val lot: Double?,         // present for OPENED and, since P0-5, for UPDATED too when volume changed (partial close)
    val entryPrice: Double?,  // present for OPENED
    val gridLevel: Int?,      // present for OPENED
    val currentPnl: Double?,  // present for UPDATED
    val asOfMs: Long
)

data class AccountSnapshotMessage(
    val balance: Double,
    val equity: Double,
    val freeMargin: Double,
    val marginLevelPercent: Double?,
    val asOfMs: Long
)

/** Discriminates which inbound message type arrived, before parsing the specific body. */
enum class InboundMessageType { EXECUTION_RESULT, POSITION_EVENT, ACCOUNT_SNAPSHOT, COMMAND_STATUS_RESPONSE, UNKNOWN }

// --- QUERY_COMMAND_STATUS (added per audit — closes the "timeout with no
// later resolution" gap documented in bridge-service/README.md) ---

enum class CommandStatusState { FOUND, PENDING, UNKNOWN }

data class CommandStatusResponseMessage(
    val clientCommandId: String,
    val state: CommandStatusState,
    val result: ExecutionResultMessage?
)
