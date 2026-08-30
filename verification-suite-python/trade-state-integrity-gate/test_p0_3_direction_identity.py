"""
P0-3 — PYTHON PROXY test, actually executed. Proves, against the same
kotlin_proxy/mql5_proxy line-by-line ports used by CrossLayer-007, that the
direction-aware fix holds for the exact required adversarial scenario:

    XAUUSD BUY 0.50 + XAUUSD SELL 0.30
    CLOSE BUY            -> BUY affected, SELL untouched
    PARTIAL CLOSE BUY    -> only BUY tickets can ever be selected
    (repeated for SELL)

and that GridState(BUY) / GridState(SELL) stay independent across
totalLot, basketPnl, weightedEntry, and direction throughout.

Ties kotlin_proxy (PositionStore/GridState, standing in for the Android
account-state layer) and mql5_proxy (select_basket_positions/close_basket/
partial_close_basket, standing in for the MT5 bridge) together through one
shared, single scenario -- same convention as test_crosslayer_007.py.
"""
import sys, os
sys.path.insert(0, os.path.dirname(__file__))
from kotlin_proxy import PositionStore
from mql5_proxy import (
    SimulatedMt5Position, select_basket_positions, close_basket, CloseAttempt,
    partial_close_basket,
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

# --- Shared starting state: one BUY basket (2 layers, 0.50 total) and one
# SELL basket (1 layer, 0.30 total) on the same symbol -- both sides of the
# required scenario, set up once and reused by every check below. ---

pos = PositionStore()
pos.apply_opened(SYM, "buy1", "BUY", lot=0.30, entry_price=2400.0, grid_level=0, event_at_ms=100)
pos.apply_opened(SYM, "buy2", "BUY", lot=0.20, entry_price=2405.0, grid_level=1, event_at_ms=101)
pos.apply_opened(SYM, "sell1", "SELL", lot=0.30, entry_price=2410.0, grid_level=0, event_at_ms=102)
pos.apply_updated("buy1", current_pnl=8.0, lot=None, event_at_ms=200)
pos.apply_updated("buy2", current_pnl=3.0, lot=None, event_at_ms=200)
pos.apply_updated("sell1", current_pnl=-6.0, lot=None, event_at_ms=200)

buy_grid = pos.grid_state(SYM, "BUY")
sell_grid = pos.grid_state(SYM, "SELL")

# --- GridState(BUY) / GridState(SELL) independence -- checked BEFORE any
# close, so the baseline itself is proven uncorrupted. ---
check("P0-3 GridState(BUY).totalLot == 0.50 (0.30+0.20)", buy_grid.total_lot == 0.50)
check("P0-3 GridState(SELL).totalLot == 0.30", sell_grid.total_lot == 0.30)
check("P0-3 GridState(BUY).basketPnl == 11.0 (8.0+3.0)", buy_grid.basket_pnl == 11.0)
check("P0-3 GridState(SELL).basketPnl == -6.0", sell_grid.basket_pnl == -6.0)
check("P0-3 GridState(BUY).direction == BUY", buy_grid.direction == "BUY")
check("P0-3 GridState(SELL).direction == SELL", sell_grid.direction == "SELL")
check("P0-3 GridState(BUY).averageEntryPrice == 2402.0 (weighted: 0.30*2400+0.20*2405 / 0.50)",
      abs(buy_grid.average_entry_price - 2402.0) < 1e-9, f"got {buy_grid.average_entry_price}")
check("P0-3 GridState(SELL).averageEntryPrice == 2410.0 (single layer)", sell_grid.average_entry_price == 2410.0)
check("P0-3 CRITICAL INVARIANT: BUY totalLot (0.50) is never 0.80 (0.50+0.30, the pre-fix collapsed sum)",
      buy_grid.total_lot != 0.80)
check("P0-3 CRITICAL INVARIANT: SELL totalLot (0.30) is never 0.80 either",
      sell_grid.total_lot != 0.80)

# --- MT5-side terminal state mirroring the same 3 positions ---
mt5_positions = [
    SimulatedMt5Position(ticket="t-buy1", symbol=SYM, magic=MAGIC, direction="BUY", volume=0.30),
    SimulatedMt5Position(ticket="t-buy2", symbol=SYM, magic=MAGIC, direction="BUY", volume=0.20),
    SimulatedMt5Position(ticket="t-sell1", symbol=SYM, magic=MAGIC, direction="SELL", volume=0.30),
]

# === Required scenario, part 1: CLOSE BUY -> BUY affected, SELL untouched ===

selected_for_buy_close = select_basket_positions(mt5_positions, SYM, "BUY", MAGIC)
check("P0-3 CLOSE BUY selects exactly the 2 BUY tickets, never the SELL ticket",
      {p.ticket for p in selected_for_buy_close} == {"t-buy1", "t-buy2"},
      f"got {[p.ticket for p in selected_for_buy_close]}")
check("P0-3 CLOSE BUY selection excludes t-sell1 entirely",
      "t-sell1" not in {p.ticket for p in selected_for_buy_close})

buy_close_outcome = close_basket(
    requested_lots=[p.volume for p in selected_for_buy_close],
    attempts=[CloseAttempt(ok=True, retcode="DONE", result_volume=0.30),
              CloseAttempt(ok=True, retcode="DONE", result_volume=0.20)]
)
check("P0-3 CLOSE BUY outcome is FILLED (both BUY tickets fully closed)", buy_close_outcome.status == "FILLED")
check("P0-3 CLOSE BUY filled_lot == 0.50 -- exactly the BUY total, never 0.80", buy_close_outcome.filled_lot == 0.50)

# Apply what this outcome would generate to PositionStore, exactly as
# BridgeExpert.mq5's OnTradeTransaction -> Android sync would.
pos.apply_closed("buy1", event_at_ms=500)
pos.apply_closed("buy2", event_at_ms=500)

check("P0-3 after CLOSE BUY: activeDirections(XAUUSD) == {SELL} only",
      pos.active_directions(SYM) == {"SELL"})
check("P0-3 after CLOSE BUY: GridState(SELL).totalLot is STILL 0.30 -- completely untouched by the BUY close",
      pos.grid_state(SYM, "SELL").total_lot == 0.30)
check("P0-3 after CLOSE BUY: GridState(SELL).basketPnl is STILL -6.0 -- untouched",
      pos.grid_state(SYM, "SELL").basket_pnl == -6.0)
check("P0-3 after CLOSE BUY: GridState(BUY).layerCount == 0 (basket gone)",
      pos.grid_state(SYM, "BUY").layer_count == 0)
check("P0-3 after CLOSE BUY: sell1 ticket state was never touched by any of the above",
      pos.open_positions(SYM)[0].position_id == "sell1" and pos.open_positions(SYM)[0].lot == 0.30)

# === Required scenario, part 2: PARTIAL CLOSE BUY -> only BUY tickets can be selected ===
# Fresh scenario (BUY basket restored) so this part is independent of part 1's mutation.

pos2 = PositionStore()
pos2.apply_opened(SYM, "buy1", "BUY", lot=0.30, entry_price=2400.0, grid_level=0, event_at_ms=100)
pos2.apply_opened(SYM, "buy2", "BUY", lot=0.20, entry_price=2405.0, grid_level=1, event_at_ms=101)
pos2.apply_opened(SYM, "sell1", "SELL", lot=0.30, entry_price=2410.0, grid_level=0, event_at_ms=102)

selected_for_partial_buy = select_basket_positions(mt5_positions, SYM, "BUY", MAGIC)
check("P0-3 PARTIAL CLOSE BUY: selection (BEFORE target is computed) contains only BUY tickets",
      all(p.direction == "BUY" for p in selected_for_partial_buy),
      f"got directions {[p.direction for p in selected_for_partial_buy]}")
check("P0-3 PARTIAL CLOSE BUY: t-sell1 can never appear in the selected list, structurally",
      "t-sell1" not in {p.ticket for p in selected_for_partial_buy})

# fraction=0.5 of the 0.50 BUY total -> target=0.25; t-buy1 (0.30) alone
# would already exceed 0.25, but the loop takes it in full via
# PositionClose() semantics in the real EA when lot<=remaining is false --
# the proxy mirrors "attempt this ticket, see what actually closed":
partial_outcome = partial_close_basket(
    selected=selected_for_partial_buy, fraction=0.5,
    attempts_by_ticket={"t-buy1": CloseAttempt(ok=True, retcode="DONE_PARTIAL", result_volume=0.25)}
)
check("P0-3 PARTIAL CLOSE BUY: selected_tickets (the full pre-filter pool) is direction-homogeneous, both BUY",
      set(partial_outcome.selected_tickets) == {"t-buy1", "t-buy2"})
check("P0-3 PARTIAL CLOSE BUY: tickets_touched (actually attempted) never includes t-sell1",
      "t-sell1" not in partial_outcome.tickets_touched)
check("P0-3 PARTIAL CLOSE BUY: closed 0.25 of the 0.50 BUY total (target = 0.50*0.5)",
      abs(partial_outcome.filled_lot - 0.25) < 1e-9, f"got {partial_outcome.filled_lot}")

pos2.apply_updated("buy1", current_pnl=0.0, lot=0.30 - 0.25, event_at_ms=600)  # 0.05 remains
check("P0-3 after PARTIAL CLOSE BUY: GridState(SELL) is completely untouched (still 0.30)",
      pos2.grid_state(SYM, "SELL").total_lot == 0.30)
check("P0-3 after PARTIAL CLOSE BUY: GridState(BUY).totalLot reflects the actual partial (0.05+0.20=0.25), not the stale pre-close 0.50",
      abs(pos2.grid_state(SYM, "BUY").total_lot - 0.25) < 1e-9, f"got {pos2.grid_state(SYM, 'BUY').total_lot}")

# === Repeat for SELL: CLOSE SELL -> SELL affected, BUY untouched ===

pos3 = PositionStore()
pos3.apply_opened(SYM, "buy1", "BUY", lot=0.30, entry_price=2400.0, grid_level=0, event_at_ms=100)
pos3.apply_opened(SYM, "buy2", "BUY", lot=0.20, entry_price=2405.0, grid_level=1, event_at_ms=101)
pos3.apply_opened(SYM, "sell1", "SELL", lot=0.30, entry_price=2410.0, grid_level=0, event_at_ms=102)

selected_for_sell_close = select_basket_positions(mt5_positions, SYM, "SELL", MAGIC)
check("P0-3 CLOSE SELL selects exactly the 1 SELL ticket, never a BUY ticket",
      {p.ticket for p in selected_for_sell_close} == {"t-sell1"},
      f"got {[p.ticket for p in selected_for_sell_close]}")

sell_close_outcome = close_basket(
    requested_lots=[p.volume for p in selected_for_sell_close],
    attempts=[CloseAttempt(ok=True, retcode="DONE", result_volume=0.30)]
)
check("P0-3 CLOSE SELL outcome is FILLED", sell_close_outcome.status == "FILLED")
check("P0-3 CLOSE SELL filled_lot == 0.30 -- exactly the SELL total", sell_close_outcome.filled_lot == 0.30)

pos3.apply_closed("sell1", event_at_ms=500)
check("P0-3 after CLOSE SELL: activeDirections(XAUUSD) == {BUY} only", pos3.active_directions(SYM) == {"BUY"})
check("P0-3 after CLOSE SELL: GridState(BUY).totalLot is STILL 0.50 -- untouched by the SELL close",
      pos3.grid_state(SYM, "BUY").total_lot == 0.50)
check("P0-3 after CLOSE SELL: GridState(SELL).layerCount == 0 (basket gone)",
      pos3.grid_state(SYM, "SELL").layer_count == 0)

# === Repeat for SELL: PARTIAL CLOSE SELL -> only SELL tickets selected ===

selected_for_partial_sell = select_basket_positions(mt5_positions, SYM, "SELL", MAGIC)
check("P0-3 PARTIAL CLOSE SELL: selection contains only the SELL ticket",
      all(p.direction == "SELL" for p in selected_for_partial_sell))
check("P0-3 PARTIAL CLOSE SELL: no BUY ticket can appear in the selected list, structurally",
      {"t-buy1", "t-buy2"}.isdisjoint({p.ticket for p in selected_for_partial_sell}))

print(f"\nTOTAL: {passed} passed, {failed} failed")
sys.exit(1 if failed else 0)
