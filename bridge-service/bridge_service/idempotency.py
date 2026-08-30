"""
Owner: Bridge Service
Per the protocol doc: clientCommandId is the idempotency key. A flaky mobile
connection can cause Android to resend the same command. This store rejects
a duplicate BEFORE it ever reaches the EA/file-drop, so a command is never
executed twice on the real MT5 account.
"""
from __future__ import annotations

import time
from dataclasses import dataclass
from threading import Lock


@dataclass
class _Entry:
    seen_at: float


class IdempotencyStore:
    def __init__(self, ttl_seconds: float = 300.0):
        self._ttl = ttl_seconds
        self._seen: dict[str, _Entry] = {}
        self._lock = Lock()

    def check_and_mark(self, client_command_id: str) -> bool:
        """
        Returns True if this is the FIRST time we've seen this id (caller
        should proceed), False if it's a duplicate within the TTL window
        (caller must NOT re-execute — just re-send the last known result if
        available, or silently ack).
        """
        now = time.time()
        with self._lock:
            self._evict_expired(now)
            if client_command_id in self._seen:
                return False
            self._seen[client_command_id] = _Entry(seen_at=now)
            return True

    def unmark(self, client_command_id: str) -> None:
        """
        Reverses a check_and_mark() that turned out not to correspond to an
        actually-dispatched command (e.g. the inbox write after the mark
        threw an exception). Without this, a write failure permanently
        blackholes that clientCommandId: every legitimate client retry would
        be classified as a duplicate (no cached result exists to resend),
        so the command is silently never executed and the client is never
        told. Only call this when the command is PROVEN not to have reached
        the inbox — never after a successful write.
        """
        with self._lock:
            self._seen.pop(client_command_id, None)

    def was_seen(self, client_command_id: str) -> bool:
        """Non-mutating check — used by QUERY_COMMAND_STATUS to distinguish
        'never received this command at all' (UNKNOWN) from 'received it,
        still waiting on a result' (PENDING)."""
        with self._lock:
            self._evict_expired(time.time())
            return client_command_id in self._seen

    def _evict_expired(self, now: float) -> None:
        expired = [k for k, v in self._seen.items() if now - v.seen_at > self._ttl]
        for k in expired:
            del self._seen[k]
