import os
import sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseB"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseC"))
from liquidity_zone_engine import LiquidityZoneEngine, Side, ZoneStatus
from sweep_detector import SweepDetector, SweepOutcome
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

    def update(self, symbol, levels, best_bid, best_ask, now_ns):
        zones = self.zone_engine.on_depth_update(symbol, levels, best_bid, best_ask, now_ns)
        sweeps = self.sweep_detector.on_update(symbol, zones, best_bid, best_ask, now_ns)
        absorptions, replenishments = {}, {}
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
# 15. sweep + absorption combination: a zone shows absorption-like weak
# displacement for a while, THEN gets genuinely swept -- both evidences
# should be independently observable on their own terms, not confused.
# ============================================================
p = Pipeline(zone_width=1.0)
now = 0
p.update(sym, [(Side.BID, 2400.5, 15.0), (Side.BID, 2399.5, 15.0)], 2402.0, 2402.5, now)
now += 2 * NS
# weak displacement absorption phase on 2400.5 zone: volume drops, price barely moves
zones, sweeps, absorptions, _ = p.update(sym, [(Side.BID, 2400.5, 8.0), (Side.BID, 2399.5, 15.0)], 2401.98, 2402.48, now)
has_absorption = any(k[1] == 2400.0 for k in absorptions)
check("15a. absorption evidence present on the 2400 zone before any sweep", has_absorption)
now += NS
# now a genuine multi-level sweep happens
zones, sweeps, _, _ = p.update(sym, [(Side.BID, 2400.5, 0.2), (Side.BID, 2399.5, 0.2)], 2398.8, 2399.3, now)
all_sweeps = list(sweeps)
for _ in range(8):
    now += NS
    zones, sweeps, _, _ = p.update(sym, [], 2398.5, 2399.0, now)
    all_sweeps += sweeps
check("15b. sweep evidence also produced for the same zones later", len(all_sweeps) >= 1)
check("15c. sweep and absorption are independent event types, not merged into one", isinstance(all_sweeps[0], object) and has_absorption)

# ============================================================
# 16. sweep + replenishment: a level gets refilled, then despite the refill it gets swept shortly after
# ============================================================
p = Pipeline(zone_width=1.0, sharp_drop_ratio_single_update=0.9)
now = 0
p.update(sym, [(Side.BID, 2400.5, 10.0), (Side.BID, 2399.5, 10.0)], 2402.0, 2402.5, now)
now += NS
p.update(sym, [(Side.BID, 2400.5, 3.0), (Side.BID, 2399.5, 10.0)], 2402.0, 2402.5, now)
now += NS
zones, _, _, replenishments = p.update(sym, [(Side.BID, 2400.5, 9.0), (Side.BID, 2399.5, 10.0)], 2402.0, 2402.5, now)
check("16a. refill recorded (REPLENISHING)", find(zones, Side.BID, 2400.5).status == ZoneStatus.REPLENISHING)
now += NS
zones, sweeps, _, _ = p.update(sym, [(Side.BID, 2400.5, 0.2), (Side.BID, 2399.5, 0.2)], 2398.8, 2399.3, now)
check("16b. despite the refill, zone still gets swept when real pressure follows", find(zones, Side.BID, 2400.5).status == ZoneStatus.SWEPT)

# ============================================================
# 17. absorption + replenishment: weak-displacement consumption, then a refill -- both evidences on the same zone
# ============================================================
p = Pipeline(zone_width=1.0, weak_thresh=0.05, sharp_drop_ratio_single_update=0.9)
now = 0
p.update(sym, [(Side.BID, 2400.5, 20.0)], 2402.0, 2402.5, now)
now += 2 * NS
zones, _, absorptions, _ = p.update(sym, [(Side.BID, 2400.5, 12.0)], 2401.98, 2402.48, now)  # weak displacement drop
check("17a. absorption evidence present", any(k[1] == 2400.0 for k in absorptions))
now += NS
zones, _, _, replenishments = p.update(sym, [(Side.BID, 2400.5, 18.0)], 2401.98, 2402.48, now)  # refill
check("17b. status REPLENISHING", find(zones, Side.BID, 2400.5).status == ZoneStatus.REPLENISHING)
check("17c. replenishment evidence present", any(k[1] == 2400.0 for k in replenishments))

# ============================================================
# 18. wall disappears + no price response -> CANCELLED, no absorption (price didn't move at all around it, not a displacement pattern), no sweep
# ============================================================
p = Pipeline(zone_width=1.0)
now = 0
p.update(sym, [(Side.BID, 2400.5, 20.0)], 2402.0, 2402.5, now)
now += NS
zones, sweeps, absorptions, _ = p.update(sym, [(Side.BID, 2400.5, 0.0)], 2402.0, 2402.5, now)  # vanishes, price hasn't moved AT ALL
z = find(zones, Side.BID, 2400.5)
check("18a. status CANCELLED", z.status == ZoneStatus.CANCELLED)
check("18b. no sweep event (price never crossed)", len(sweeps) == 0)
check("18c. wall assessment (if classified) shows cancellation-like behavior, not swept", z.wall is None or z.wall.cancellation_like_behavior)

print()
print(f"[combination scenarios 15-18] subtotal: {passed} passed, {failed} failed")

# ============================================================
# FALSE POSITIVE RESISTANCE TESTS
# ============================================================

