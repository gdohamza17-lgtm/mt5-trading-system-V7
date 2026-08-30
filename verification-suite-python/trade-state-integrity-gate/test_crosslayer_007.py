"""
CrossLayer-007 — PYTHON PROXY test, actually executed. Ties mql5_proxy
(simulated "MT5 actual" + Bridge accounting) and kotlin_proxy (PositionStore/
GridState, standing in for "AccountState layer") together through the SAME
event flow a real CLOSE_BASKET would produce, and proves they converge to
identical numbers -- not independently asserted, but derived from one shared
sequence of simulated broker responses.
"""
import sys, os
sys.path.insert(0, os.path.dirname(__file__))
from kotlin_proxy import PositionStore
from mql5_proxy import close_basket, CloseAttempt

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
pos = PositionStore()

# --- Layer 1: PositionStore starts with the basket open (mirrors what a
# real OPEN sequence would have produced) ---
pos.apply_opened(SYM, "p1", "BUY", lot=1.00, entry_price=2400.0, grid_level=0, event_at_ms=100)
pos.apply_opened(SYM, "p2", "BUY", lot=1.00, entry_price=2401.0, grid_level=1, event_at_ms=101)
pos.apply_opened(SYM, "p3", "BUY", lot=1.00, entry_price=2402.0, grid_level=2, event_at_ms=102)
check("CL007 PositionStore starts at totalLot=3.00 (3 layers of 1.00)",
      pos.grid_state(SYM, "BUY").total_lot == 3.00)

# --- Layer 2: "MT5 actual" -- simulate CLOSE_BASKET's real broker responses
# (same shape as Basket-002: P1 full, P2 partial, P3 rejected) ---
requested = [1.00, 1.00, 1.00]
attempts = [
    CloseAttempt(ok=True, retcode="DONE", result_volume=1.00),
    CloseAttempt(ok=True, retcode="DONE_PARTIAL", result_volume=0.40),
    CloseAttempt(ok=False, retcode="REJECTED", result_volume=0.0),
]
mt5_outcome = close_basket(requested, attempts)
check("CL007 simulated MT5/Bridge basket-close outcome is PARTIAL_FILL",
      mt5_outcome.status == "PARTIAL_FILL")
check("CL007 simulated MT5/Bridge total actually closed == 1.40",
      abs(mt5_outcome.filled_lot - 1.40) < 1e-9)

# --- Layer 3: apply the events this outcome WOULD generate to PositionStore
# (P1 fully closed -> PositionClosed; P2 partially closed -> PositionUpdated
# lot=0.60; P3 untouched -- no event at all, since it was rejected) ---
pos.apply_closed("p1", event_at_ms=500)
pos.apply_updated("p2", current_pnl=0.0, lot=requested[1] - attempts[1].result_volume, event_at_ms=500)  # 1.00 - 0.40 = 0.60
# p3: no event -- rejected, stays exactly as it was

grid_after = pos.grid_state(SYM, "BUY")

# --- Convergence check: MT5 actual (computed independently in Layer 2)
# must equal what PositionStore/GridState now show (Layer 3), for EVERY
# layer, not just the top-line total. ---
mt5_actual_remaining = {
    "p1": requested[0] - attempts[0].result_volume,  # 0.00 (fully closed)
    "p2": requested[1] - attempts[1].result_volume,  # 0.60
    "p3": requested[2] - 0.0,                         # 1.00 (untouched)
}
position_store_remaining = {p.position_id: p.lot for p in pos.open_positions(SYM)}

check("CL007 p1: MT5 actual (closed, 0 remaining) matches PositionStore (removed entirely)",
      "p1" not in position_store_remaining and mt5_actual_remaining["p1"] == 0.0)
check("CL007 p2: MT5 actual remaining (0.60) matches PositionStore lot",
      position_store_remaining.get("p2") == mt5_actual_remaining["p2"],
      f"MT5={mt5_actual_remaining['p2']} PositionStore={position_store_remaining.get('p2')}")
check("CL007 p3: MT5 actual remaining (1.00, untouched) matches PositionStore lot",
      position_store_remaining.get("p3") == mt5_actual_remaining["p3"],
      f"MT5={mt5_actual_remaining['p3']} PositionStore={position_store_remaining.get('p3')}")

expected_grid_total = mt5_actual_remaining["p2"] + mt5_actual_remaining["p3"]  # 0.60 + 1.00 = 1.60
check("CL007 GridState.totalLot converges to the same number derived independently from MT5-actual (1.60)",
      grid_after.total_lot == expected_grid_total,
      f"GridState={grid_after.total_lot} expected={expected_grid_total}")
check("CL007 GridState.layerCount == 2 (p1 gone, p2+p3 remain)", grid_after.layer_count == 2)

print(f"\nTOTAL: {passed} passed, {failed} failed")
sys.exit(1 if failed else 0)
