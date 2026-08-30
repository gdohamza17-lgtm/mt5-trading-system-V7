"""
PYTHON PROXY — NOT a substitute for MetaEditor/MT5 compilation, which is
unavailable in this environment under any circumstance (proprietary
Windows-only toolchain; not a matter of network access).

Faithful, line-by-line port of the CURRENT (post P0-3/P0-4/P0-6) accounting
logic in mt5-ea/BridgeCommandHandler.mqh: BridgeExecuteClosePosition(),
BridgeExecuteCloseBasket(), BridgeExecutePartialCloseBasket(), and the
position-selection loop (symbol + magic + POSITION_TYPE) both of the basket
functions now share. This tests the ACCOUNTING MATH ONLY (given a
sequence of (ok, retcode, result_volume) tuples a real MT5 CTrade call
would have produced, does the status/filledLot computation come out
right) -- it does NOT exercise MQL5 syntax, the real MT5 API, a broker,
or a terminal. A syntax-level review (brace/paren balance) of the real
.mqh/.mq5 files was done separately and is not repeated here.
"""
from __future__ import annotations
from dataclasses import dataclass

TRADE_RETCODE_DONE = "DONE"
TRADE_RETCODE_DONE_PARTIAL = "DONE_PARTIAL"


@dataclass
class CloseAttempt:
    """One simulated CTrade::PositionClose()/PositionClosePartial() outcome."""
    ok: bool
    retcode: str
    result_volume: float  # what bridgeTrade.ResultVolume() would have returned


@dataclass
class BasketCloseOutcome:
    status: str  # FILLED | PARTIAL_FILL | FAILED | REJECTED
    filled_lot: float
    fail_count: int
    error_reason: str | None


@dataclass(frozen=True)
class SimulatedMt5Position:
    """A position as it would appear in the MT5 terminal -- mirrors exactly
    the fields BridgeExecuteCloseBasket()/BridgeExecutePartialCloseBasket()
    read: POSITION_SYMBOL, POSITION_MAGIC, POSITION_TYPE ("BUY"/"SELL"),
    POSITION_VOLUME, and a ticket identity."""
    ticket: str
    symbol: str
    magic: int
    direction: str  # "BUY" or "SELL" -- mirrors POSITION_TYPE
    volume: float


BRIDGE_MAGIC_NUMBER = 990011  # arbitrary fixed value for the proxy -- only equality/inequality against it is ever exercised


def parse_direction(direction: str) -> str | None:
    """Direction validation fix (this round). Mirrors BridgeParseDirection()
    in BridgeCommandHandler.mqh exactly: BEFORE this fix, all three MQL5
    call sites used `(direction == "BUY") ? X : Y`, so any malformed,
    empty, mis-cased, or unexpected direction string silently fell
    through to the SELL branch -- a malformed/corrupted command could
    silently place or target a SELL order/position instead of being
    rejected. Returns "BUY" or "SELL" only for those exact strings;
    None (never a default) for anything else."""
    if direction == "BUY":
        return "BUY"
    if direction == "SELL":
        return "SELL"
    return None


def select_basket_positions(all_positions: list[SimulatedMt5Position], symbol: str, direction: str,
                             magic: int = BRIDGE_MAGIC_NUMBER) -> list[SimulatedMt5Position] | None:
    """P0-3 fix (this round), extended by the direction-validation fix
    (this round). Mirrors the selection loop now shared by
    BridgeExecuteCloseBasket() and BridgeExecutePartialCloseBasket(),
    INCLUDING the direction-validation check both real functions now run
    before scanning a single position: `POSITION_SYMBOL == symbol &&
    POSITION_MAGIC == BRIDGE_MAGIC_NUMBER && (ENUM_POSITION_TYPE)
    POSITION_TYPE == wantType`, where wantType comes from
    BridgeParseDirection(), never a bare `(direction=="BUY") ? X : Y`.
    Returns None (never an empty list, never a silent SELL-only
    selection) if [direction] is not exactly "BUY" or "SELL" -- the
    caller must treat None as REJECTED, exactly like the real function's
    early return, before any target-lot or accounting math runs."""
    if parse_direction(direction) is None:
        return None
    return [p for p in all_positions
            if p.symbol == symbol and p.magic == magic and p.direction == direction]


def close_position(requested_lot: float, attempt: CloseAttempt) -> tuple[str, float]:
    """Mirrors BridgeExecuteClosePosition() post P0-4."""
    if not attempt.ok or attempt.retcode not in (TRADE_RETCODE_DONE, TRADE_RETCODE_DONE_PARTIAL):
        return "FAILED", 0.0
    status = "FILLED" if attempt.retcode == TRADE_RETCODE_DONE else "PARTIAL_FILL"
    return status, attempt.result_volume


