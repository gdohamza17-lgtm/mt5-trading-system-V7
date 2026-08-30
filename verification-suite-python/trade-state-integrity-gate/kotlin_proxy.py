"""
PYTHON PROXY — NOT a substitute for a real Kotlin/JVM test run.

Faithful, line-by-line port of the CURRENT (post P0-3/P0-5) production Kotlin
logic in:
  android-app/account-state-layer/src/main/kotlin/com/trading/accountstate/
    model/AccountModels.kt
    store/AccountStateStore.kt
    store/PositionStore.kt

This exists because no kotlinc/Gradle toolchain is available in this
environment (confirmed repeatedly, not assumed) -- this lets the actual
STATE-TRANSITION LOGIC be executed and asserted against, rather than only
reviewed by eye. It proves the logic is internally correct; it does NOT
prove the real Kotlin file compiles, and does NOT exercise the JVM,
Android runtime, or MT5/bridge transport at all. Any divergence between
this file and the real .kt files invalidates every result derived from it
-- diffed by hand against the real source as of this gate's creation.
"""
from __future__ import annotations
from dataclasses import dataclass, replace
from typing import Optional


@dataclass(frozen=True)
class AccountState:
    balance: float
    equity: float
    free_margin: float
    margin_level_percent: Optional[float]
    as_of_ms: int


@dataclass(frozen=True)
class PositionState:
    position_id: str
    symbol: str
    direction: str
    lot: float
    entry_price: float
    current_pnl: float
    grid_level: int
    last_event_at_ms: int  # P1-3 fix: mirrors AccountState.as_of_ms, one level down


@dataclass(frozen=True)
class GridState:
    symbol: str
    direction: Optional[str]
    layer_count: int
    average_entry_price: float
    total_lot: float
    basket_pnl: float
    last_layer_price: Optional[float]


class AccountStateStore:
    """Mirrors AccountStateStore.kt exactly, including the P0-7 stale gate."""

    def __init__(self):
        self._current = AccountState(balance=0.0, equity=0.0, free_margin=0.0,
                                      margin_level_percent=None, as_of_ms=0)

    def current(self) -> AccountState:
        return self._current

    def apply_snapshot(self, balance: float, equity: float, free_margin: float,
                        margin_level_percent: Optional[float], incoming_as_of_ms: int) -> bool:
        if incoming_as_of_ms <= self._current.as_of_ms:
            return False
        self._current = AccountState(balance=balance, equity=equity, free_margin=free_margin,
                                      margin_level_percent=margin_level_percent, as_of_ms=incoming_as_of_ms)
        return True


def exposure_limit_exceeded(current_exposure_lots: float, max_exposure_lots: float) -> bool:
    """Mirrors HardRiskVetoChecker.kt line 49 exactly:
    `if (inputs.currentExposureLots >= inputs.maxExposureLots) reasons += RiskVetoReason.EXPOSURE_LIMIT_EXCEEDED`
    -- the ONE line this round's portfolio-level exposure fix is about.
    Not a new formula; ported verbatim, >=, not >."""
    return current_exposure_lots >= max_exposure_lots


