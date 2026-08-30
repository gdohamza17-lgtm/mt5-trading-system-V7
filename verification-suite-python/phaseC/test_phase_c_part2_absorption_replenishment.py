import os
import sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseB"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseC"))
from liquidity_zone_engine import LiquidityZoneEngine, Side, ZoneStatus
from absorption_detector import AbsorptionDetector
from replenishment_tracker import ReplenishmentTracker, ReplenishmentPriceResponse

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


sym = "XAUUSD"
price = 2400.5

# ============================================================
# ABSORPTION SCENARIOS 6-9
# ============================================================

# 6. high consumption + strong displacement = NOT absorption (must return None)
ze = LiquidityZoneEngine(zone_width=1.0)
ad = AbsorptionDetector(min_volume_for_consideration=2.0, min_duration_ns=1 * NS,
                         strong_displacement_per_volume_threshold=0.5, weak_displacement_per_volume_threshold=0.1)
now = 0
zones = ze.on_depth_update(sym, [(Side.BID, price, 20.0)], best_bid=2402.0, best_ask=2402.5, now_ns=now)
z = find(zones, Side.BID, price)
ad.on_zone_update(z, now)
now += 2 * NS
# volume drops a lot (20->10, change=10) AND price moves a LOT in that time (2402.0 -> 2396.0, disp=6.0) -> displacementPerVolume = 6.0/10 = 0.6 >= strong(0.5)
zones = ze.on_depth_update(sym, [(Side.BID, price, 10.0)], best_bid=2396.0, best_ask=2396.5, now_ns=now)
z = find(zones, Side.BID, price)
ev = ad.on_zone_update(z, now)
check("6. high consumption + strong displacement = NOT absorption (event is None)", ev is None)

# 7. high consumption + weak displacement = absorption candidate
ze = LiquidityZoneEngine(zone_width=1.0)
ad = AbsorptionDetector(min_volume_for_consideration=2.0, min_duration_ns=1 * NS,
                         strong_displacement_per_volume_threshold=0.5, weak_displacement_per_volume_threshold=0.1)
now = 0
zones = ze.on_depth_update(sym, [(Side.BID, price, 20.0)], best_bid=2402.0, best_ask=2402.5, now_ns=now)
z = find(zones, Side.BID, price)
ad.on_zone_update(z, now)
now += 2 * NS
# volume drops 20->10 (change=10), price barely moves: 2402.0 -> 2401.95 (disp=0.05) -> displacementPerVolume=0.005 <= weak(0.1)
zones = ze.on_depth_update(sym, [(Side.BID, price, 10.0)], best_bid=2401.95, best_ask=2402.45, now_ns=now)
z = find(zones, Side.BID, price)
ev = ad.on_zone_update(z, now)
check("7. high consumption + weak displacement = absorption candidate (event present)", ev is not None)
if ev:
    check("7. confidence is meaningfully positive", ev.confidence > 0.3)
    check("7. displacementPerVolume is small", ev.displacement_per_volume < 0.1)

# 8. repeated weak displacement = stronger absorption than a single instance
ze = LiquidityZoneEngine(zone_width=1.0)
# weak threshold set close to the actual per-round displacementPerVolume (~0.005) so
# base confidence starts LOW (leaving room to observe the repeat boost's effect) --
# with weak=0.1 (a coarser placeholder used elsewhere), base confidence saturates near
# 1.0 immediately and there is nothing left for repetition to add, which is a test-data
# choice issue, not a flaw in the repeat-boost mechanism itself.
ad = AbsorptionDetector(min_volume_for_consideration=1.0, min_duration_ns=1 * NS,
                         strong_displacement_per_volume_threshold=0.5, weak_displacement_per_volume_threshold=0.006)
now = 0
zones = ze.on_depth_update(sym, [(Side.BID, price, 30.0)], best_bid=2402.0, best_ask=2402.5, now_ns=now)
z = find(zones, Side.BID, price)
ad.on_zone_update(z, now)
first_confidence = None
last_confidence = None
vol = 30.0
best = 2402.0
for i in range(4):
    now += 2 * NS
    vol -= 4.0
    best -= 0.02  # tiny consistent displacement each round -> stays weak each time
    zones = ze.on_depth_update(sym, [(Side.BID, price, vol)], best_bid=best, best_ask=best + 0.5, now_ns=now)
    z = find(zones, Side.BID, price)
    ev = ad.on_zone_update(z, now)
    if ev:
        if first_confidence is None:
            first_confidence = ev.confidence
        last_confidence = ev.confidence
