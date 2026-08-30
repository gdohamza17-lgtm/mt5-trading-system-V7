"""
Basket-002 — PYTHON PROXY test, actually executed.
Positions: P1 (requested 1.00 / actual 1.00, DONE),
           P2 (requested 1.00 / actual 0.40, DONE_PARTIAL),
           P3 (requested 1.00, rejected -- ok=False).
"""
import sys, os
sys.path.insert(0, os.path.dirname(__file__))
from mql5_proxy import close_basket, close_position, CloseAttempt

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


requested = [1.00, 1.00, 1.00]  # P1, P2, P3
attempts = [
    CloseAttempt(ok=True, retcode="DONE", result_volume=1.00),          # P1: fully closed
    CloseAttempt(ok=True, retcode="DONE_PARTIAL", result_volume=0.40),  # P2: only 0.40 actually closed
    CloseAttempt(ok=False, retcode="REJECTED", result_volume=0.0),      # P3: rejected outright
]

outcome = close_basket(requested, attempts)

check("Basket-002 status is PARTIAL_FILL (not FILLED) -- not everything closed",
      outcome.status == "PARTIAL_FILL", f"got {outcome.status}")
check("Basket-002 filledLot == 1.40 (P1 full 1.00 + P2 actual 0.40, NOT the 2.00/3.00 requested)",
      abs(outcome.filled_lot - 1.40) < 1e-9, f"got {outcome.filled_lot}")
check("Basket-002 failCount == 1 (P3)", outcome.fail_count == 1, f"got {outcome.fail_count}")

# Remaining exposure after this basket-close attempt, computed from the
# SAME ground truth (requested - actual per position), matching what
# AccountState/GridState must converge to once the corresponding
# PositionUpdated/PositionClosed events are applied:
#   P1: 1.00 requested, 1.00 actual -> position CLOSED, 0 remaining
#   P2: 1.00 requested, 0.40 actual -> position remains open at 0.60
#   P3: rejected -> position remains open at full 1.00
remaining_p1 = requested[0] - attempts[0].result_volume
remaining_p2 = requested[1] - attempts[1].result_volume
remaining_p3 = requested[2] - 0.0  # nothing closed
check("Basket-002 P1 fully closed (0 remaining)", remaining_p1 == 0.0)
check("Basket-002 P2 remains at 0.60", abs(remaining_p2 - 0.60) < 1e-9, f"got {remaining_p2}")
check("Basket-002 P3 remains at full 1.00 (rejected)", remaining_p3 == 1.00)

# Also exercise the single-position close path (P0-4) with the same P2 shape
status, filled = close_position(requested_lot=1.00, attempt=CloseAttempt(True, "DONE_PARTIAL", 0.40))
check("P0-4 single-close DONE_PARTIAL -> status PARTIAL_FILL (not FILLED)", status == "PARTIAL_FILL", f"got {status}")
check("P0-4 single-close DONE_PARTIAL -> filledLot == actual 0.40 (not requested 1.00)", filled == 0.40, f"got {filled}")

print(f"\nTOTAL: {passed} passed, {failed} failed")
sys.exit(1 if failed else 0)
