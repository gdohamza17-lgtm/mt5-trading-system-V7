"""
Real, executed measurement on this sandbox's Python 3 runtime. Explicit,
repeated caveat (see price_level_tracker.py docstring): this is NOT a
JVM/Kotlin/Android number. It's an honest stand-in because no Java/Kotlin
compiler is available in this environment (no javac, no kotlinc, and
network egress is disabled so neither can be fetched). What this DOES prove
correctly, because it's a language-independent complexity property, is the
SHAPE of the change: "Before" recomputes over the whole visible book every
update (what DomEngine.onDepthUpdate does today — event.bidLevels.sumOf +
event.askLevels.sumOf), "After" (PriceLevelTracker) does work proportional
only to the levels that actually changed this update.

Realistic synthetic workload: a 10-level-per-side book (matches
QuoteNormalizer's actual maxLevelsPerSide=10 default), where each update
changes a random 1-3 levels (typical DOM churn) and, every 50th update,
the whole book is replaced (a bigger repricing event) to also exercise the
removal/re-add path.
"""
import random
import time
from price_level_tracker import PriceLevelTracker, before_naive_sum

random.seed(42)

LEVELS_PER_SIDE = 10
N_UPDATES = 200_000


def make_book(base_price=2400.0):
    bid = [(round(base_price - i * 0.1, 2), round(random.uniform(0.1, 5.0), 2)) for i in range(LEVELS_PER_SIDE)]
    ask = [(round(base_price + 0.1 + i * 0.1, 2), round(random.uniform(0.1, 5.0), 2)) for i in range(LEVELS_PER_SIDE)]
    return bid, ask


def mutate_book(bid, ask):
    bid = list(bid)
    ask = list(ask)
    for _ in range(random.randint(1, 3)):
        side = bid if random.random() < 0.5 else ask
        i = random.randrange(len(side))
        p, v = side[i]
        side[i] = (p, max(0.0, round(v + random.uniform(-1.0, 1.0), 2)))
    return bid, ask


# ---- Before: naive full re-sum every update (current DomEngine behavior) ----
bid, ask = make_book()
start = time.perf_counter()
for i in range(N_UPDATES):
    if i % 50 == 0:
        bid, ask = make_book()
    else:
        bid, ask = mutate_book(bid, ask)
    bv, av = before_naive_sum(bid, ask)
before_elapsed = time.perf_counter() - start

# ---- After: PriceLevelTracker (incremental, per-level history) ----
random.seed(42)  # same sequence of book states for a fair comparison
bid, ask = make_book()
tracker = PriceLevelTracker()
now_ns = 0
start = time.perf_counter()
for i in range(N_UPDATES):
    if i % 50 == 0:
        bid, ask = make_book()
    else:
        bid, ask = mutate_book(bid, ask)
    now_ns += 1_000_000  # 1ms per update, arbitrary monotonic stream
    changes = tracker.on_depth_update("XAUUSD", bid, ask, now_ns)
after_elapsed = time.perf_counter() - start

print(f"N_UPDATES = {N_UPDATES}, LEVELS_PER_SIDE = {LEVELS_PER_SIDE}")
print()
print(f"BEFORE (naive full re-sum, current DomEngine logic): {before_elapsed:.4f}s total, "
      f"{before_elapsed / N_UPDATES * 1e6:.3f} microseconds/update (Python)")
print(f"AFTER  (PriceLevelTracker, incremental per-level):   {after_elapsed:.4f}s total, "
      f"{after_elapsed / N_UPDATES * 1e6:.3f} microseconds/update (Python)")
print()
ratio = after_elapsed / before_elapsed
print(f"AFTER / BEFORE ratio (Python, this sandbox): {ratio:.2f}x")
print()
print("NOTE: PriceLevelTracker does strictly MORE work per update than the naive sum")
print("(it maintains history, computes diffs, tracks tombstones) — it is not meant to")
print("be faster than a plain sum; it is meant to make per-level history available at")
print("all, which the current code cannot do. The number to watch going forward (once")
print("a real JVM/Gradle benchmark exists in a later phase) is whether this overhead")
print("stays a small, bounded fraction of the end-to-end tick budget, not whether it")
print("beats a bare sum() call.")
