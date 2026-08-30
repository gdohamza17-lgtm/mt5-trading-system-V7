from liquidity_zone_engine import (
    LiquidityZoneEngine, WallClassifier, Side, ZoneStatus, WallType, LiquidityZone, WallAssessment
)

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


NS = 1_000_000_000  # 1 second in ns

# ============================================================
# 1. ACTIVE -> WEAKENING -> CANCELLED (gradual decline to zero)
# ============================================================
e = LiquidityZoneEngine(zone_width=1.0, history_window_size=5, near_zero_ratio=0.05,
                         weakening_ratio_over_window=0.2)
sym, price = "XAUUSD", 2400.5
now = 0
zones = e.on_depth_update(sym, [(Side.BID, price, 10.0)], best_bid=2402.0, best_ask=2402.5, now_ns=now)
z = find(zones, Side.BID, price)
check("1a. new zone starts ACTIVE", z.status == ZoneStatus.ACTIVE)

# gradual decline over several updates (not a single sharp >=40% drop, but cumulative >=20% over window)
volumes = [9.0, 8.0, 7.0, 6.5]
last_status = None
for v in volumes:
    now += NS
    zones = e.on_depth_update(sym, [(Side.BID, price, v)], best_bid=2401.0, best_ask=2401.5, now_ns=now)
    z = find(zones, Side.BID, price)
    last_status = z.status
check("1b. gradual decline -> WEAKENING", last_status == ZoneStatus.WEAKENING)

# continue decline down to near-zero (<=5% of peak=10.0 -> <=0.5)
now += NS
zones = e.on_depth_update(sym, [(Side.BID, price, 0.2)], best_bid=2402.0, best_ask=2402.5, now_ns=now)
z = find(zones, Side.BID, price)
check("1c. WEAKENING -> CANCELLED (near-zero, price never reached)", z.status == ZoneStatus.CANCELLED)
check("1c. cancellation happened while zone still ahead of price (not reached)", z.distance_to_market > 0)

# ============================================================
# 2. ACTIVE -> REPLENISHING -> ACTIVE
# ============================================================
e2 = LiquidityZoneEngine(zone_width=1.0, sharp_drop_ratio_single_update=0.4)
now = 0
zones = e2.on_depth_update(sym, [(Side.BID, price, 10.0)], best_bid=2401.0, best_ask=2401.5, now_ns=now)
now += NS
zones = e2.on_depth_update(sym, [(Side.BID, price, 6.0)], best_bid=2401.0, best_ask=2401.5, now_ns=now)  # decrease (40% drop, still not near-zero)
z = find(zones, Side.BID, price)
check("2a. sharp-ish single-update drop (not near-zero) -> ABSORBING", z.status == ZoneStatus.ABSORBING)

now += NS
zones = e2.on_depth_update(sym, [(Side.BID, price, 8.0)], best_bid=2401.0, best_ask=2401.5, now_ns=now)  # increase after decrease
z = find(zones, Side.BID, price)
check("2b. ACTIVE/ABSORBING -> REPLENISHING (increase after decrease)", z.status == ZoneStatus.REPLENISHING)
check("2b. replenishmentScore > 0", z.replenishment_score > 0)

now += NS
zones = e2.on_depth_update(sym, [(Side.BID, price, 8.0)], best_bid=2401.0, best_ask=2401.5, now_ns=now)  # stable, no more decrease/increase pattern
z = find(zones, Side.BID, price)
check("2c. REPLENISHING -> ACTIVE (stabilizes)", z.status == ZoneStatus.ACTIVE)

