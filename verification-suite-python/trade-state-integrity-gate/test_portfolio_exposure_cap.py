"""
Portfolio-level exposure fix — PYTHON PROXY test, actually executed.

Audit conclusion (see chat report for full source citations): RiskConfig.
maxExposureLots is a PORTFOLIO-level cap -- BUY exposure + SELL exposure <=
maxExposureLots, not each direction independently <= maxExposureLots. This
proves that invariant against the exact production formula
(HardRiskVetoChecker.kt line 49, ported verbatim as
kotlin_proxy.exposure_limit_exceeded), for the required scenario and its
four mirrored cases.
"""
import sys, os
sys.path.insert(0, os.path.dirname(__file__))
from kotlin_proxy import PositionStore, exposure_limit_exceeded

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
MAX_EXPOSURE = 5.0

# === Required adversarial scenario: BUY 3.0 + SELL 3.0, max=5.0 ===
# Aggregate = 6.0 >= 5.0 -> entry veto must reject ANY additional exposure,
# even though NEITHER direction alone (3.0) is anywhere near the cap.

pos = PositionStore()
pos.apply_opened(SYM, "buy1", "BUY", lot=3.0, entry_price=2400.0, grid_level=0, event_at_ms=100)
pos.apply_opened(SYM, "sell1", "SELL", lot=3.0, entry_price=2410.0, grid_level=0, event_at_ms=101)

buy_only = pos.grid_state(SYM, "BUY").total_lot
sell_only = pos.grid_state(SYM, "SELL").total_lot
aggregate = pos.total_exposure_lots(SYM)

check("Required scenario: GridState(BUY).totalLot == 3.0 (direction-scoped, unaffected by this fix)", buy_only == 3.0)
check("Required scenario: GridState(SELL).totalLot == 3.0 (direction-scoped, unaffected by this fix)", sell_only == 3.0)
check("Required scenario: totalExposureLots(XAUUSD) == 6.0 (portfolio-level aggregate)", aggregate == 6.0)

check("Required scenario: per-direction reading (3.0) would WRONGLY pass the veto (3.0 < 5.0) -- this is exactly the bug being fixed",
      not exposure_limit_exceeded(buy_only, MAX_EXPOSURE) and not exposure_limit_exceeded(sell_only, MAX_EXPOSURE))
check("Required scenario: aggregate reading (6.0) correctly VETOES -- 6.0 >= 5.0",
      exposure_limit_exceeded(aggregate, MAX_EXPOSURE))

# === Mirrored case 1: BUY only ===
pos_buy_only = PositionStore()
pos_buy_only.apply_opened(SYM, "buy1", "BUY", lot=3.0, entry_price=2400.0, grid_level=0, event_at_ms=100)
agg = pos_buy_only.total_exposure_lots(SYM)
check("Mirrored: BUY only (3.0), max=5.0 -> NOT vetoed", not exposure_limit_exceeded(agg, MAX_EXPOSURE), f"aggregate={agg}")

# === Mirrored case 2: SELL only ===
pos_sell_only = PositionStore()
pos_sell_only.apply_opened(SYM, "sell1", "SELL", lot=3.0, entry_price=2410.0, grid_level=0, event_at_ms=100)
agg = pos_sell_only.total_exposure_lots(SYM)
check("Mirrored: SELL only (3.0), max=5.0 -> NOT vetoed", not exposure_limit_exceeded(agg, MAX_EXPOSURE), f"aggregate={agg}")

# === Mirrored case 3: BUY + SELL below cap ===
pos_below = PositionStore()
pos_below.apply_opened(SYM, "buy1", "BUY", lot=1.5, entry_price=2400.0, grid_level=0, event_at_ms=100)
pos_below.apply_opened(SYM, "sell1", "SELL", lot=1.0, entry_price=2410.0, grid_level=0, event_at_ms=101)
agg = pos_below.total_exposure_lots(SYM)
check("Mirrored: BUY 1.5 + SELL 1.0 == 2.5, max=5.0 -> NOT vetoed (genuinely below cap)",
      not exposure_limit_exceeded(agg, MAX_EXPOSURE), f"aggregate={agg}")
check("Mirrored: BUY 1.5 + SELL 1.0 aggregate == 2.5, not 1.5 and not 1.0", agg == 2.5)

# === Mirrored case 4: BUY + SELL above cap ===
pos_above = PositionStore()
pos_above.apply_opened(SYM, "buy1", "BUY", lot=3.5, entry_price=2400.0, grid_level=0, event_at_ms=100)
pos_above.apply_opened(SYM, "sell1", "SELL", lot=2.0, entry_price=2410.0, grid_level=0, event_at_ms=101)
agg = pos_above.total_exposure_lots(SYM)
check("Mirrored: BUY 3.5 + SELL 2.0 == 5.5, max=5.0 -> VETOED (aggregate above cap)",
      exposure_limit_exceeded(agg, MAX_EXPOSURE), f"aggregate={agg}")
check("Mirrored: BUY 3.5 + SELL 2.0 aggregate == 5.5, not 3.5 and not 2.0", agg == 5.5)

# === Cross-check: basket-level state (GridState per direction) must remain
# COMPLETELY unaffected by this fix -- the fix only changes what feeds
# maxExposureLots, nothing about per-direction basket data. ===
check("Cross-check: GridState(BUY) in the above-cap scenario still independently reports 3.5, not 5.5 or 2.0",
      pos_above.grid_state(SYM, "BUY").total_lot == 3.5)
check("Cross-check: GridState(SELL) in the above-cap scenario still independently reports 2.0, not 5.5 or 3.5",
      pos_above.grid_state(SYM, "SELL").total_lot == 2.0)

print(f"\nTOTAL: {passed} passed, {failed} failed")
sys.exit(1 if failed else 0)
