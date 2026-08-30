"""
Owner: Bridge Service
Mirrors mt5-bridge-protocol.md exactly, and must stay in lockstep with the
Kotlin side (engine4/model/BridgeMessages.kt + BridgeJsonCodec.kt). If you
change a field here, change it there too — there is no shared schema file,
so this comment is the enforcement mechanism.
"""
from __future__ import annotations

import json
import time
from dataclasses import dataclass, asdict
from enum import Enum
from typing import Optional


class CommandType(str, Enum):
    OPEN_POSITION = "OPEN_POSITION"
    CLOSE_POSITION = "CLOSE_POSITION"
    CLOSE_BASKET = "CLOSE_BASKET"
    PARTIAL_CLOSE_BASKET = "PARTIAL_CLOSE_BASKET"


class ExecutionStatus(str, Enum):
    FILLED = "FILLED"
    REJECTED = "REJECTED"
    PARTIAL_FILL = "PARTIAL_FILL"
    FAILED = "FAILED"


class PositionEventType(str, Enum):
    OPENED = "OPENED"
    UPDATED = "UPDATED"
    CLOSED = "CLOSED"


@dataclass
class InboundCommand:
    """What arrives from Android over the WebSocket."""
    client_command_id: str
    issued_at_ms: int
    type: CommandType
    symbol: str
    direction: Optional[str]
    lot: Optional[float]
    grid_level: Optional[int]
    position_id: Optional[str]
    fraction_to_close: Optional[float]
    reason: str

    @staticmethod
    def from_json(raw: str) -> "InboundCommand":
        obj = json.loads(raw)
        if obj.get("messageType") != "EXECUTION_COMMAND":
            raise ValueError(f"Expected messageType=EXECUTION_COMMAND, got {obj.get('messageType')!r}")
        cmd = obj["command"]
        return InboundCommand(
            client_command_id=obj["clientCommandId"],
            issued_at_ms=obj["issuedAtMs"],
            type=CommandType(cmd["type"]),
            symbol=cmd.get("symbol", ""),
            direction=cmd.get("direction"),
            lot=cmd.get("lot"),
            grid_level=cmd.get("gridLevel"),
            position_id=cmd.get("positionId"),
            fraction_to_close=cmd.get("fractionToClose"),
            reason=cmd.get("reason", ""),
        )

    def to_ea_file_json(self) -> dict:
        """Shape written to commands_inbox/{clientCommandId}.json for the EA to read."""
        return {
            "clientCommandId": self.client_command_id,
            "issuedAtMs": self.issued_at_ms,
            "type": self.type.value,
            "symbol": self.symbol,
            "direction": self.direction,
            "lot": self.lot,
            "gridLevel": self.grid_level,
            "positionId": self.position_id,
            "fractionToClose": self.fraction_to_close,
            "reason": self.reason,
        }


@dataclass
class QueryCommandStatus:
    """Inbound from Android: 'what happened to this clientCommandId?' —
    used after a client-side timeout, per the documented gap where a late
    ack has nowhere to go on the Kotlin side. Added per the audit's
    QUERY_COMMAND_STATUS decision."""
    client_command_id: str

    @staticmethod
    def from_json(raw: str) -> "QueryCommandStatus":
        obj = json.loads(raw)
        if obj.get("messageType") != "QUERY_COMMAND_STATUS":
            raise ValueError(f"Expected messageType=QUERY_COMMAND_STATUS, got {obj.get('messageType')!r}")
        return QueryCommandStatus(client_command_id=obj["clientCommandId"])


@dataclass
class CommandStatusResponse:
    """Outbound: answers a QueryCommandStatus. `state` is one of:
    FOUND (result is populated), PENDING (still in inbox/processing on the
    EA side, no result yet), UNKNOWN (never seen this id at all — e.g. it
    was never actually written to inbox due to a connection drop before send)."""
    client_command_id: str
    state: str  # "FOUND" | "PENDING" | "UNKNOWN"
    result: "ExecutionResult | None"

    def to_json(self) -> str:
        return json.dumps({
            "messageType": "COMMAND_STATUS_RESPONSE",
            "clientCommandId": self.client_command_id,
            "state": self.state,
            "result": json.loads(self.result.to_json()) if self.result else None,
        })


@dataclass
class ExecutionResult:
    """What the EA reports back after attempting a command — sent to Android as-is."""
    client_command_id: str
    status: ExecutionStatus
    broker_ticket_id: Optional[str]
    filled_price: Optional[float]
    filled_lot: Optional[float]
    executed_at_ms: int
    error_reason: Optional[str]

    @staticmethod
    def from_ea_file_json(obj: dict) -> "ExecutionResult":
        return ExecutionResult(
            client_command_id=obj["clientCommandId"],
            status=ExecutionStatus(obj["status"]),
            broker_ticket_id=obj.get("brokerTicketId"),
            filled_price=obj.get("filledPrice"),
            filled_lot=obj.get("filledLot"),
            executed_at_ms=obj.get("executedAtMs", int(time.time() * 1000)),
            error_reason=obj.get("errorReason"),
        )

    def to_json(self) -> str:
        return json.dumps({
            "messageType": "EXECUTION_RESULT",
            "clientCommandId": self.client_command_id,
            "status": self.status.value,
            "brokerTicketId": self.broker_ticket_id,
            "filledPrice": self.filled_price,
            "filledLot": self.filled_lot,
            "executedAtMs": self.executed_at_ms,
            "errorReason": self.error_reason,
        })


@dataclass
class PositionEvent:
    event_type: PositionEventType
    position_id: str
    symbol: str
    direction: Optional[str]
    lot: Optional[float]
    entry_price: Optional[float]
    grid_level: Optional[int]
    current_pnl: Optional[float]
    as_of_ms: int

    @staticmethod
    def from_ea_file_json(obj: dict) -> "PositionEvent":
        return PositionEvent(
            event_type=PositionEventType(obj["eventType"]),
            position_id=obj["positionId"],
            symbol=obj["symbol"],
            direction=obj.get("direction"),
            lot=obj.get("lot"),
            entry_price=obj.get("entryPrice"),
            grid_level=obj.get("gridLevel"),
            current_pnl=obj.get("currentPnl"),
            as_of_ms=obj.get("asOfMs", int(time.time() * 1000)),
        )

    def to_json(self) -> str:
        return json.dumps({
            "messageType": "POSITION_EVENT",
            "eventType": self.event_type.value,
            "positionId": self.position_id,
            "symbol": self.symbol,
            "direction": self.direction,
            "lot": self.lot,
            "entryPrice": self.entry_price,
            "gridLevel": self.grid_level,
            "currentPnl": self.current_pnl,
            "asOfMs": self.as_of_ms,
        })


@dataclass
class AccountSnapshot:
    balance: float
    equity: float
    free_margin: float
    margin_level_percent: Optional[float]
    as_of_ms: int

    @staticmethod
    def from_ea_file_json(obj: dict) -> "AccountSnapshot":
        return AccountSnapshot(
            balance=obj["balance"],
            equity=obj["equity"],
            free_margin=obj["freeMargin"],
            margin_level_percent=obj.get("marginLevelPercent"),
            as_of_ms=obj.get("asOfMs", int(time.time() * 1000)),
        )

    def to_json(self) -> str:
        return json.dumps({
            "messageType": "ACCOUNT_SNAPSHOT",
            "balance": self.balance,
            "equity": self.equity,
            "freeMargin": self.free_margin,
            "marginLevelPercent": self.margin_level_percent,
            "asOfMs": self.as_of_ms,
        })
