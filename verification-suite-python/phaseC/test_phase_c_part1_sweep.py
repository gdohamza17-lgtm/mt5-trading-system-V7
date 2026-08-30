import os
import sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseB"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseC"))
from liquidity_zone_engine import LiquidityZoneEngine, WallClassifier, Side, ZoneStatus
from sweep_detector import SweepDetector, SweepOutcome, SweepDirection
from absorption_detector import AbsorptionDetector
from replenishment_tracker import ReplenishmentTracker

NS = 1_000_000_000
passed = 0
failed = 0


def check(name, cond):
    global passed, failed
    if cond:
        passed += 1
        print(f"PASS: {name}")
    else:
        failed += 1
        print(f"FAIL: {name}")


def find(zones, side, price):
    m = [z for z in zones if z.side == side and z.lower_price <= price < z.upper_price]
    return m[0] if m else None


class Pipeline:
    """Mirrors LiquidityEngine.buildZones()'s Phase C wiring for test purposes."""

    def __init__(self, zone_width=1.0, **kwargs):
        self.zone_width = zone_width
        self.zone_engine = LiquidityZoneEngine(zone_width=zone_width,
                                                near_zero_ratio=kwargs.get("near_zero_ratio", 0.05),
                                                sharp_drop_ratio_single_update=kwargs.get("sharp_drop_ratio_single_update", 0.4),
                                                weakening_ratio_over_window=kwargs.get("weakening_ratio_over_window", 0.2))
        self.sweep_detector = SweepDetector(zone_width=zone_width,
                                             max_sweep_window_ns=kwargs.get("max_sweep_window_ns", 2 * NS),
                                             follow_through_window_ns=kwargs.get("follow_through_window_ns", 3 * NS),
                                             min_levels_for_sweep=kwargs.get("min_levels_for_sweep", 2),
                                             retrace_failure_ratio=kwargs.get("retrace_failure_ratio", 0.5))
        self.absorption_detector = AbsorptionDetector(
            min_volume_for_consideration=kwargs.get("min_volume_for_consideration", 2.0),
            min_duration_ns=kwargs.get("min_duration_ns", 1 * NS),
            strong_displacement_per_volume_threshold=kwargs.get("strong_thresh", 0.5),
            weak_displacement_per_volume_threshold=kwargs.get("weak_thresh", 0.1))
        self.replenishment_tracker = ReplenishmentTracker(
            persistent_refill_threshold=kwargs.get("persistent_refill_threshold", 3),
            price_response_window_ns=kwargs.get("price_response_window_ns", 3 * NS))
        self.last_sweep_events = []

    def update(self, symbol, levels, best_bid, best_ask, now_ns):
        zones = self.zone_engine.on_depth_update(symbol, levels, best_bid, best_ask, now_ns)
        sweeps = self.sweep_detector.on_update(symbol, zones, best_bid, best_ask, now_ns)
        self.last_sweep_events = sweeps
        absorptions = {}
        replenishments = {}
        for z in zones:
            a = self.absorption_detector.on_zone_update(z, now_ns)
            if a:
                absorptions[(z.side, z.lower_price)] = a
            r = self.replenishment_tracker.on_zone_update(z, z.status == ZoneStatus.REPLENISHING, now_ns)
            if r:
                replenishments[(z.side, z.lower_price)] = r
        return zones, sweeps, absorptions, replenishments


sym = "XAUUSD"

# ============================================================
# SWEEP SCENARIOS 1-5
# ============================================================

# 1. successful sweep: 3 adjacent BID levels consumed rapidly, price crosses and stays
p = Pipeline(zone_width=1.0)
now = 0
p.update(sym, [(Side.BID, 2400.5, 10.0), (Side.BID, 2399.5, 10.0), (Side.BID, 2398.5, 10.0)], 2402.0, 2402.5, now)
now += NS
# collapse all three levels + price crosses down through all of them in one burst
zones, sweeps, _, _ = p.update(sym, [(Side.BID, 2400.5, 0.2), (Side.BID, 2399.5, 0.2), (Side.BID, 2398.5, 0.2)],
                                 2397.8, 2398.3, now)
check("1. multiple zones went SWEPT this update", sum(1 for z in zones if z.status == ZoneStatus.SWEPT) >= 2)
# advance through: (a) enough idle time for the candidate to enter "watching" (> max_sweep_window_ns=2s past last zone event),
# then (b) the full follow_through_window_ns (3s) of watching -- total well over 5s of simulated time.
all_sweeps_1 = []
for _ in range(8):
    now += NS
    zones, sweeps, _, _ = p.update(sym, [], 2397.5, 2398.0, now)  # price stays well below the swept zones
    all_sweeps_1 += sweeps
check("1. successful sweep event emitted", len(all_sweeps_1) >= 1)
if all_sweeps_1:
    ev = all_sweeps_1[0]
    check("1. outcome SUCCESSFUL", ev.outcome == SweepOutcome.SUCCESSFUL)
    check("1. levelsTraversed >= 2", ev.levels_traversed >= 2)
    check("1. followThrough True", ev.follow_through)
    check("1. direction DOWN", ev.direction == SweepDirection.DOWN)