check("8. repeated weak-displacement absorption -> confidence increases with repetition",
      first_confidence is not None and last_confidence is not None and last_confidence > first_confidence)

# 9. short-lived noise = NOT absorption (tiny volume change / too short duration)
ze = LiquidityZoneEngine(zone_width=1.0)
ad = AbsorptionDetector(min_volume_for_consideration=2.0, min_duration_ns=1 * NS,
                         strong_displacement_per_volume_threshold=0.5, weak_displacement_per_volume_threshold=0.1)
now = 0
zones = ze.on_depth_update(sym, [(Side.BID, price, 10.0)], best_bid=2402.0, best_ask=2402.5, now_ns=now)
z = find(zones, Side.BID, price)
ad.on_zone_update(z, now)
now += NS // 100  # 10ms -- far too brief
zones = ze.on_depth_update(sym, [(Side.BID, price, 9.9)], best_bid=2402.0, best_ask=2402.5, now_ns=now)  # tiny volume change too
z = find(zones, Side.BID, price)
ev = ad.on_zone_update(z, now)
check("9a. tiny volume + tiny duration = NOT absorption", ev is None)

ze2 = LiquidityZoneEngine(zone_width=1.0)
ad2 = AbsorptionDetector(min_volume_for_consideration=2.0, min_duration_ns=1 * NS,
                          strong_displacement_per_volume_threshold=0.5, weak_displacement_per_volume_threshold=0.1)
now = 0
zones = ze2.on_depth_update(sym, [(Side.BID, price, 10.0)], best_bid=2402.0, best_ask=2402.5, now_ns=now)
z = find(zones, Side.BID, price)
ad2.on_zone_update(z, now)
now += 5 * NS  # duration is fine now, but the volume change itself is tiny
zones = ze2.on_depth_update(sym, [(Side.BID, price, 9.8)], best_bid=2402.0, best_ask=2402.5, now_ns=now)
z = find(zones, Side.BID, price)
ev = ad2.on_zone_update(z, now)
check("9b. tiny volume change (below minVolumeForConsideration) = NOT absorption even with enough time", ev is None)

print()
print(f"[absorption scenarios 6-9] subtotal so far: {passed} passed, {failed} failed")

# ============================================================
# REPLENISHMENT SCENARIOS 10-14
# ============================================================

# 10. single refill -> NOT persistent
ze = LiquidityZoneEngine(zone_width=1.0, sharp_drop_ratio_single_update=0.9)
rt = ReplenishmentTracker(persistent_refill_threshold=3, price_response_window_ns=3 * NS)
now = 0
zones = ze.on_depth_update(sym, [(Side.BID, price, 10.0)], 2402.0, 2402.5, now)
now += NS
zones = ze.on_depth_update(sym, [(Side.BID, price, 3.0)], 2402.0, 2402.5, now)  # consume
now += NS
zones = ze.on_depth_update(sym, [(Side.BID, price, 8.0)], 2402.0, 2402.5, now)  # refill (increase after decrease)
z = find(zones, Side.BID, price)
check("10. status is REPLENISHING on the refill update", z.status == ZoneStatus.REPLENISHING)
profile = rt.on_zone_update(z, justReplenished := (z.status == ZoneStatus.REPLENISHING), now)
check("10. refillCount == 1", profile.refill_count == 1)
check("10. single refill is NOT persistent", not profile.is_persistent)

# 11. repeated refill -> IS persistent
ze = LiquidityZoneEngine(zone_width=1.0, sharp_drop_ratio_single_update=0.9)
rt = ReplenishmentTracker(persistent_refill_threshold=3, price_response_window_ns=3 * NS)
now = 0
zones = ze.on_depth_update(sym, [(Side.BID, price, 10.0)], 2402.0, 2402.5, now)
z = find(zones, Side.BID, price)
rt.on_zone_update(z, False, now)
vol = 10.0
profile = None
for i in range(3):
    now += NS
    vol -= 3.0
    zones = ze.on_depth_update(sym, [(Side.BID, price, vol)], 2402.0, 2402.5, now)
    z = find(zones, Side.BID, price)
    rt.on_zone_update(z, z.status == ZoneStatus.REPLENISHING, now)
    now += NS
    vol += 5.0
    zones = ze.on_depth_update(sym, [(Side.BID, price, vol)], 2402.0, 2402.5, now)
    z = find(zones, Side.BID, price)
    profile = rt.on_zone_update(z, z.status == ZoneStatus.REPLENISHING, now)
