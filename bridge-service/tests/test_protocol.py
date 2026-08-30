import json
import unittest

from bridge_service.protocol import (
    AccountSnapshot,
    CommandStatusResponse,
    CommandType,
    ExecutionResult,
    ExecutionStatus,
    InboundCommand,
    PositionEvent,
    PositionEventType,
    QueryCommandStatus,
)


class TestInboundCommand(unittest.TestCase):
    def test_parses_open_position_from_kotlin_shaped_json(self):
        # Exact shape BridgeJsonCodec.encodeCommand() on the Kotlin side produces.
        raw = json.dumps({
            "messageType": "EXECUTION_COMMAND",
            "clientCommandId": "abc-123",
            "issuedAtMs": 1730980000000,
            "command": {
                "type": "OPEN_POSITION",
                "symbol": "XAUUSD",
                "direction": "BUY",
                "lot": 0.05,
                "gridLevel": 3,
                "reason": "Layer 3 confirmed",
            }
        })
        cmd = InboundCommand.from_json(raw)
        self.assertEqual(cmd.client_command_id, "abc-123")
        self.assertEqual(cmd.type, CommandType.OPEN_POSITION)
        self.assertEqual(cmd.symbol, "XAUUSD")
        self.assertEqual(cmd.direction, "BUY")
        self.assertEqual(cmd.lot, 0.05)
        self.assertEqual(cmd.grid_level, 3)
        self.assertIsNone(cmd.position_id)

    def test_rejects_wrong_message_type(self):
        raw = json.dumps({"messageType": "SOMETHING_ELSE", "command": {}})
        with self.assertRaises(ValueError):
            InboundCommand.from_json(raw)

    def test_close_position_has_no_lot_or_direction(self):
        raw = json.dumps({
            "messageType": "EXECUTION_COMMAND",
            "clientCommandId": "xyz",
            "issuedAtMs": 1,
            "command": {"type": "CLOSE_POSITION", "positionId": "999", "reason": "test"}
        })
        cmd = InboundCommand.from_json(raw)
        self.assertEqual(cmd.type, CommandType.CLOSE_POSITION)
        self.assertEqual(cmd.position_id, "999")
        self.assertIsNone(cmd.lot)


class TestExecutionResult(unittest.TestCase):
    def test_round_trip_matches_kotlin_field_names(self):
        result = ExecutionResult(
            client_command_id="abc-123",
            status=ExecutionStatus.FILLED,
            broker_ticket_id="555",
            filled_price=2405.32,
            filled_lot=0.05,
            executed_at_ms=1730980000350,
            error_reason=None,
        )
        parsed = json.loads(result.to_json())
        self.assertEqual(parsed["messageType"], "EXECUTION_RESULT")
        self.assertEqual(parsed["clientCommandId"], "abc-123")
        self.assertEqual(parsed["status"], "FILLED")
        self.assertEqual(parsed["brokerTicketId"], "555")
        self.assertEqual(parsed["filledPrice"], 2405.32)
        self.assertIsNone(parsed["errorReason"])

    def test_from_ea_file_json_handles_missing_optional_fields(self):
        obj = {"clientCommandId": "x", "status": "REJECTED", "executedAtMs": 123}
        result = ExecutionResult.from_ea_file_json(obj)
        self.assertEqual(result.status, ExecutionStatus.REJECTED)
        self.assertIsNone(result.broker_ticket_id)
        self.assertIsNone(result.filled_price)


class TestPositionEvent(unittest.TestCase):
    def test_opened_event_round_trip(self):
        obj = {
            "eventType": "OPENED", "positionId": "111", "symbol": "XAUUSD",
            "direction": "BUY", "lot": 0.05, "entryPrice": 2405.32,
            "gridLevel": 3, "asOfMs": 1730980000000,
        }
        event = PositionEvent.from_ea_file_json(obj)
        self.assertEqual(event.event_type, PositionEventType.OPENED)
        self.assertEqual(event.grid_level, 3)  # this is THE gridLevel-tracking checkpoint from testing-plan.md Phase 1
        parsed_back = json.loads(event.to_json())
        self.assertEqual(parsed_back["gridLevel"], 3)


class TestAccountSnapshot(unittest.TestCase):
    def test_round_trip(self):
        snap = AccountSnapshot(balance=828.24, equity=850.10, free_margin=700.0, margin_level_percent=340.5, as_of_ms=1)
        parsed = json.loads(snap.to_json())
        self.assertEqual(parsed["messageType"], "ACCOUNT_SNAPSHOT")
        self.assertEqual(parsed["balance"], 828.24)


class TestQueryCommandStatus(unittest.TestCase):
    def test_parses_query(self):
        raw = json.dumps({"messageType": "QUERY_COMMAND_STATUS", "clientCommandId": "abc-123"})
        query = QueryCommandStatus.from_json(raw)
        self.assertEqual(query.client_command_id, "abc-123")

    def test_status_response_found_includes_result(self):
        result = ExecutionResult("abc-123", ExecutionStatus.FILLED, "1", 100.0, 0.05, 1, None)
        response = CommandStatusResponse("abc-123", "FOUND", result)
        parsed = json.loads(response.to_json())
        self.assertEqual(parsed["state"], "FOUND")
        self.assertEqual(parsed["result"]["status"], "FILLED")

    def test_status_response_unknown_has_null_result(self):
        response = CommandStatusResponse("abc-123", "UNKNOWN", None)
        parsed = json.loads(response.to_json())
        self.assertEqual(parsed["state"], "UNKNOWN")
        self.assertIsNone(parsed["result"])


if __name__ == "__main__":
    unittest.main()
