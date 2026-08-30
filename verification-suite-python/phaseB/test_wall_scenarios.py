from liquidity_zone_engine import LiquidityZoneEngine, WallClassifier, Side, ZoneStatus, WallType, LiquidityZone, WallAssessment
import dataclasses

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
    matches = [z for z in zones if z.side == side and z.lower_price <= price < z.upper_price]
    return matches[0] if matches else None


NS = 1_000_000_000
sym, price = "XAUUSD", 2400.5
wc = WallClassifier(wall_min_peak_volume=5.0, persistent_age_threshold_ns=10 * NS)

# ============================================================
# Scenario A: big + old + persistent -> PERSISTENT, high reliability
# ============================================================
e = LiquidityZoneEngine(zone_width=1.0)
now = 0
e.on_depth_update(sym, [(Side.BID, price, 20.0)], best_bid=2402.0, best_ask=2402.5, now_ns=now)
now += 20 * NS  # past persistent-age threshold, still full volume
zones = e.on_depth_update(sym, [(Side.BID, price, 20.0)], best_bid=2402.0, best_ask=2402.5, now_ns=now)
z = find(zones, Side.BID, price)
w = wc.classify(z)
check("Scenario A: PERSISTENT type", w.type == WallType.PERSISTENT)
check("Scenario A: high reliability (>0.6)", w.reliability_score > 0.6)
check("Scenario A: not cancellation-like", not w.cancellation_like_behavior)

# ============================================================
# Scenario B: big + short age + disappears before price arrives -> DISAPPEARING, low reliability
# ============================================================
e = LiquidityZoneEngine(zone_width=1.0, near_zero_ratio=0.05)
now = 0
e.on_depth_update(sym, [(Side.BID, price, 20.0)], best_bid=2402.0, best_ask=2402.5, now_ns=now)
now += 1 * NS  # short age
zones = e.on_depth_update(sym, [(Side.BID, price, 0.0)], best_bid=2402.0, best_ask=2402.5, now_ns=now)  # vanished, price never reached (still 2402 > 2401 zone upper)
z = find(zones, Side.BID, price)
check("Scenario B: status CANCELLED", z.status == ZoneStatus.CANCELLED)
w = wc.classify(z)
check("Scenario B: DISAPPEARING type", w.type == WallType.DISAPPEARING)
check("Scenario B: LOW reliability despite big size", w.reliability_score < 0.2)
check("Scenario B: cancellation_like_behavior == True", w.cancellation_like_behavior)
check("Scenario B: high unreliabilityHint", w.unreliability_hint > 0.5)

# ============================================================
# Scenario C: consumed then refilled multiple times -> REPLENISHING, meaningfully higher reliability than a one-shot wall of the same size
# ============================================================
e = LiquidityZoneEngine(zone_width=1.0, sharp_drop_ratio_single_update=0.9)  # avoid ABSORBING masking the pattern
now = 0
e.on_depth_update(sym, [(Side.BID, price, 20.0)], best_bid=2402.0, best_ask=2402.5, now_ns=now)
# three consume/refill cycles
for _ in range(3):
    now += NS
    e.on_depth_update(sym, [(Side.BID, price, 5.0)], best_bid=2402.0, best_ask=2402.5, now_ns=now)   # consumed
    now += NS
    zones = e.on_depth_update(sym, [(Side.BID, price, 20.0)], best_bid=2402.0, best_ask=2402.5, now_ns=now)  # refilled
z = find(zones, Side.BID, price)
check("Scenario C: status REPLENISHING on last refill", z.status == ZoneStatus.REPLENISHING)
w = wc.classify(z)
check("Scenario C: REPLENISHING wall type", w.type == WallType.REPLENISHING)
check("Scenario C: replenishmentScore reflects repeated refills (>=0.5 after 3 cycles, cap=5)", z.replenishment_score >= 0.5)