def open_position(direction: str, lot: float, attempt: CloseAttempt | None) -> tuple[str, str | None]:
    """Mirrors BridgeExecuteOpen()'s validation ordering post the
    direction-validation fix (this round): direction is validated FIRST,
    before the lot check, before any order is sent. Returns
    (status, error_reason). [attempt] may be None when the direction
    check alone is what's being exercised -- a real OrderSend() attempt
    is irrelevant once direction is already rejected, exactly like the
    real function's early return."""
    if parse_direction(direction) is None:
        return "REJECTED", f'Invalid direction (expected exactly "BUY" or "SELL"): "{direction}"'
    if lot <= 0:
        return "REJECTED", f"Non-positive lot: {lot:.2f}"
    assert attempt is not None, "a valid direction+lot must supply a simulated OrderSend outcome"
    if not attempt.ok or attempt.retcode not in (TRADE_RETCODE_DONE, TRADE_RETCODE_DONE_PARTIAL):
        return "FAILED", "OrderSend failed"
    status = "FILLED" if attempt.retcode == TRADE_RETCODE_DONE else "PARTIAL_FILL"
    return status, None


def close_basket(requested_lots: list[float], attempts: list[CloseAttempt]) -> BasketCloseOutcome:
    """Mirrors BridgeExecuteCloseBasket() post P0-6/P0-3. requested_lots[i]
    pairs with attempts[i] -- one simulated broker response per open
    position ALREADY SELECTED by select_basket_positions() above (i.e.
    already direction-filtered) -- this function mirrors only the
    accounting math that runs after selection, same as before P0-3;
    selection itself is select_basket_positions()'s job now."""
    assert len(requested_lots) == len(attempts)
    if not requested_lots:
        return BasketCloseOutcome("REJECTED", 0.0, 0, "No open positions found for symbol")

    total_requested = sum(requested_lots)
    total_actual_closed = 0.0
    closed_count = 0
    fail_count = 0
    had_partial = False

    for attempt in attempts:
        if attempt.ok and attempt.retcode in (TRADE_RETCODE_DONE, TRADE_RETCODE_DONE_PARTIAL):
            closed_count += 1
            total_actual_closed += attempt.result_volume
            if attempt.retcode == TRADE_RETCODE_DONE_PARTIAL:
                had_partial = True
        else:
            fail_count += 1

    if fail_count > 0 and closed_count == 0:
        return BasketCloseOutcome("FAILED", 0.0, fail_count, f"All {fail_count} close attempts failed")

    all_fully_closed = (fail_count == 0) and (not had_partial) and (total_actual_closed >= total_requested - 0.0001)
    status = "FILLED" if all_fully_closed else "PARTIAL_FILL"
    reason = f"{fail_count} of {closed_count + fail_count} positions failed to close" if fail_count > 0 else None
    return BasketCloseOutcome(status, total_actual_closed, fail_count, reason)


@dataclass
class PartialBasketCloseOutcome:
    status: str  # PARTIAL_FILL | FILLED | REJECTED
    filled_lot: float
    selected_tickets: list[str]     # every ticket select_basket_positions() returned -- direction-homogeneous by construction
    tickets_touched: list[str]      # tickets actually attempted (closedSoFar < target loop)
    error_reason: str | None


def partial_close_basket(selected: list[SimulatedMt5Position], fraction: float,
                          attempts_by_ticket: dict[str, CloseAttempt]) -> PartialBasketCloseOutcome:
    """Mirrors BridgeExecutePartialCloseBasket() post P0-3 exactly,
    INCLUDING the ordering the real function now guarantees: [selected]
    must already be the output of select_basket_positions() (direction +
    symbol + magic filtered) -- `target = totalLot * fraction` is computed
    from THAT filtered total, never from all positions for the symbol.
    attempts_by_ticket supplies one simulated broker response per ticket
    that ends up touched (may be a subset of `selected` -- the real loop
    stops once closedSoFar >= target)."""
    if fraction <= 0 or fraction >= 1:
        return PartialBasketCloseOutcome("REJECTED", 0.0, [], [], f"fractionToClose out of (0,1) range: {fraction}")
    if not selected:
        return PartialBasketCloseOutcome("REJECTED", 0.0, [], [], "No open positions found for symbol")

    total_lot = sum(p.volume for p in selected)
    target = total_lot * fraction
    closed_so_far = 0.0
    touched: list[str] = []
    fail_count = 0

    for p in selected:
        if closed_so_far >= target:
            break
        touched.append(p.ticket)
        attempt = attempts_by_ticket[p.ticket]
        if attempt.ok and attempt.retcode in (TRADE_RETCODE_DONE, TRADE_RETCODE_DONE_PARTIAL):
            closed_so_far += attempt.result_volume
        else:
            fail_count += 1

    status = "FILLED" if closed_so_far >= target - 0.0001 else "PARTIAL_FILL"
    reason = f"{fail_count} of {len(touched)} attempts failed" if fail_count > 0 else None
    return PartialBasketCloseOutcome(status, closed_so_far, [p.ticket for p in selected], touched, reason)
