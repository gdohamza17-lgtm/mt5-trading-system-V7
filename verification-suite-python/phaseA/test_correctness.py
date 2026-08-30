from price_level_tracker import PriceLevelTracker, Side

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


# 1. new level -> zero previous, zero age
t = PriceLevelTracker()
out = t.on_depth_update("XAUUSD", [(2400.0, 1.5)], [], 1000)
check("new level: size==1", len(out) == 1)
s = out[0]
check("new level: currentVolume", s.current_volume == 1.5)
check("new level: previousVolume==0", s.previous_volume == 0.0)
check("new level: volumeAdded==1.5", s.volume_added == 1.5)
check("new level: ageNs==0", s.age_ns == 0)
check("new level: not reappeared", not s.is_reappeared)
check("new level: not justRemoved", not s.just_removed)

# 2. unchanged level not re-emitted
t = PriceLevelTracker()
t.on_depth_update("XAUUSD", [(2400.0, 1.5)], [], 1000)
out = t.on_depth_update("XAUUSD", [(2400.0, 1.5)], [], 2000)
check("unchanged level: not re-emitted", len(out) == 0)

# 3. increase reports correct added/previous/age
t = PriceLevelTracker()
t.on_depth_update("XAUUSD", [(2400.0, 1.0)], [], 1000)
out = t.on_depth_update("XAUUSD", [(2400.0, 2.5)], [], 1_500_001_000)
s = out[0]
check("increase: currentVolume==2.5", s.current_volume == 2.5)
check("increase: previousVolume==1.0", s.previous_volume == 1.0)
check("increase: volumeAdded==1.5", abs(s.volume_added - 1.5) < 1e-9)
check("increase: volumeRemoved==0", s.volume_removed == 0.0)
check("increase: ageNs==1_500_000_000", s.age_ns == 1_500_000_000)

# 4. decrease then increase counts exactly one replenishment (twice)
t = PriceLevelTracker()
t.on_depth_update("XAUUSD", [(2400.0, 3.0)], [], 0)
t.on_depth_update("XAUUSD", [(2400.0, 1.0)], [], 100)
out = t.on_depth_update("XAUUSD", [(2400.0, 2.0)], [], 200)
check("replenishment #1 == 1", out[0].replenishment_count == 1)
t.on_depth_update("XAUUSD", [(2400.0, 0.5)], [], 300)
out2 = t.on_depth_update("XAUUSD", [(2400.0, 1.5)], [], 400)
check("replenishment #2 == 2", out2[0].replenishment_count == 2)

# 5. full removal -> one zero-volume snapshot, state cleared
t = PriceLevelTracker()
t.on_depth_update("XAUUSD", [(2400.0, 1.0)], [], 0)
out = t.on_depth_update("XAUUSD", [], [], 100)
check("removal: size==1", len(out) == 1)
s = out[0]
check("removal: currentVolume==0", s.current_volume == 0.0)
check("removal: previousVolume==1.0", s.previous_volume == 1.0)
check("removal: volumeRemoved==1.0", s.volume_removed == 1.0)
check("removal: justRemoved==true", s.just_removed)
check("removal: no stale state", t.age_and_persistence_ns("XAUUSD", Side.BID, 2400.0, 200) is None)
check("removal: liveLevelCount==0", t.live_level_count("XAUUSD") == 0)

# 6. re-add within horizon -> reappeared==true, age resets
t = PriceLevelTracker(tombstone_horizon_ns=1_000_000_000)
t.on_depth_update("XAUUSD", [(2400.0, 1.0)], [], 0)
t.on_depth_update("XAUUSD", [], [], 100)
out = t.on_depth_update("XAUUSD", [(2400.0, 0.8)], [], 200)
s = out[0]
check("re-add within horizon: isReappeared", s.is_reappeared)
check("re-add within horizon: ageNs==0", s.age_ns == 0)
check("re-add within horizon: previousVolume==0", s.previous_volume == 0.0)

# 7. re-add after horizon expires -> NOT reappeared
t = PriceLevelTracker(tombstone_horizon_ns=100)
t.on_depth_update("XAUUSD", [(2400.0, 1.0)], [], 0)
t.on_depth_update("XAUUSD", [], [], 50)
out = t.on_depth_update("XAUUSD", [(2400.0, 1.0)], [], 10_000)
check("re-add after horizon: not reappeared", not out[0].is_reappeared)

# 8. multiple quoteIds at same price aggregate
t = PriceLevelTracker()
out = t.on_depth_update("XAUUSD", [(2400.0, 1.0), (2400.0, 0.5)], [], 0)
check("aggregation: size==1", len(out) == 1)
check("aggregation: volume==1.5", out[0].current_volume == 1.5)

# 9. bid/ask independence at same numeric price
t = PriceLevelTracker()
out = t.on_depth_update("XAUUSD", [(2400.0, 1.0)], [(2400.0, 2.0)], 0)
check("bid/ask independence: size==2", len(out) == 2)

# 10. symbol isolation
t = PriceLevelTracker()
t.on_depth_update("XAUUSD", [(2400.0, 1.0)], [], 0)
t.on_depth_update("EURUSD", [(1.08, 1.0)], [], 0)
check("symbol isolation: XAUUSD==1", t.live_level_count("XAUUSD") == 1)
check("symbol isolation: EURUSD==1", t.live_level_count("EURUSD") == 1)

print()
print(f"TOTAL: {passed} passed, {failed} failed")
if failed > 0:
    exit(1)
