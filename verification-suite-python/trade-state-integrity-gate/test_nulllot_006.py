"""
NullLot-006 — PYTHON PROXY test, actually executed.
"""
import sys, os
sys.path.insert(0, os.path.dirname(__file__))
from kotlin_proxy import PositionStore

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
pos.apply_opened("XAUUSD", "p-N006", "BUY", lot=1.00, entry_price=2400.0, grid_level=0, event_at_ms=100)

# Pure PnL-drift refresh, no volume change reported (lot=None)
pos.apply_updated("p-N006", current_pnl=3.25, lot=None, event_at_ms=200)

state = pos.open_positions("XAUUSD")[0]
check("N006 lot unchanged (still 1.00) after a null-lot PnL-only update", state.lot == 1.00, f"got lot={state.lot}")
check("N006 currentPnl DID update to 3.25", state.current_pnl == 3.25, f"got currentPnl={state.current_pnl}")
check("N006 GridState.totalLot still 1.00 (not zeroed, not changed)", pos.grid_state("XAUUSD", "BUY").total_lot == 1.00)

# A second null-lot update in a row -- must still not drift/zero
pos.apply_updated("p-N006", current_pnl=-1.5, lot=None, event_at_ms=300)
check("N006 lot still unchanged after a SECOND null-lot update", pos.open_positions("XAUUSD")[0].lot == 1.00)

# Then a REAL lot update arrives -- must actually apply (proves null isn't
# permanently "sticky"/broken, only this specific event's lack of data is honored)
pos.apply_updated("p-N006", current_pnl=-1.5, lot=0.75, event_at_ms=400)
check("N006 a subsequent update WITH lot correctly applies (0.75)", pos.open_positions("XAUUSD")[0].lot == 0.75)

print(f"\nTOTAL: {passed} passed, {failed} failed")
sys.exit(1 if failed else 0)