# ============================================================
# 3. ACTIVE -> SWEPT  (sharp drop AND price crosses same update)
# ============================================================
e3 = LiquidityZoneEngine(zone_width=1.0, sharp_drop_ratio_single_update=0.4)
now = 0
zones = e3.on_depth_update(sym, [(Side.BID, price, 10.0)], best_bid=2401.0, best_ask=2401.5, now_ns=now)
now += NS
# price crosses below the zone's lower bound (2400.0) AND volume collapses this same update
zones = e3.on_depth_update(sym, [(Side.BID, price, 0.5)], best_bid=2399.8, best_ask=2400.3, now_ns=now)
z = find(zones, Side.BID, price)
check("3. ACTIVE -> SWEPT (crossed + sharp volume collapse)", z is not None and z.status == ZoneStatus.SWEPT)
check("3. priceResponse == PRICE_MOVED_THROUGH on sweep", z.price_response.name == "PRICE_MOVED_THROUGH")

# ============================================================
# 4. ACTIVE -> INVALIDATED (crossed, but NOT a sharp-drop signature)
# ============================================================
e4 = LiquidityZoneEngine(zone_width=1.0, sharp_drop_ratio_single_update=0.4)
now = 0
zones = e4.on_depth_update(sym, [(Side.BID, price, 10.0)], best_bid=2401.0, best_ask=2401.5, now_ns=now)
now += NS
# price crosses below the zone, but volume BARELY changed (no sharp-drop signature this update)
zones = e4.on_depth_update(sym, [(Side.BID, price, 9.8)], best_bid=2399.8, best_ask=2400.3, now_ns=now)
z = find(zones, Side.BID, price)
check("4. ACTIVE -> INVALIDATED (crossed, no sharp-drop signature)", z is not None and z.status == ZoneStatus.INVALIDATED)

# ============================================================
# Timing tests
# ============================================================

# wall lifetime: TEMPORARY before threshold, PERSISTENT after
e5 = LiquidityZoneEngine(zone_width=1.0)
wc = WallClassifier(wall_min_peak_volume=5.0, persistent_age_threshold_ns=10 * NS)
now = 0
zones = e5.on_depth_update(sym, [(Side.BID, price, 10.0)], best_bid=2401.0, best_ask=2401.5, now_ns=now)
z = find(zones, Side.BID, price)
w = wc.classify(z)
check("timing: young wall -> TEMPORARY", w is not None and w.type == WallType.TEMPORARY)

now += 20 * NS  # jump past the persistent-age threshold, volume unchanged (still ACTIVE)
zones = e5.on_depth_update(sym, [(Side.BID, price, 10.0)], best_bid=2401.0, best_ask=2401.5, now_ns=now)
z = find(zones, Side.BID, price)
w = wc.classify(z)
check("timing: same wall, now old enough -> PERSISTENT", w is not None and w.type == WallType.PERSISTENT)

# distance to market: sign and rough magnitude, both sides
e6 = LiquidityZoneEngine(zone_width=1.0)
now = 0
zones = e6.on_depth_update(sym, [(Side.BID, 2400.5, 5.0), (Side.ASK, 2402.5, 5.0)],
                            best_bid=2401.2, best_ask=2401.8, now_ns=now)  # BID zone[2400,2401) is below bestBid; ASK zone[2402,2403) is above bestAsk
zbid = find(zones, Side.BID, 2400.5)
zask = find(zones, Side.ASK, 2402.5)
check("distance: BID zone below price -> distanceToMarket > 0", zbid.distance_to_market > 0)
check("distance: ASK zone above price -> distanceToMarket > 0", zask.distance_to_market > 0)

# persistence across multiple unchanged updates: persistenceNs stays 0-ish (recomputed vs lastChangedAtNs) each time volume doesn't change
e7 = LiquidityZoneEngine(zone_width=1.0)
now = 0
e7.on_depth_update(sym, [(Side.BID, price, 5.0)], best_bid=2401.0, best_ask=2401.5, now_ns=now)
now += 5 * NS
zones = e7.on_depth_update(sym, [(Side.BID, price, 5.0)], best_bid=2401.0, best_ask=2401.5, now_ns=now)  # unchanged
z = find(zones, Side.BID, price)
check("persistence: unchanged volume -> persistenceNs grows with time since last change", z.persistence_ns == 5 * NS)

print()
print(f"TOTAL: {passed} passed, {failed} failed")
if failed > 0:
    exit(1)
