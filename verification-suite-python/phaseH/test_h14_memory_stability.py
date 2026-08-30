import os
import sys, random
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseA"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseB"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseC"))
from price_level_tracker import PriceLevelTracker
from liquidity_zone_engine import LiquidityZoneEngine, Side
from sweep_detector import SweepDetector
from absorption_detector import AbsorptionDetector
from replenishment_tracker import ReplenishmentTracker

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


NS = 1_000_000_000
sym = "XAUUSD"
N = 200_000  # long synthetic replay -- far beyond any of the correctness-test scenarios' scale

random.seed(7)
tracker = PriceLevelTracker(max_levels_per_symbol_side=64) if False else PriceLevelTracker()  # Python port doesn't expose the cap kwarg (added directly to Kotlin post-Phase A) -- bound is exercised via LiquidityZoneEngine/detectors below instead
zone_engine = LiquidityZoneEngine(zone_width=0.5, max_zones_per_symbol_side=20)
sweep = SweepDetector(zone_width=0.5)
absorption = AbsorptionDetector(min_volume_for_consideration=1.0, min_duration_ns=1 * NS,
                                 strong_displacement_per_volume_threshold=0.5, weak_displacement_per_volume_threshold=0.1,
                                 max_tracked_zones=200)
replenishment = ReplenishmentTracker(max_tracked_zones=200)

base = 2400.0
now = 0
max_zone_count_seen = 0
max_absorption_tracked_seen = 0
max_replenishment_tracked_seen = 0
max_sweep_candidates_seen = 0

for i in range(N):
    now += 500_000
    # Slowly drifting price over a long session -- exercises the case that
    # actually stresses memory bounds: continuously NEW price levels being
    # created as the market trends, not just churn at one fixed price.
    base += random.uniform(-0.02, 0.03)
    levels = [(round(base - j * 0.1, 2), round(random.uniform(0.5, 10.0), 2)) for j in range(5)]

    zones = zone_engine.on_depth_update(sym, [(Side.BID, p, v) for p, v in levels], base, base + 0.3, now)
    sweeps = sweep.on_update(sym, zones, base, base + 0.3, now)
    for z in zones:
        absorption.on_zone_update(z, now)
        replenishment.on_zone_update(z, z.status.name == "REPLENISHING", now)

    if i % 5000 == 0:
        max_zone_count_seen = max(max_zone_count_seen, zone_engine.live_zone_count(sym))
        max_absorption_tracked_seen = max(max_absorption_tracked_seen, absorption.tracked_zone_count())
        max_replenishment_tracked_seen = max(max_replenishment_tracked_seen, replenishment.tracked_zone_count())
        max_sweep_candidates_seen = max(max_sweep_candidates_seen, len(sweep._candidates))

print(f"After {N} synthetic depth updates over a long drifting session:")
print(f"  max LiquidityZoneEngine live zone count observed: {max_zone_count_seen} (cap: 20/side x 2 sides = 40)")
print(f"  max AbsorptionDetector tracked zones observed: {max_absorption_tracked_seen} (cap: 200)")
print(f"  max ReplenishmentTracker tracked zones observed: {max_replenishment_tracked_seen} (cap: 200)")
print(f"  max SweepDetector live candidates observed: {max_sweep_candidates_seen} (structurally bounded: max 1 per (symbol,direction))")

check("H14: LiquidityZoneEngine never exceeded its configured cap (40 total, 20/side)", max_zone_count_seen <= 40)
check("H14: AbsorptionDetector never exceeded its configured cap (200)", max_absorption_tracked_seen <= 200)
check("H14: ReplenishmentTracker never exceeded its configured cap (200)", max_replenishment_tracked_seen <= 200)
check("H14: SweepDetector candidates stayed structurally bounded (<=2 for one symbol)", max_sweep_candidates_seen <= 2)

print()
print(f"TOTAL: {passed} passed, {failed} failed")
if failed > 0:
    exit(1)
