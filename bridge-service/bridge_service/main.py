"""
Owner: Bridge Service — entry point.
Run with: python -m bridge_service.main
Configuration via environment variables (see .env.example).
"""
from __future__ import annotations

import asyncio
import logging
import os

from .file_ipc import FileIpc
from .server import BridgeServer


def _configure_logging() -> None:
    logging.basicConfig(
        level=os.environ.get("LOG_LEVEL", "INFO"),
        format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
    )


def _require_env(name: str) -> str:
    value = os.environ.get(name)
    if not value:
        raise SystemExit(f"Missing required environment variable: {name}")
    return value


async def _main() -> None:
    _configure_logging()

    api_key = _require_env("BRIDGE_API_KEY")
    ipc_base_dir = _require_env("IPC_BASE_DIR")  # e.g. C:\MT5Bridge\ipc on the VPS
    host = os.environ.get("BRIDGE_HOST", "0.0.0.0")
    port = int(os.environ.get("BRIDGE_PORT", "8765"))
    poll_interval_ms = int(os.environ.get("POLL_INTERVAL_MS", "150"))

    file_ipc = FileIpc(ipc_base_dir)
    server = BridgeServer(api_key=api_key, file_ipc=file_ipc, poll_interval_ms=poll_interval_ms)

    await server.start(host, port)


if __name__ == "__main__":
    asyncio.run(_main())
