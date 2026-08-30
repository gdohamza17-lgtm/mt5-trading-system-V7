import time
import unittest

from bridge_service.protocol import ExecutionResult, ExecutionStatus
from bridge_service.results_cache import ResultsCache


def make_result(cmd_id="cmd-1", status=ExecutionStatus.FILLED):
    return ExecutionResult(cmd_id, status, "1", 100.0, 0.05, 1, None)


class TestResultsCache(unittest.TestCase):
    def test_store_then_lookup_returns_same_result(self):
        cache = ResultsCache(ttl_seconds=300)
        cache.store(make_result())
        found = cache.lookup("cmd-1")
        self.assertIsNotNone(found)
        self.assertEqual(found.status, ExecutionStatus.FILLED)

    def test_lookup_missing_id_returns_none(self):
        cache = ResultsCache(ttl_seconds=300)
        self.assertIsNone(cache.lookup("never-existed"))

    def test_expired_entry_returns_none(self):
        cache = ResultsCache(ttl_seconds=0.05)
        cache.store(make_result())
        time.sleep(0.1)
        self.assertIsNone(cache.lookup("cmd-1"))

    def test_overwrite_replaces_previous_result(self):
        cache = ResultsCache(ttl_seconds=300)
        cache.store(make_result(status=ExecutionStatus.REJECTED))
        cache.store(make_result(status=ExecutionStatus.FILLED))
        self.assertEqual(cache.lookup("cmd-1").status, ExecutionStatus.FILLED)


if __name__ == "__main__":
    unittest.main()