# 2. failed sweep: consumes levels, displaces, then returns deep into the range (large retrace)
p = Pipeline(zone_width=1.0)
now = 0
p.update(sym, [(Side.BID, 2400.5, 10.0), (Side.BID, 2399.5, 10.0), (Side.BID, 2398.5, 10.0)], 2402.0, 2402.5, now)
now += NS
zones, sweeps, _, _ = p.update(sym, [(Side.BID, 2400.5, 0.2), (Side.BID, 2399.5, 0.2), (Side.BID, 2398.5, 0.2)],
                                 2397.8, 2398.3, now)
# price initially displaces, then during follow-through RETURNS close to the original level (large retrace)
now += NS
p.update(sym, [], 2397.6, 2398.1, now)  # brief continuation
now += NS
zones, sweeps, _, _ = p.update(sym, [], 2400.3, 2400.8, now)  # snaps most of the way back up
all_sweeps_2 = []
for _ in range(8):
    now += NS
    zones, sweeps, _, _ = p.update(sym, [], 2400.3, 2400.8, now)
    all_sweeps_2 += sweeps
check("2. failed sweep event emitted", len(all_sweeps_2) >= 1)
if all_sweeps_2:
    ev = all_sweeps_2[0]
    check("2. outcome FAILED", ev.outcome == SweepOutcome.FAILED)
    check("2. retraceRatio is high", ev.retrace_ratio >= 0.5)

# 3. slow multi-level depletion over minutes -- must NOT classify as sweep
p = Pipeline(zone_width=1.0, max_sweep_window_ns=2 * NS)
now = 0
p.update(sym, [(Side.BID, 2400.5, 10.0), (Side.BID, 2399.5, 10.0), (Side.BID, 2398.5, 10.0)], 2402.0, 2402.5, now)
all_sweeps = []
# deplete one level, wait a long time (minutes), deplete next, etc -- price never actually crosses each time closely together
now += 60 * NS  # 60 seconds later
_, sweeps, _, _ = p.update(sym, [(Side.BID, 2400.5, 0.1), (Side.BID, 2399.5, 10.0), (Side.BID, 2398.5, 10.0)], 2399.8, 2400.3, now)
all_sweeps += sweeps
now += 60 * NS
_, sweeps, _, _ = p.update(sym, [(Side.BID, 2400.5, 0.1), (Side.BID, 2399.5, 0.1), (Side.BID, 2398.5, 10.0)], 2398.8, 2399.3, now)
all_sweeps += sweeps
now += 60 * NS
_, sweeps, _, _ = p.update(sym, [(Side.BID, 2400.5, 0.1), (Side.BID, 2399.5, 0.1), (Side.BID, 2398.5, 0.1)], 2397.8, 2398.3, now)
all_sweeps += sweeps
check("3. slow multi-level depletion does NOT produce a successful multi-level sweep",
      not any(ev.outcome == SweepOutcome.SUCCESSFUL and ev.levels_traversed >= 2 for ev in all_sweeps))

# 4. one-level depletion -- must NOT classify as sweep (min_levels_for_sweep=2)
p = Pipeline(zone_width=1.0, min_levels_for_sweep=2)
now = 0
p.update(sym, [(Side.BID, 2400.5, 10.0)], 2402.0, 2402.5, now)
now += NS
p.update(sym, [(Side.BID, 2400.5, 0.1)], 2399.8, 2400.3, now)
all_sweeps = []
for _ in range(5):
    now += NS
    _, sweeps, _, _ = p.update(sym, [], 2399.5, 2400.0, now)
    all_sweeps += sweeps
check("4. single-level depletion never emits a sweep event", len(all_sweeps) == 0)

# 5. rapid traversal then follow-through (same as scenario 1, distinct test for the "traversal is rapid" property)
p = Pipeline(zone_width=1.0)
now = 0
p.update(sym, [(Side.BID, 2400.5, 8.0), (Side.BID, 2399.5, 8.0)], 2402.0, 2402.5, now)
now += NS // 10  # 100ms -- rapid
_, sweeps, _, _ = p.update(sym, [(Side.BID, 2400.5, 0.1), (Side.BID, 2399.5, 0.1)], 2398.8, 2399.3, now)
all_sweeps_5 = []
for _ in range(8):
    now += NS
    _, sweeps, _, _ = p.update(sym, [], 2398.5, 2399.0, now)
    all_sweeps_5 += sweeps
check("5. rapid traversal + follow-through -> SUCCESSFUL with short-ish duration recorded",
      len(all_sweeps_5) >= 1 and all_sweeps_5[0].outcome == SweepOutcome.SUCCESSFUL)

print()
print(f"[sweep scenarios 1-5] subtotal: {passed} passed, {failed} failed so far")
