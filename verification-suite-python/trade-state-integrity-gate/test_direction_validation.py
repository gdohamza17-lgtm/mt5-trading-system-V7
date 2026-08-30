"""
Direction-validation fix — PYTHON PROXY test, actually executed.

Concern raised: the pre-fix pattern `(direction == "BUY") ? X : Y` at all
three places BridgeCommandHandler.mqh branches on direction
(BridgeExecuteOpen, BridgeExecuteCloseBasket, BridgeExecutePartialCloseBasket)
silently treated ANY non-"BUY" string -- empty, malformed, mis-cased,
corrupted over the wire -- as SELL, rather than rejecting it. This proves
the fix: malformed direction is REJECTED at all three sites, and
specifically that it is never silently treated as SELL.
"""
import sys, os
sys.path.insert(0, os.path.dirname(__file__))
from mql5_proxy import (
    parse_direction, select_basket_positions, open_position, close_basket,
    partial_close_basket, CloseAttempt, SimulatedMt5Position,
)

passed = 0
failed = 0


def check(name, cond, detail=""):
    global passed, failed
    if cond:
        passed += 1
        print(f"PASS: {name}")
    else:
        failed += 1
        print(f"FAIL: {name}  -- {detail}")


SYM = "XAUUSD"
MAGIC = 990011

MALFORMED_DIRECTIONS = ["", "buy", "sell", "Buy", "SEL", "BUYY", " BUY", "BUY ", "NONE", "null", "0", "LONG", "SHORT"]

# === parse_direction() itself: valid strings accepted, everything else rejected ===

check("parse_direction('BUY') == 'BUY'", parse_direction("BUY") == "BUY")
check("parse_direction('SELL') == 'SELL'", parse_direction("SELL") == "SELL")
for bad in MALFORMED_DIRECTIONS:
    check(f"parse_direction({bad!r}) is None (never silently 'SELL')", parse_direction(bad) is None,
          f"got {parse_direction(bad)!r}")

# === Site 1: BridgeExecuteOpen — the most dangerous site (wrong ENTRY direction) ===

for bad in MALFORMED_DIRECTIONS:
    status, error = open_position(bad, 0.10, None)
    check(f"OPEN with direction={bad!r} -> REJECTED, never FILLED as a SELL order",
          status == "REJECTED" and error is not None and "Invalid direction" in error,
          f"got status={status!r} error={error!r}")

# Sanity: valid directions still work exactly as before -- this fix must
# not break the legitimate path.
check("OPEN with direction='BUY' still FILLS normally",
      open_position("BUY", 0.10, CloseAttempt(True, "DONE", 0.10))[0] == "FILLED")
check("OPEN with direction='SELL' still FILLS normally",
      open_position("SELL", 0.10, CloseAttempt(True, "DONE", 0.10))[0] == "FILLED")

# === Site 2 & 3: BridgeExecuteCloseBasket / BridgeExecutePartialCloseBasket
# selection — malformed direction must reject BEFORE any position is even
# scanned, never silently resolve to the SELL basket. ===

mt5_positions = [
    SimulatedMt5Position(ticket="t-buy1", symbol=SYM, magic=MAGIC, direction="BUY", volume=0.30),
    SimulatedMt5Position(ticket="t-sell1", symbol=SYM, magic=MAGIC, direction="SELL", volume=0.30),
]

for bad in MALFORMED_DIRECTIONS:
    selected = select_basket_positions(mt5_positions, SYM, bad, MAGIC)
    check(f"CLOSE_BASKET/PARTIAL_CLOSE_BASKET selection with direction={bad!r} -> None (REJECTED), never the SELL basket",
          selected is None, f"got {selected!r}")

# Sanity: valid directions still select correctly -- confirms this fix
# didn't break the P0-3 direction filter itself.
check("selection with direction='BUY' still returns only the BUY ticket",
      {p.ticket for p in select_basket_positions(mt5_positions, SYM, "BUY", MAGIC)} == {"t-buy1"})
check("selection with direction='SELL' still returns only the SELL ticket",
      {p.ticket for p in select_basket_positions(mt5_positions, SYM, "SELL", MAGIC)} == {"t-sell1"})

# === Critical scenario: what the pre-fix bug would ACTUALLY have done ===
# Before this fix, a malformed direction (e.g. from a JSON parsing bug,
# an encoding issue, or a future 3rd enum value) reaching CLOSE_BASKET
# would have silently resolved to POSITION_TYPE_SELL and closed the SELL
# basket -- even if the caller's real intent (or a BUY-only basket
# existing with no SELL basket at all) meant that was completely wrong.
# This proves that specific bad outcome can no longer happen.

garbage_selection = select_basket_positions(mt5_positions, SYM, "XYZ_CORRUPTED", MAGIC)
check("CRITICAL: garbage direction never silently resolves to the SELL basket's tickets",
      garbage_selection is None and garbage_selection != [p for p in mt5_positions if p.direction == "SELL"])

print(f"\nTOTAL: {passed} passed, {failed} failed")
sys.exit(1 if failed else 0)