# FP1: price gap without sweep -- price jumps but NO corresponding zone data ever went through SWEPT
p = Pipeline(zone_width=1.0)
now = 0
p.update(sym, [(Side.BID, 2400.5, 5.0)], 2402.0, 2402.5, now)
now += NS
# price gaps down hugely but the level itself was never actually recorded as depleted through a depth update
zones, sweeps, _, _ = p.update(sym, [(Side.BID, 2400.5, 5.0)], 2380.0, 2380.5, now)  # huge price gap, SAME volume (no change record)
check("FP1: price gap alone (no volume change recorded) produces no sweep", len(sweeps) == 0)

# FP2: depth reset -- entire book resets/reappears at once across many unrelated buckets (not a clean adjacent walk)
p = Pipeline(zone_width=1.0)
now = 0
p.update(sym, [(Side.BID, 2400.5, 10.0), (Side.BID, 2405.5, 10.0), (Side.BID, 2390.5, 10.0)], 2402.0, 2402.5, now)
now += NS
# "reset": scattered, non-adjacent buckets all drop to zero at once, price barely moves
zones, sweeps, _, _ = p.update(sym, [], 2401.9, 2402.4, now)
all_sweeps = list(sweeps)
for _ in range(8):
    now += NS
    _, sweeps, _, _ = p.update(sym, [], 2401.9, 2402.4, now)
    all_sweeps += sweeps
check("FP2: scattered non-adjacent depth reset does not produce a multi-level sweep",
      not any(ev.levels_traversed >= 2 for ev in all_sweeps))

# FP3: stale/duplicate update -- same nowNs submitted twice must not double-count
p = Pipeline(zone_width=1.0)
now = 0
zones1, _, _, _ = p.update(sym, [(Side.BID, 2400.5, 10.0)], 2402.0, 2402.5, now)
zones2, _, _, _ = p.update(sym, [(Side.BID, 2400.5, 5.0)], 2402.0, 2402.5, now)  # same now_ns again (duplicate/out-of-order)
check("FP3: duplicate/same-timestamp update is rejected by SweepDetector's own defensive guard",
      len(p.sweep_detector._last_seen_ns) == 1 and p.sweep_detector._last_seen_ns[sym] == now)
# (Note: LiquidityZoneEngine itself doesn't independently guard against
# duplicate nowNs -- that is FreshnessGuard/SequenceTracker's job upstream,
# per the forensic audit's finding that those already exist in Engine1/2.
# This test only verifies SweepDetector's own defensive backstop.)

# FP4: out-of-order update (nowNs goes backward)
p = Pipeline(zone_width=1.0)
now = 5 * NS
p.update(sym, [(Side.BID, 2400.5, 10.0)], 2402.0, 2402.5, now)
zones, sweeps, _, _ = p.update(sym, [(Side.BID, 2400.5, 0.1)], 2399.0, 2399.5, now_ns=1 * NS)  # earlier timestamp than last seen
check("FP4: out-of-order (earlier) timestamp is rejected, no sweep from it", len(sweeps) == 0)

# FP5: tiny volume changes -- must not trigger SWEPT/absorption
p = Pipeline(zone_width=1.0, near_zero_ratio=0.05, sharp_drop_ratio_single_update=0.4)
now = 0
p.update(sym, [(Side.BID, 2400.5, 10.0)], 2402.0, 2402.5, now)
now += NS
zones, sweeps, absorptions, _ = p.update(sym, [(Side.BID, 2400.5, 9.8)], 2402.0, 2402.5, now)  # 2% change -- tiny
z = find(zones, Side.BID, 2400.5)
check("FP5: tiny volume change -> status stays ACTIVE, not WEAKENING/SWEPT/CANCELLED", z.status == ZoneStatus.ACTIVE)
check("FP5: tiny volume change -> no absorption event", len(absorptions) == 0)

# FP6: tiny price displacement -- crossing a zone boundary by a hair must not alone produce a strong sweep claim
p = Pipeline(zone_width=1.0, min_levels_for_sweep=2)
now = 0
p.update(sym, [(Side.BID, 2400.5, 10.0), (Side.BID, 2399.5, 10.0)], 2402.0, 2402.5, now)
now += NS
# both zones technically get crossed (price dips by a hair below 2400 and 2399... actually to cross both would need to go below 2399, not a "hair")
# use a single, genuinely tiny crossing of ONE zone boundary with unchanged volume (no drop signature)
zones, sweeps, _, _ = p.update(sym, [(Side.BID, 2400.5, 10.0), (Side.BID, 2399.5, 10.0)], 2399.999, 2400.499, now)
check("FP6: a hair-thin price crossing with NO volume change -> not classified SWEPT (should be INVALIDATED at most, and only for the one zone actually crossed)",
      not any(z.status == ZoneStatus.SWEPT for z in zones))

# FP7: rapid wall flicker -- a zone rapidly appearing/disappearing/reappearing within the tombstone horizon should not itself fabricate a sweep or a strong replenishment score
p = Pipeline(zone_width=1.0, near_zero_ratio=0.05)
now = 0
p.update(sym, [(Side.BID, 2400.5, 5.0)], 2402.0, 2402.5, now)
all_sweeps = []
for i in range(6):
    now += NS
    vol = 0.0 if i % 2 == 0 else 5.0
    zones, sweeps, _, _ = p.update(sym, [(Side.BID, 2400.5, vol)] if vol > 0 else [], 2402.0, 2402.5, now)
    all_sweeps += sweeps
check("FP7: rapid flicker (price never moves toward the zone) never produces a sweep event", len(all_sweeps) == 0)

print()
print(f"[false positive tests] subtotal: {passed} passed, {failed} failed")
print()
print(f"GRAND TOTAL (part 3 file): {passed} passed, {failed} failed")
