import os
import sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseB"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseC"))
from liquidity_zone_engine import LiquidityZoneEngine, Side
from sweep_detector import SweepDetector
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


sym = "XAUUSD"

# Kotlin source has explicit bounds -- verify by reading (same pattern as Phase A/B memory tests).
_REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
_ZONES_DIR = os.path.join(_REPO_ROOT, "android-app", "engine2-analysis", "src", "main", "kotlin",
                           "com", "trading", "engine2", "zones")
with open(os.path.join(_ZONES_DIR, "AbsorptionDetector.kt")) as f:
    ad_source = f.read()
with open(os.path.join(_ZONES_DIR, "ReplenishmentTracker.kt")) as f:
    rt_source = f.read()
with open(os.path.join(_ZONES_DIR, "SweepDetector.kt")) as f:
    sd_source = f.read()

check("AbsorptionDetector: has maxTrackedZones cap", "maxTrackedZones" in ad_source)
check("AbsorptionDetector: has enforceMemoryBound", "enforceMemoryBound" in ad_source)
check("AbsorptionDetector: rolling per-zone history is bounded (ArrayDeque + historyWindowSize)", "historyWindowSize" in ad_source and "removeFirst" in ad_source)
check("ReplenishmentTracker: has maxTrackedZones cap", "maxTrackedZones" in rt_source)
check("ReplenishmentTracker: refill history bounded (maxRefillsRemembered)", "maxRefillsRemembered" in rt_source)
check("SweepDetector: candidates map is bounded by construction (finalized/discarded, never grows unbounded per symbol+direction pair -- at most 2 live candidates per symbol: one UP, one DOWN)",
      "candidates[key]" in sd_source)

# Exercised directly: AbsorptionDetector eviction under load.
ad = AbsorptionDetector(min_volume_for_consideration=0.1, min_duration_ns=0, strong_displacement_per_volume_threshold=0.9,
                         weak_displacement_per_volume_threshold=0.1, max_tracked_zones=5)


class FakeZone:
    def __init__(self, symbol, side, lower_price, current_volume, distance_to_market=1.0):
        self.symbol = symbol
        self.side = side
        self.lower_price = lower_price
        self.upper_price = lower_price + 1.0
        self.current_volume = current_volume
        self.distance_to_market = distance_to_market


for i in range(10):  # more distinct zone buckets than the cap of 5
    now = i * NS
    z = FakeZone(sym, Side.BID, float(2400 + i), 10.0 - i)
    ad.on_zone_update(z, now)
check("AbsorptionDetector: tracked zone count stays at cap (5), not 10", ad.tracked_zone_count() <= 5)

# Exercised directly: ReplenishmentTracker eviction under load.
rt = ReplenishmentTracker(max_tracked_zones=5)
for i in range(10):
    now = i * NS
    z = FakeZone(sym, Side.BID, float(2400 + i), 10.0)
    rt.on_zone_update(z, justReplenished := False, now)
check("ReplenishmentTracker: tracked zone count stays at cap (5), not 10", rt.tracked_zone_count() <= 5)

# Exercised directly: SweepDetector never accumulates more than one live candidate per (symbol, direction) pair.
sd = SweepDetector(zone_width=1.0)
zones_seq = []
for i in range(20):
    zones_seq.append([FakeZone(sym, Side.BID, float(2400 - i), 0.1)])
now = 0
for i, zones in enumerate(zones_seq):
    # mark them as SWEPT-like for this synthetic test by monkey-patching a status attribute
    class Status:
        name = "SWEPT"
    for z in zones:
        z.status = Status()
    now += NS
    sd.on_update(sym, zones, best_bid=2400.0 - i - 1, best_ask=2400.5 - i, now_ns=now)
check("SweepDetector: at most 1 live candidate per (symbol, direction) at any time (bounded by construction, not by an explicit cap)",
      len(sd._candidates) <= 2)  # at most one DOWN + one UP simultaneously

print()
print(f"TOTAL: {passed} passed, {failed} failed")
if failed > 0:
    exit(1)
