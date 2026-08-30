import json
import tempfile
import unittest
from pathlib import Path

from bridge_service.file_ipc import FileIpc
from bridge_service.protocol import CommandType, InboundCommand


def make_command(cmd_id="cmd-1"):
    return InboundCommand(
        client_command_id=cmd_id, issued_at_ms=1, type=CommandType.OPEN_POSITION,
        symbol="XAUUSD", direction="BUY", lot=0.05, grid_level=1,
        position_id=None, fraction_to_close=None, reason="test",
    )


class TestFileIpc(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.base = self._tmp.name
        self.ipc = FileIpc(self.base)

    def tearDown(self):
        self._tmp.cleanup()

    def test_folders_created_on_init(self):
        self.assertTrue((Path(self.base) / "commands_inbox").is_dir())
        self.assertTrue((Path(self.base) / "commands_ack").is_dir())
        self.assertTrue((Path(self.base) / "position_events").is_dir())

    def test_write_command_creates_real_readable_file(self):
        cmd = make_command()
        self.ipc.write_command(cmd)
        target = Path(self.base) / "commands_inbox" / "cmd-1.json"
        self.assertTrue(target.exists())
        content = json.loads(target.read_text())
        self.assertEqual(content["clientCommandId"], "cmd-1")
        self.assertEqual(content["type"], "OPEN_POSITION")

    def test_write_command_leaves_no_tmp_file_behind(self):
        # This is the actual atomic-write guarantee under test: no .tmp
        # artifact left over after a successful write.
        self.ipc.write_command(make_command())
        tmp_files = list((Path(self.base) / "commands_inbox").glob("*.tmp"))
        self.assertEqual(tmp_files, [])

    def test_write_command_rejects_path_traversal_id(self):
        # Security regression: clientCommandId crosses the trust boundary
        # from the Android WS client and was previously used unsanitized
        # as a filename -- a traversal id must be rejected, not written
        # outside inbox_dir.
        from bridge_service.file_ipc import InvalidCommandIdError

        cmd = make_command(cmd_id="../../evil")
        with self.assertRaises(InvalidCommandIdError):
            self.ipc.write_command(cmd)
        escaped_path = Path(self.base).parent / "evil.json"
        self.assertFalse(escaped_path.exists())

    def test_write_command_rejects_id_with_path_separator(self):
        from bridge_service.file_ipc import InvalidCommandIdError

        cmd = make_command(cmd_id="sub/dir")
        with self.assertRaises(InvalidCommandIdError):
            self.ipc.write_command(cmd)

    def test_write_command_accepts_uuid_shaped_id(self):
        cmd = make_command(cmd_id="8f14e45f-ceea-4e88-8a5c-9b0b3d1a2f3e")
        self.ipc.write_command(cmd)
        target = Path(self.base) / "commands_inbox" / "8f14e45f-ceea-4e88-8a5c-9b0b3d1a2f3e.json"
        self.assertTrue(target.exists())

    def test_poll_acks_reads_and_deletes_files(self):
        ack_path = Path(self.base) / "commands_ack" / "cmd-1.json"
        ack_path.write_text(json.dumps({
            "clientCommandId": "cmd-1", "status": "FILLED",
            "brokerTicketId": "999", "filledPrice": 100.0, "filledLot": 0.05,
            "executedAtMs": 123, "errorReason": None,
        }))
        results = self.ipc.poll_acks()
        self.assertEqual(len(results), 1)
        self.assertEqual(results[0].client_command_id, "cmd-1")
        self.assertFalse(ack_path.exists())  # must be consumed, not left for reprocessing

    def test_poll_acks_quarantines_unparseable_file_instead_of_crashing(self):
        bad_path = Path(self.base) / "commands_ack" / "broken.json"
        bad_path.write_text("{not valid json")
        results = self.ipc.poll_acks()
        self.assertEqual(results, [])  # doesn't raise, doesn't return garbage
        self.assertFalse(bad_path.exists())  # moved out of the ack dir
        quarantine_files = list((Path(self.base) / "quarantine").glob("*broken.json"))
        self.assertEqual(len(quarantine_files), 1)

    def test_account_snapshot_only_returned_once_per_change(self):
        snap_path = Path(self.base) / "account_snapshot.json"
        snap_path.write_text(json.dumps({"balance": 100.0, "equity": 100.0, "freeMargin": 100.0, "marginLevelPercent": None, "asOfMs": 1}))

        first = self.ipc.read_account_snapshot_if_changed()
        self.assertIsNotNone(first)
        self.assertEqual(first.balance, 100.0)

        second = self.ipc.read_account_snapshot_if_changed()
        self.assertIsNone(second)  # no mtime change, must not re-report the same snapshot

    def test_position_events_read_in_sorted_filename_order(self):
        events_dir = Path(self.base) / "position_events"
        (events_dir / "2_pos.json").write_text(json.dumps({
            "eventType": "UPDATED", "positionId": "1", "symbol": "XAUUSD",
            "currentPnl": 5.0, "asOfMs": 2,
        }))
        (events_dir / "1_pos.json").write_text(json.dumps({
            "eventType": "OPENED", "positionId": "1", "symbol": "XAUUSD",
            "direction": "BUY", "lot": 0.05, "entryPrice": 100.0, "gridLevel": 1, "asOfMs": 1,
        }))
        events = self.ipc.poll_position_events()
        self.assertEqual(len(events), 2)
        self.assertEqual(events[0].event_type.value, "OPENED")  # "1_pos.json" sorts before "2_pos.json"
        self.assertEqual(events[1].event_type.value, "UPDATED")


if __name__ == "__main__":
    unittest.main()
