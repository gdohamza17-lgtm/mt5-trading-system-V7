import time
import unittest

from bridge_service.idempotency import IdempotencyStore


class TestIdempotencyStore(unittest.TestCase):
    def test_first_seen_returns_true(self):
        store = IdempotencyStore(ttl_seconds=300)
        self.assertTrue(store.check_and_mark("cmd-1"))

    def test_duplicate_within_ttl_returns_false(self):
        store = IdempotencyStore(ttl_seconds=300)
        self.assertTrue(store.check_and_mark("cmd-1"))
        # This is THE core safety property the whole bridge depends on:
        # a retried command must never be re-executed.
        self.assertFalse(store.check_and_mark("cmd-1"))
        self.assertFalse(store.check_and_mark("cmd-1"))  # still false on 3rd attempt

    def test_expired_entry_is_treated_as_new(self):
        store = IdempotencyStore(ttl_seconds=0.05)
        self.assertTrue(store.check_and_mark("cmd-1"))
        time.sleep(0.1)
        self.assertTrue(store.check_and_mark("cmd-1"))  # TTL passed, allowed again

    def test_was_seen_does_not_mutate_state(self):
        store = IdempotencyStore(ttl_seconds=300)
        self.assertFalse(store.was_seen("cmd-1"))
        store.check_and_mark("cmd-1")
        self.assertTrue(store.was_seen("cmd-1"))
        # calling was_seen() repeatedly must not itself count as a "mark"
        self.assertTrue(store.was_seen("cmd-1"))
        self.assertTrue(store.was_seen("cmd-1"))

    def test_unmark_allows_a_legitimate_retry_after_a_failed_write(self):
        # Regression test for: server._handle_command() used to call
        # check_and_mark() BEFORE file_ipc.write_command(), so a write
        # failure (disk full, permission error, bad path) left the id
        # permanently marked "seen" with nothing in the results cache --
        # every future retry of that exact clientCommandId would then be
        # silently dropped as a "duplicate", losing the command forever.
        store = IdempotencyStore(ttl_seconds=300)
        self.assertTrue(store.check_and_mark("cmd-1"))  # first attempt: marked
        store.unmark("cmd-1")  # the simulated write after marking it failed
        # a client retry with the SAME id must now be treated as new, not a duplicate
        self.assertTrue(store.check_and_mark("cmd-1"))

    def test_unmark_of_unknown_id_is_a_safe_noop(self):
        store = IdempotencyStore(ttl_seconds=300)
        store.unmark("never-seen")  # must not raise
        self.assertTrue(store.check_and_mark("never-seen"))

    def test_different_ids_are_independent(self):
        store = IdempotencyStore(ttl_seconds=300)
        self.assertTrue(store.check_and_mark("cmd-1"))
        self.assertTrue(store.check_and_mark("cmd-2"))
        self.assertFalse(store.check_and_mark("cmd-1"))
        self.assertFalse(store.check_and_mark("cmd-2"))


if __name__ == "__main__":
    unittest.main()