class PositionStore:
    """Mirrors PositionStore.kt exactly, including the P0-5 lot-propagation
    fix AND the P1-3 ordering fix (per-position lastEventAtMs gate +
    closedAtMs tombstones, mirroring AccountStateStore's asOfMs convention)."""

    def __init__(self):
        self._by_symbol: dict[str, dict[str, PositionState]] = {}
        self._closed_at_ms: dict[str, int] = {}

    def apply_opened(self, symbol: str, position_id: str, direction: str,
                      lot: float, entry_price: float, grid_level: int,
                      event_at_ms: int) -> None:
        tombstone = self._closed_at_ms.get(position_id)
        if tombstone is not None and event_at_ms <= tombstone:
            return
        m = self._by_symbol.setdefault(symbol, {})
        m[position_id] = PositionState(
            position_id=position_id, symbol=symbol, direction=direction,
            lot=lot, entry_price=entry_price, current_pnl=0.0, grid_level=grid_level,
            last_event_at_ms=event_at_ms
        )

    def apply_updated(self, position_id: str, current_pnl: float, lot: Optional[float],
                       event_at_ms: int) -> None:
        tombstone = self._closed_at_ms.get(position_id)
        if tombstone is not None and event_at_ms <= tombstone:
            return
        for m in self._by_symbol.values():
            existing = m.get(position_id)
            if existing is None:
                continue
            if event_at_ms <= existing.last_event_at_ms:
                return
            m[position_id] = replace(
                existing,
                lot=lot if lot is not None else existing.lot,
                current_pnl=current_pnl,
                last_event_at_ms=event_at_ms
            )
            return

    def apply_closed(self, position_id: str, event_at_ms: int) -> None:
        for m in self._by_symbol.values():
            existing = m.get(position_id)
            if existing is None:
                continue
            if event_at_ms <= existing.last_event_at_ms:
                return
            del m[position_id]
            self._closed_at_ms[position_id] = event_at_ms
            return
        existing_tombstone = self._closed_at_ms.get(position_id)
        if existing_tombstone is None or event_at_ms > existing_tombstone:
            self._closed_at_ms[position_id] = event_at_ms

    def open_positions(self, symbol: str) -> list[PositionState]:
        return list(self._by_symbol.get(symbol, {}).values())

    def active_directions(self, symbol: str) -> set[str]:
        """P0-3 fix: mirrors PositionStore.activeDirections(symbol) (this round)."""
        return {p.direction for p in self.open_positions(symbol)}

    def total_exposure_lots(self, symbol: str) -> float:
        """Portfolio-level exposure fix (this round). Mirrors
        PositionStore.totalExposureLots(symbol) exactly -- the ONE
        deliberate exception to "never sum across directions", used only
        for RiskConfig.maxExposureLots (confirmed account/portfolio-level
        cap, see the chat report's audit). Never use this for basket-level
        decisions -- use grid_state(symbol, direction) for those."""
        return sum(p.lot for p in self.open_positions(symbol))

    def grid_state(self, symbol: str, direction: str) -> GridState:
        """P0-3 fix (this round): mirrors PositionStore.gridState(symbol,
        direction) exactly -- direction is now a required filter, not
        derived from positions[0].direction. BEFORE this round this
        method (and the real Kotlin it mirrors) took symbol only and
        collapsed BUY+SELL together; see git history / the P0-3 chat
        report for the full before/after."""
        positions = [p for p in self.open_positions(symbol) if p.direction == direction]
        if not positions:
            return GridState(symbol, None, 0, 0.0, 0.0, 0.0, None)
        total_lot = sum(p.lot for p in positions)
        weighted_entry = sum(p.entry_price * p.lot for p in positions) / total_lot
        basket_pnl = sum(p.current_pnl for p in positions)
        last_layer = max(positions, key=lambda p: p.grid_level)
        return GridState(
            symbol=symbol, direction=direction, layer_count=len(positions),
            average_entry_price=weighted_entry, total_lot=total_lot,
            basket_pnl=basket_pnl, last_layer_price=last_layer.entry_price
        )


def classify_execution_outcome(status: str | None, filled_lot: float | None) -> str:
    """P1-A fix (this round). Mirrors CompositionRoot.classifyExecutionOutcome()
    exactly, including the fix: status=None -> KEEP_UNRESOLVED (unchanged).
    REJECTED/FAILED -> RELEASE_RESERVATION (unchanged). FILLED/PARTIAL_FILL
    now additionally requires filled_lot to be present AND strictly
    positive to be KEEP_RESERVATION -- otherwise KEEP_UNRESOLVED, never a
    fabricated release. BEFORE this fix, status alone decided
    KEEP_RESERVATION and the caller read `filledLot ?: 0.0` downstream,
    silently treating a missing/invalid filledLot as a confirmed zero
    close and releasing zero risk budget even though status said FILLED."""
    if status is None:
        return "KEEP_UNRESOLVED"
    if status in ("REJECTED", "FAILED"):
        return "RELEASE_RESERVATION"
    if status in ("FILLED", "PARTIAL_FILL"):
        if filled_lot is not None and filled_lot > 0.0:
            return "KEEP_RESERVATION"
        return "KEEP_UNRESOLVED"
    raise ValueError(f"unrecognized status {status!r}")  # mirrors Kotlin's exhaustive `when` over a closed enum -- never reached with a real ExecutionStatus value
