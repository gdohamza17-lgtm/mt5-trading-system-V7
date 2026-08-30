"""
OutOfOrder-005 — PYTHON PROXY test, actually executed. Rewritten after the
P1-3 ordering fix (per-position lastEventAtMs + closedAtMs tombstones,
mirroring AccountStateStore's asOfMs convention).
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


# --- AccountState ordering (P0-7 gate — unchanged, re-verified) ---
acct = AccountStateStore()
acct.apply_snapshot(balance=10000, equity=10000, free_margin=9000, margin_level_percent=1000.0, incoming_as_of_ms=5000)
stale_applied = acct.apply_snapshot(balance=1, equity=1, free_margin=1, margin_level_percent=1.0, incoming_as_of_ms=1000)
check("O005-account stale snapshot rejected after newer already applied", stale_applied is False)
check("O005-account current state reflects the NEWER snapshot", acct.current().equity == 10000)


# --- PositionState ordering: the exact required matrix ---

# 1. OPENED establishes the initial position timestamp/state.
pos = PositionStore()
pos.apply_opened("XAUUSD", "p-O005", "BUY", lot=1.00, entry_price=2400.0, grid_level=0, event_at_ms=1000)
check("O005-pos1 OPENED establishes initial state (lot=1.00)",
      pos.open_positions("XAUUSD")[0].lot == 1.00)

# 2. UPDATED with newer receivedAtMs is accepted.
pos.apply_updated("p-O005", current_pnl=8.0, lot=0.60, event_at_ms=2000)
check("O005-pos2 UPDATED with newer timestamp (2000 > 1000) is accepted (lot=0.60)",
      pos.open_positions("XAUUSD")[0].lot == 0.60)

# 3. UPDATED with equal receivedAtMs is rejected/idempotent.
pos.apply_updated("p-O005", current_pnl=99.0, lot=0.01, event_at_ms=2000)
state_after_equal = pos.open_positions("XAUUSD")[0]
check("O005-pos3 UPDATED with EQUAL timestamp (2000 == 2000) is rejected -- lot unchanged",
      state_after_equal.lot == 0.60, f"got lot={state_after_equal.lot}")
check("O005-pos3 UPDATED with EQUAL timestamp is rejected -- pnl unchanged too",
      state_after_equal.current_pnl == 8.0, f"got currentPnl={state_after_equal.current_pnl}")

# 4. UPDATED with older receivedAtMs is rejected -- THE ORIGINAL REPRODUCED
#    FAILURE, now fixed: newer lot=0.60 (ts=2000) already applied above,
#    older lot=1.00 (ts=1500) arrives now and MUST be rejected.
pos.apply_updated("p-O005", current_pnl=0.0, lot=1.00, event_at_ms=1500)
check("O005-pos4 REGRESSION: older UPDATED (ts=1500, lot=1.00) after newer (ts=2000, lot=0.60) "
      "does NOT overwrite -- final lot MUST remain 0.60",
      pos.open_positions("XAUUSD")[0].lot == 0.60,
      f"got lot={pos.open_positions('XAUUSD')[0].lot} -- THIS IS THE EXACT DEFECT FROM THE PRIOR GATE RUN")

# Partial-close sequence 1.00 -> 0.60 -> 0.40 remains monotonic even when
# events arrive OUT OF ORDER (0.40 arrives, then a stale 0.60 arrives after it).
pos.apply_updated("p-O005", current_pnl=1.0, lot=0.40, event_at_ms=3000)  # newest: 0.40
pos.apply_updated("p-O005", current_pnl=1.0, lot=0.60, event_at_ms=2500)  # stale, arrives late, ts between 2000 and 3000
check("O005-pos5 partial-close sequence stays monotonic (0.40) despite a stale 0.60 arriving after it",
      pos.open_positions("XAUUSD")[0].lot == 0.40, f"got lot={pos.open_positions('XAUUSD')[0].lot}")

# 5. CLOSED cannot be overwritten by an older UPDATED.
pos.apply_closed("p-O005", event_at_ms=4000)
check("O005-pos6 position removed after CLOSED", pos.open_positions("XAUUSD") == [])
pos.apply_updated("p-O005", current_pnl=999.0, lot=0.99, event_at_ms=3500)  # older than the close (4000), late arrival
check("O005-pos6 a late UPDATED (ts=3500) after CLOSED (ts=4000) does NOT resurrect the position",
      pos.open_positions("XAUUSD") == [], f"got {pos.open_positions('XAUUSD')}")

# 6. lot=null must preserve the current lot while still respecting event ordering.
pos2 = PositionStore()
pos2.apply_opened("XAUUSD", "p-O005b", "BUY", lot=2.00, entry_price=2400.0, grid_level=0, event_at_ms=1000)
pos2.apply_updated("p-O005b", current_pnl=5.0, lot=1.50, event_at_ms=2000)  # real lot update
pos2.apply_updated("p-O005b", current_pnl=6.0, lot=None, event_at_ms=3000)  # newer, but null lot -> preserve 1.50
check("O005-pos7 lot=null preserves current lot (1.50) while still being a valid NEWER event (pnl applied)",
      pos2.open_positions("XAUUSD")[0].lot == 1.50 and pos2.open_positions("XAUUSD")[0].current_pnl == 6.0,
      f"got {pos2.open_positions('XAUUSD')[0]}")
pos2.apply_updated("p-O005b", current_pnl=999.0, lot=None, event_at_ms=1500)  # older + null -> must still be rejected on ordering alone
check("O005-pos7 an OLDER null-lot update is still rejected on ordering grounds (pnl must NOT become 999)",
      pos2.open_positions("XAUUSD")[0].current_pnl == 6.0, f"got currentPnl={pos2.open_positions('XAUUSD')[0].current_pnl}")

# 7. Multiple positions must maintain independent ordering state.
pos3 = PositionStore()
pos3.apply_opened("XAUUSD", "pA", "BUY", lot=1.0, entry_price=2400.0, grid_level=0, event_at_ms=1000)
pos3.apply_opened("XAUUSD", "pB", "SELL", lot=2.0, entry_price=2410.0, grid_level=1, event_at_ms=5000)  # pB's clock is far ahead of pA's
pos3.apply_updated("pA", current_pnl=1.0, lot=0.5, event_at_ms=2000)  # newer relative to pA (1000), fine
pos3.apply_updated("pB", current_pnl=2.0, lot=1.5, event_at_ms=2000)  # OLDER relative to pB (5000) -- must be rejected for pB specifically
by_id = {p.position_id: p for p in pos3.open_positions("XAUUSD")}
check("O005-pos8 independent ordering: pA's update (ts=2000 > pA's 1000) applied -> lot=0.5",
      by_id["pA"].lot == 0.5, f"got {by_id['pA'].lot}")
check("O005-pos8 independent ordering: pB's update (ts=2000 < pB's 5000) rejected -> lot stays 2.0",
      by_id["pB"].lot == 2.0, f"got {by_id['pB'].lot} -- would indicate pA/pB ordering state is shared, not independent")

print(f"\nTOTAL: {passed} passed, {failed} failed")
sys.exit(1 if failed else 0)
