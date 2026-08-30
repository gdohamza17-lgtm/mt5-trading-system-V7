"""
Lifecycle-001 — PYTHON PROXY test, actually executed (not source inspection).
tradeId/positionId used throughout: "p-L001".
"""
import sys, os
sys.path.insert(0, os.path.dirname(__file__))
from kotlin_proxy import AccountStateStore, PositionStore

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


pos = PositionStore()
acct = AccountStateStore()
SYM = "XAUUSD"
PID = "p-L001"

# Step 1: OPEN 1.00, actual fill 1.00 -> PositionState = 1.00
pos.apply_opened(SYM, PID, "BUY", lot=1.00, entry_price=2400.0, grid_level=0, event_at_ms=100)
check("L001-step1 PositionState.lot == 1.00 after OPEN",
      pos.open_positions(SYM)[0].lot == 1.00, f"got {pos.open_positions(SYM)}")
check("L001-step1 GridState.totalLot == 1.00 after OPEN",
      pos.grid_state(SYM, "BUY").total_lot == 1.00)

acct.apply_snapshot(balance=10000, equity=10000, free_margin=9000, margin_level_percent=1000.0, incoming_as_of_ms=1000)
check("L001-step1 AccountState reflects first snapshot", acct.current().as_of_ms == 1000)

# Step 2: partial close 0.40 -> actual remaining 0.60 -> PositionUpdated carries lot=0.60
pos.apply_updated(PID, current_pnl=8.0, lot=0.60, event_at_ms=200)
check("L001-step2 PositionState.lot == 0.60 after partial close",
      pos.open_positions(SYM)[0].lot == 0.60, f"got {pos.open_positions(SYM)}")
check("L001-step2 GridState.totalLot == 0.60 after partial close",
      pos.grid_state(SYM, "BUY").total_lot == 0.60, f"got {pos.grid_state(SYM, 'BUY').total_lot}")

acct.apply_snapshot(balance=10008, equity=10008, free_margin=9200, margin_level_percent=1200.0, incoming_as_of_ms=2000)
check("L001-step2 AccountState updated (newer asOfMs accepted)", acct.current().as_of_ms == 2000)

# Step 3: second partial close (0.60 -> 0.25 remaining) -> state converges again
pos.apply_updated(PID, current_pnl=3.0, lot=0.25, event_at_ms=300)
check("L001-step3 PositionState.lot == 0.25 after second partial close",
      pos.open_positions(SYM)[0].lot == 0.25)
check("L001-step3 GridState.totalLot == 0.25 after second partial close",
      pos.grid_state(SYM, "BUY").total_lot == 0.25)

# Step 4: full close -> final AccountState/GridState flat
pos.apply_closed(PID, event_at_ms=400)
check("L001-step4 position removed after full close", pos.open_positions(SYM) == [])
final_grid = pos.grid_state(SYM, "BUY")
check("L001-step4 GridState.totalLot == 0.0 (flat)", final_grid.total_lot == 0.0)
check("L001-step4 GridState.layerCount == 0 (flat)", final_grid.layer_count == 0)
check("L001-step4 GridState.direction is None (flat)", final_grid.direction is None)

print(f"\nTOTAL: {passed} passed, {failed} failed")
sys.exit(1 if failed else 0)