# Compare Scenario C's reliability to a same-size wall with only 0 replenishments (Scenario A young-equivalent) —
# the point of the whole Phase B request: SAME size, but proven-refilled behavior should score at least as well
# as, and typically better than, an unproven wall of identical size/age that has never been tested by a decrease.
e_control = LiquidityZoneEngine(zone_width=1.0)
now2 = 0
e_control.on_depth_update(sym, [(Side.BID, price, 20.0)], best_bid=2402.0, best_ask=2402.5, now_ns=now2)
now2 = now  # same elapsed age as scenario C's final state, for a fair comparison
zones_control = e_control.on_depth_update(sym, [(Side.BID, price, 20.0)], best_bid=2402.0, best_ask=2402.5, now_ns=now2)
z_control = find(zones_control, Side.BID, price)
w_control = wc.classify(z_control)
check("Scenario C: proven-refilled wall reliability >= unproven-but-same-size/age wall",
      w.reliability_score >= w_control.reliability_score)

# ============================================================
# Scenario D: fully consumed AND price moves through quickly -> SWEPT, NOT cancellation-like
# ============================================================
e = LiquidityZoneEngine(zone_width=1.0, sharp_drop_ratio_single_update=0.4)
now = 0
e.on_depth_update(sym, [(Side.BID, price, 20.0)], best_bid=2402.0, best_ask=2402.5, now_ns=now)
now += NS
zones = e.on_depth_update(sym, [(Side.BID, price, 0.5)], best_bid=2399.8, best_ask=2400.3, now_ns=now)  # price crosses through, volume collapses
z = find(zones, Side.BID, price)
check("Scenario D: status SWEPT", z.status == ZoneStatus.SWEPT)
w = wc.classify(z)
check("Scenario D: DISAPPEARING type (same enum as B, distinguished by the flag below)", w.type == WallType.DISAPPEARING)
check("Scenario D: cancellation_like_behavior == False (real consumption, not cancellation)", not w.cancellation_like_behavior)
check("Scenario D: LOW unreliabilityHint (unlike Scenario B's high hint)", w.unreliability_hint < 0.2)

# ============================================================
# Scenario E: consumed but price does NOT move proportionally -> ABSORBING
# ============================================================
e = LiquidityZoneEngine(zone_width=1.0, sharp_drop_ratio_single_update=0.4)
now = 0
e.on_depth_update(sym, [(Side.BID, price, 20.0)], best_bid=2402.0, best_ask=2402.5, now_ns=now)
now += NS
zones = e.on_depth_update(sym, [(Side.BID, price, 10.0)], best_bid=2402.0, best_ask=2402.5, now_ns=now)  # 50% consumed, price UNCHANGED (still ahead)
z = find(zones, Side.BID, price)
check("Scenario E: status ABSORBING", z.status == ZoneStatus.ABSORBING)
w = wc.classify(z)
check("Scenario E: wall type is PERSISTENT/TEMPORARY (absorbing counted as a strength signal, not weakness)",
      w.type in (WallType.PERSISTENT, WallType.TEMPORARY))

# ============================================================
# Structural check: no BUY/SELL/decision-shaped field anywhere in the
# Engine 2 zone/wall data model. This is a lightweight API-surface
# assertion, not a runtime behavior test — it just proves the schema
# itself never grew a decision field during implementation.
# ============================================================
zone_fields = {f.name for f in dataclasses.fields(LiquidityZone)}
wall_fields = {f.name for f in dataclasses.fields(WallAssessment)}
forbidden_terms = {"buy", "sell", "shouldenter", "entrysignal", "action", "decision", "trade"}
zone_violation = any(any(term in f.lower() for term in forbidden_terms) for f in zone_fields)
wall_violation = any(any(term in f.lower() for term in forbidden_terms) for f in wall_fields)
check("no strategy-decision field on LiquidityZone", not zone_violation)
check("no strategy-decision field on WallAssessment", not wall_violation)

print()
print(f"TOTAL: {passed} passed, {failed} failed")
if failed > 0:
    exit(1)
