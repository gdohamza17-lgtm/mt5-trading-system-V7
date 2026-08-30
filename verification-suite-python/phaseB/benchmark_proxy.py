import os
"""
PROXY BENCHMARK ONLY — Python 3, this sandbox. NOT a JVM/Kotlin number.
Per explicit instruction after Phase A: JVM/Kotlin performance verification
is PENDING and stays PENDING until a real Gradle/kotlinc toolchain is
available (still absent here: no javac, no kotlinc, network egress
disabled). This script measures the Python port only, to show the
algorithmic shape of the added cost (DOM+Liquidity+PriceLevelTracker,
Before) vs (DOM+Liquidity+PriceLevelTracker+LiquidityZoneEngine+
WallClassifier, After) — never to be quoted as, compared to, or reported
as a real Kotlin/Android latency figure anywhere.
"""
import random
import sys
import time

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseA"))
from price_level_tracker import PriceLevelTracker, before_naive_sum
from liquidity_zone_engine import LiquidityZoneEngine, WallClassifier, Side as ZoneSide

random.seed(7)

LEVELS_PER_SIDE = 10
N_UPDATES = 100_000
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


def to_zone_levels(tracker_snapshot):
    return [(ZoneSide.BID if s.side.name == "BID" else ZoneSide.ASK, s.price, s.current_volume) for s in tracker_snapshot]


# ---- BEFORE: Phase A's baseline (naive sum + PriceLevelTracker only, no zones/walls) ----
random.seed(7)
bid, ask = make_book()
tracker = PriceLevelTracker()
now_ns = 0
start = time.perf_counter()
for i in range(N_UPDATES):
    bid, ask = make_book() if i % 50 == 0 else mutate_book(bid, ask)
    now_ns += 1_000_000
    before_naive_sum(bid, ask)
    tracker.on_depth_update("XAUUSD", bid, ask, now_ns)
before_elapsed = time.perf_counter() - start

# ---- AFTER: + LiquidityZoneEngine + WallClassifier every update ----
random.seed(7)
bid, ask = make_book()
tracker2 = PriceLevelTracker()
zone_engine = LiquidityZoneEngine(zone_width=ZONE_WIDTH)
wall_classifier = WallClassifier(wall_min_peak_volume=3.0)
now_ns = 0
start = time.perf_counter()
for i in range(N_UPDATES):
    bid, ask = make_book() if i % 50 == 0 else mutate_book(bid, ask)
    now_ns += 1_000_000
    before_naive_sum(bid, ask)
    tracker2.on_depth_update("XAUUSD", bid, ask, now_ns)
    # PriceLevelTracker (Python port) doesn't expose snapshotAll in this
    # from bid/ask for this benchmark's purposes (same information content).
    levels = [(ZoneSide.BID, p, v) for p, v in bid] + [(ZoneSide.ASK, p, v) for p, v in ask]
    best_bid = max(p for p, _ in bid)
    best_ask = min(p for p, _ in ask)
    zones = zone_engine.on_depth_update("XAUUSD", levels, best_bid, best_ask, now_ns)
    for z in zones:
        wall_classifier.classify(z)
after_elapsed = time.perf_counter() - start

print(f"N_UPDATES = {N_UPDATES}, LEVELS_PER_SIDE = {LEVELS_PER_SIDE}, ZONE_WIDTH = {ZONE_WIDTH}")
print()
print(f"BEFORE (naive sum + PriceLevelTracker only, Phase A end-state): {before_elapsed:.4f}s total, "
      f"{before_elapsed / N_UPDATES * 1e6:.3f} microseconds/update (Python proxy, NOT JVM)")
print(f"AFTER  (+ LiquidityZoneEngine + WallClassifier):                {after_elapsed:.4f}s total, "
      f"{after_elapsed / N_UPDATES * 1e6:.3f} microseconds/update (Python proxy, NOT JVM)")
print()
ratio = after_elapsed / before_elapsed
print(f"AFTER / BEFORE ratio (Python proxy, this sandbox only): {ratio:.2f}x")
print()
print("JVM/Kotlin performance verification = PENDING. These numbers are Python-only,")
print("measure algorithmic shape (added zone-clustering + wall-classification cost per")
print("update), and must NOT be cited as, compared against, or presented as a real")
print("Kotlin/Android latency figure in this or any later report.")
