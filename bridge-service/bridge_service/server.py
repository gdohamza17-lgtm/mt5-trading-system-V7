"""
Owner: Bridge Service
WebSocket server facing Android (per mt5-bridge-protocol.md section 2).
Single active connection policy: only one Android client is expected (one
trading app instance); a new connection replaces the old one rather than
running two in parallel, which would risk duplicate command handling.
"""
from __future__ import annotations

import asyncio
import hmac
import json
import logging
from collections import deque
from typing import Optional

import websockets
from websockets.server import WebSocketServerProtocol

from .file_ipc import FileIpc
from .idempotency import IdempotencyStore
from .protocol import CommandStatusResponse, InboundCommand, QueryCommandStatus
from .results_cache import ResultsCache

logger = logging.getLogger("bridge_service.server")

# Outbound queue is bounded — if it fills while disconnected for a long
# time, something is badly wrong (EA producing events faster than Android
# ever reconnects) and we intentionally start dropping the OLDEST entries
# rather than growing unbounded memory. This mirrors the same tradeoff used
# in Engine 1's EventBus market lane, just applied here defensively.
MAX_QUEUED_OUTBOUND = 2000


class BridgeServer:
    def __init__(self, api_key: str, file_ipc: FileIpc, poll_interval_ms: int = 150):
        self._api_key = api_key
        self._file_ipc = file_ipc
        self._poll_interval_s = poll_interval_ms / 1000.0
        self._idempotency = IdempotencyStore()
        self._results_cache = ResultsCache()

        self._active_conn: Optional[WebSocketServerProtocol] = None
        self._outbound_queue: deque = deque(maxlen=MAX_QUEUED_OUTBOUND)
        self._lock = asyncio.Lock()

    async def start(self, host: str, port: int) -> None:
        poller_task = asyncio.create_task(self._poll_ea_loop())
        async with websockets.serve(
            self._handle_connection,
            host,
            port,
            process_request=self._check_auth,
        ):
            logger.info("Bridge server listening on %s:%s", host, port)
            await poller_task  # runs forever; server itself runs until process exit

    async def _check_auth(self, path, request_headers):
        """
        Rejects the handshake before it completes if the Authorization
        header doesn't match — keeps unauthenticated connections from ever
        reaching _handle_connection. Return None to allow the handshake to proceed.
        """
        auth = request_headers.get("Authorization", "")
        expected = f"Bearer {self._api_key}"
        if not hmac.compare_digest(auth, expected):
            logger.warning("Rejected connection: bad/missing Authorization header")
            return (401, [], b"Unauthorized\n")
        return None

    async def _handle_connection(self, ws: WebSocketServerProtocol) -> None:
        async with self._lock:
            if self._active_conn is not None:
                logger.info("New connection replacing previous active connection")
                await self._active_conn.close(code=1000, reason="Replaced by new connection")
            self._active_conn = ws

        await self._flush_queue()

        try:
            async for raw_message in ws:
                await self._handle_inbound(raw_message)
        except websockets.ConnectionClosed:
            pass
        finally:
            async with self._lock:
                if self._active_conn is ws:
                    self._active_conn = None
            logger.info("Connection closed")

    async def _handle_inbound(self, raw_message: str) -> None:
        try:
            message_type = json.loads(raw_message).get("messageType")
        except Exception:
            logger.exception("Malformed inbound message (not valid JSON), ignoring: %r", raw_message[:200])
            return

        if message_type == "EXECUTION_COMMAND":
            await self._handle_command(raw_message)
        elif message_type == "QUERY_COMMAND_STATUS":
            await self._handle_status_query(raw_message)
        else:
            logger.warning("Unknown/unsupported inbound messageType %r, ignoring", message_type)

    async def _handle_command(self, raw_message: str) -> None:
        try:
            cmd = InboundCommand.from_json(raw_message)
        except Exception:
            logger.exception("Failed to parse EXECUTION_COMMAND, ignoring: %r", raw_message[:200])
            return

        # Durable-result check FIRST, unconditionally -- must not be
        # gated behind the idempotency guard below. IdempotencyStore's
        # window (default 300s) is intentionally shorter than
        # ResultsCache's (default 1800s), so a retry can land after the
        # idempotency entry has expired while the actual result is still
        # cached. If we only consulted the results cache on the "duplicate"
        # branch (i.e. only when idempotency still remembered the id), a
        # retry in that gap would be misclassified as brand new and
        # re-dispatched to the EA -- a real second execution on the live
        # account for a command that already completed. Checking the
        # durable cache first closes that gap regardless of which TTL
        # tripped.
        cached = self._results_cache.lookup(cmd.client_command_id)
        if cached is not None:
            logger.warning(
                "clientCommandId %s already has a cached result -- NOT re-executing, re-sending cached result.",
                cmd.client_command_id,
            )
            await self._send_or_queue(cached.to_json())
            return

        is_new = self._idempotency.check_and_mark(cmd.client_command_id)
        if not is_new:
            # Seen recently (within the idempotency TTL) but no result yet
            # -- still in flight. Do not re-dispatch; nothing to resend.
            logger.warning(
                "Duplicate clientCommandId %s received while still in flight — NOT re-executing (idempotency guard).",
                cmd.client_command_id,
            )
            return

        try:
            self._file_ipc.write_command(cmd)
        except Exception:
            # The id was already marked "seen" above, but the command never
            # actually reached the inbox -- if we leave it marked, every
            # future retry of this exact clientCommandId is (wrongly)
            # treated as a duplicate and silently dropped (no cached result
            # exists yet), permanently losing the command. Un-mark so a
            # legitimate retry is treated as new.
            self._idempotency.unmark(cmd.client_command_id)
            logger.exception(
                "Failed to write EXECUTION_COMMAND %s to inbox -- NOT marking as delivered, "
                "a retry with the same clientCommandId will be accepted.",
                cmd.client_command_id,
            )
            return

    async def _handle_status_query(self, raw_message: str) -> None:
        try:
            query = QueryCommandStatus.from_json(raw_message)
        except Exception:
            logger.exception("Failed to parse QUERY_COMMAND_STATUS, ignoring: %r", raw_message[:200])
            return

        cached = self._results_cache.lookup(query.client_command_id)
        if cached is not None:
            response = CommandStatusResponse(query.client_command_id, "FOUND", cached)
        elif self._idempotency.was_seen(query.client_command_id):
            # We accepted it and wrote it to inbox, but no ack yet — could be
            # still executing, or an orphaned command awaiting EA-side
            # recovery. Honestly ambiguous; report PENDING, not a guess.
            response = CommandStatusResponse(query.client_command_id, "PENDING", None)
        else:
            response = CommandStatusResponse(query.client_command_id, "UNKNOWN", None)

        await self._send_or_queue(response.to_json())

    async def _poll_ea_loop(self) -> None:
        while True:
            try:
                await self._poll_once()
            except Exception:
                logger.exception("Error during EA poll cycle — continuing")
            await asyncio.sleep(self._poll_interval_s)

    async def _poll_once(self) -> None:
        for result in self._file_ipc.poll_acks():
            self._results_cache.store(result)
            await self._send_or_queue(result.to_json())

        for event in self._file_ipc.poll_position_events():
            await self._send_or_queue(event.to_json())

        snapshot = self._file_ipc.read_account_snapshot_if_changed()
        if snapshot is not None:
            await self._send_or_queue(snapshot.to_json())

    async def _send_or_queue(self, payload: str) -> None:
        async with self._lock:
            conn = self._active_conn
        if conn is not None:
            try:
                await conn.send(payload)
                return
            except websockets.ConnectionClosed:
                pass
        self._outbound_queue.append(payload)

    async def _flush_queue(self) -> None:
        async with self._lock:
            conn = self._active_conn
        if conn is None:
            return
        while self._outbound_queue:
            payload = self._outbound_queue.popleft()
            try:
                await conn.send(payload)
            except websockets.ConnectionClosed:
                self._outbound_queue.appendleft(payload)
                break
