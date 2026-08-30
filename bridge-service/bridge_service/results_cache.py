"""
Owner: Bridge Service
Stores every ExecutionResult the EA reports, for a while, independent of
whether a client was connected to receive it live. This is what makes
QUERY_COMMAND_STATUS possible: if Android times out waiting for an ack
(per the documented gap in mt5-bridge-protocol.md) and reconnects later, it
can ask "what actually happened to clientCommandId X?" instead of never
knowing.
"""
from __future__ import annotations

import time
from threading import Lock

from .protocol import ExecutionResult


class ResultsCache:
    def __init__(self, ttl_seconds: float = 1800.0):  # 30 minutes — long enough to outlast any reasonable reconnect gap
        self._ttl = ttl_seconds
        self._results: dict[str, tuple[float, ExecutionResult]] = {}
        self._lock = Lock()

    def store(self, result: ExecutionResult) -> None:
        with self._lock:
            self._evict_expired()
            self._results[result.client_command_id] = (time.time(), result)

    def lookup(self, client_command_id: str) -> ExecutionResult | None:
        with self._lock:
            self._evict_expired()
            entry = self._results.get(client_command_id)
            return entry[1] if entry else None

    def _evict_expired(self) -> None:
        now = time.time()
        expired = [k for k, (t, _) in self._results.items() if now - t > self._ttl]
        for k in expired:
            del self._results[k]
