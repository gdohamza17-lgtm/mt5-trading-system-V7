import os
"""
PROXY BENCHMARK ONLY -- Python 3, this sandbox. NOT a JVM/Kotlin number.
JVM/Kotlin performance verification remains PENDING (unchanged since Phase
A/B -- still no javac/kotlinc/network here). Measures algorithmic shape
only: cost of adding SweepDetector + AbsorptionDetector + ReplenishmentTracker
on top of Phase B's zone+wall pipeline, and breaks out each stage
individually as requested (update processing, zone update, sweep check,
absorption check, replenishment check).
"""
import random
import sys
import time

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseA"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseB"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseC"))
from price_level_tracker import PriceLevelTracker, before_naive_sum
from liquidity_zone_engine import LiquidityZoneEngine, WallClassifier, Side as ZoneSide
from sweep_detector import SweepDetector
from absorption_detector import AbsorptionDetector
from replenishment_tracker import ReplenishmentTracker

random.seed(11)

LEVELS_PER_SIDE = 10
N_UPDATES = 60_000
ZONE_WIDTH = 0.5


def make_book(base_price=2400.0):
    bid = [(round(base_price - i * 0.1, 2), round(random.uniform(0.1, 5.0), 2)) for i in range(LEVELS_PER_SIDE)]
    ask = [(round(base_price + 0.1 + i * 0.1, 2), round(random.uniform(0.1, 5.0), 2)) for i in range(LEVELS_PER_SIDE)]
    return bid, ask


def mutate_book(bid, ask):
    bid, ask = list(bid), list(ask)
    for _ in range(random.randint(1, 3)):
        side = bid if random.random() < 0.5 else ask
        i = random.randrange(len(side))
        p, v = side[i]
        side[i] = (p, max(0.0, round(v + random.uniform(-1.0, 1.0), 2)))
    return bid, ask


def run_before():
    random.seed(11)
    bid, ask = make_book()
    tracker = PriceLevelTracker()
    zone_engine = LiquidityZoneEngine(zone_width=ZONE_WIDTH)
    wall_classifier = WallClassifier(wall_min_peak_volume=3.0)
    now_ns = 0
    start = time.perf_counter()
    for i in range(N_UPDATES):
        bid, ask = make_book() if i % 50 == 0 else mutate_book(bid, ask)
        now_ns += 1_000_000
        before_naive_sum(bid, ask)
        tracker.on_depth_update("XAUUSD", bid, ask, now_ns)
        levels = [(ZoneSide.BID, p, v) for p, v in bid] + [(ZoneSide.ASK, p, v) for p, v in ask]
        best_bid = max(p for p, _ in bid)
        best_ask = min(p for p, _ in ask)
        zones = zone_engine.on_depth_update("XAUUSD", levels, best_bid, best_ask, now_ns)
        for z in zones:
            wall_classifier.classify(z)
    return time.perf_counter() - start


def run_after():
    random.seed(11)
    bid, ask = make_book()
    tracker = PriceLevelTracker()
    zone_engine = LiquidityZoneEngine(zone_width=ZONE_WIDTH)
    wall_classifier = WallClassifier(wall_min_peak_volume=3.0)
    sweep_detector = SweepDetector(zone_width=ZONE_WIDTH)
    absorption_detector = AbsorptionDetector(min_volume_for_consideration=1.0, min_duration_ns=1_000_000_000,
                                              strong_displacement_per_volume_threshold=0.5, weak_displacement_per_volume_threshold=0.1)
    replenishment_tracker = ReplenishmentTracker()
    now_ns = 0

    t_zone_total = 0.0
    t_sweep_total = 0.0
    t_absorption_total = 0.0
    t_replenishment_total = 0.0

    start = time.perf_counter()
    for i in range(N_UPDATES):
        bid, ask = make_book() if i % 50 == 0 else mutate_book(bid, ask)
        now_ns += 1_000_000
        before_naive_sum(bid, ask)
        tracker.on_depth_update("XAUUSD", bid, ask, now_ns)
        levels = [(ZoneSide.BID, p, v) for p, v in bid] + [(ZoneSide.ASK, p, v) for p, v in ask]
        best_bid = max(p for p, _ in bid)
        best_ask = min(p for p, _ in ask)

        t0 = time.perf_counter()
        zones = zone_engine.on_depth_update("XAUUSD", levels, best_bid, best_ask, now_ns)
        for z in zones:
            wall_classifier.classify(z)
        t1 = time.perf_counter()
        t_zone_total += (t1 - t0)

        t0 = time.perf_counter()
        sweep_detector.on_update("XAUUSD", zones, best_bid, best_ask, now_ns)
        t1 = time.perf_counter()
        t_sweep_total += (t1 - t0)

        t0 = time.perf_counter()
        for z in zones:
            absorption_detector.on_zone_update(z, now_ns)
        t1 = time.perf_counter()
        t_absorption_total += (t1 - t0)

        t0 = time.perf_counter()
        for z in zones:
            replenishment_tracker.on_zone_update(z, z.status.name == "REPLENISHING", now_ns)
        t1 = time.perf_counter()
        t_replenishment_total += (t1 - t0)

    total = time.perf_counter() - start
    return total, t_zone_total, t_sweep_total, t_absorption_total, t_replenishment_total


before_elapsed = run_before()
after_total, t_zone, t_sweep, t_absorption, t_replenishment = run_after()

print(f"N_UPDATES = {N_UPDATES}, LEVELS_PER_SIDE = {LEVELS_PER_SIDE}, ZONE_WIDTH = {ZONE_WIDTH}")
print()
print(f"BEFORE Phase C (Phase B end-state: PriceLevelTracker + Zone + Wall): {before_elapsed:.4f}s total, "
      f"{before_elapsed / N_UPDATES * 1e6:.3f} microseconds/update (Python proxy, NOT JVM)")
print(f"AFTER Phase C  (+ Sweep + Absorption + Replenishment):              {after_total:.4f}s total, "
      f"{after_total / N_UPDATES * 1e6:.3f} microseconds/update (Python proxy, NOT JVM)")
print()
print(f"AFTER / BEFORE ratio (Python proxy, this sandbox only): {after_total / before_elapsed:.2f}x")
print()
print("Per-stage breakdown within AFTER (Python proxy, this sandbox only):")
print(f"  zone update (Zone+Wall, same as Before's per-update cost): {t_zone / N_UPDATES * 1e6:.3f} us/update")
print(f"  sweep check:          {t_sweep / N_UPDATES * 1e6:.3f} us/update")
print(f"  absorption check:     {t_absorption / N_UPDATES * 1e6:.3f} us/update")
print(f"  replenishment check:  {t_replenishment / N_UPDATES * 1e6:.3f} us/update")
print()
print("JVM/Kotlin performance verification = PENDING. These numbers are Python-only proxy")
print("measurements of algorithmic shape and must NOT be cited as, compared against, or")
print("presented as real Kotlin/Android latency figures in this or any later report.")