check("11. repeated refill (3x) -> refillCount == 3", profile.refill_count == 3)
check("11. repeated refill -> IS persistent", profile.is_persistent)
check("11. avgIntervalBetweenRefillsNs is populated", profile.avg_interval_between_refills_ns is not None)

# 12. refill after depletion (zone went CANCELLED near-zero, then came back) -- still counted as a refill event
ze = LiquidityZoneEngine(zone_width=1.0, near_zero_ratio=0.05)
rt = ReplenishmentTracker(persistent_refill_threshold=3)
now = 0
zones = ze.on_depth_update(sym, [(Side.BID, price, 10.0)], 2402.0, 2402.5, now)
z = find(zones, Side.BID, price)
rt.on_zone_update(z, False, now)
now += NS
zones = ze.on_depth_update(sym, [(Side.BID, price, 0.0)], 2402.0, 2402.5, now)  # CANCELLED (near-zero, price never reached)
z = find(zones, Side.BID, price)
check("12. zone went CANCELLED", z.status == ZoneStatus.CANCELLED)
rt.on_zone_update(z, False, now)
now += NS
zones = ze.on_depth_update(sym, [(Side.BID, price, 9.0)], 2402.0, 2402.5, now)  # refills from near-zero
z = find(zones, Side.BID, price)
check("12. zone status REPLENISHING after refill from CANCELLED", z.status == ZoneStatus.REPLENISHING)
profile = rt.on_zone_update(z, z.status == ZoneStatus.REPLENISHING, now)
check("12. refill after depletion is counted (refillCount >= 1)", profile.refill_count >= 1)

# 13. refill + rejection: after refilling, price moves away and the zone is never consumed/crossed again within the window
ze = LiquidityZoneEngine(zone_width=1.0, sharp_drop_ratio_single_update=0.9)
rt = ReplenishmentTracker(persistent_refill_threshold=3, price_response_window_ns=2 * NS)
now = 0
zones = ze.on_depth_update(sym, [(Side.BID, price, 10.0)], 2402.0, 2402.5, now)
now += NS
ze.on_depth_update(sym, [(Side.BID, price, 3.0)], 2402.0, 2402.5, now)
now += NS
zones = ze.on_depth_update(sym, [(Side.BID, price, 9.0)], 2403.0, 2403.5, now)  # refill, price also moves AWAY (up)
z = find(zones, Side.BID, price)
profile = rt.on_zone_update(z, z.status == ZoneStatus.REPLENISHING, now)
check("13a. right after refill, response is PENDING", profile.last_price_response == ReplenishmentPriceResponse.PENDING)
# hold steady (zone untouched, ACTIVE) through the full response window
for _ in range(3):
    now += NS
    zones = ze.on_depth_update(sym, [(Side.BID, price, 9.0)], 2403.0, 2403.5, now)
    z = find(zones, Side.BID, price)
    profile = rt.on_zone_update(z, z.status == ZoneStatus.REPLENISHING, now)
check("13b. refill + held/price-moved-away -> REJECTION", profile.last_price_response == ReplenishmentPriceResponse.REJECTION)

# 14. refill + continuation: refill happens, but the zone gets swept/crossed shortly after anyway
ze = LiquidityZoneEngine(zone_width=1.0, sharp_drop_ratio_single_update=0.9)
rt = ReplenishmentTracker(persistent_refill_threshold=3, price_response_window_ns=3 * NS)
now = 0
zones = ze.on_depth_update(sym, [(Side.BID, price, 10.0)], 2402.0, 2402.5, now)
now += NS
ze.on_depth_update(sym, [(Side.BID, price, 3.0)], 2402.0, 2402.5, now)
now += NS
zones = ze.on_depth_update(sym, [(Side.BID, price, 9.0)], 2402.0, 2402.5, now)  # refill
z = find(zones, Side.BID, price)
rt.on_zone_update(z, z.status == ZoneStatus.REPLENISHING, now)
now += NS
zones = ze.on_depth_update(sym, [(Side.BID, price, 0.3)], best_bid=2399.8, best_ask=2400.3, now_ns=now)  # crossed + collapsed shortly after
z = find(zones, Side.BID, price)
check("14a. zone status SWEPT shortly after refill", z.status == ZoneStatus.SWEPT)
profile = rt.on_zone_update(z, False, now)
check("14b. refill + crossed shortly after -> CONTINUATION", profile.last_price_response == ReplenishmentPriceResponse.CONTINUATION)

print()
print(f"TOTAL so far (scenarios 6-14): {passed} passed, {failed} failed")
