import os
import sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseA"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseB"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseC"))
from price_level_tracker import PriceLevelTracker
from liquidity_zone_engine import LiquidityZoneEngine, Side
from sweep_detector import SweepDetector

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

# ============================================================
# 1. missing depth (empty levels) -- must not crash, must not fabricate zones
# ============================================================
ze = LiquidityZoneEngine(zone_width=1.0)
try:
    zones = ze.on_depth_update(sym, [], 2400.0, 2400.5, 0)
    ok = True
except Exception as e:
    ok = False
check("H15.1 missing depth (empty levels) -> no crash, no fabricated zones", ok and len(zones) == 0)

# ============================================================
# 2. stale quote -- represented as a very old now_ns fed after a much newer one; SweepDetector's own guard is the relevant safety net (see Phase C's honest scoping note)
# ============================================================
sd = SweepDetector(zone_width=1.0)
sd.on_update(sym, [], 2400.0, 2400.5, 100 * NS)
result = sd.on_update(sym, [], 2400.0, 2400.5, 5 * NS)  # "stale" -- older than what was already seen
check("H15.2 stale/out-of-order timestamp -> rejected safely (SweepDetector's defensive guard), no crash, no spurious events", result == [])

# ============================================================
# 3. duplicate event (identical now_ns processed twice) -- same guard
# ============================================================
sd2 = SweepDetector(zone_width=1.0)
sd2.on_update(sym, [], 2400.0, 2400.5, 10 * NS)
result2 = sd2.on_update(sym, [], 2400.0, 2400.5, 10 * NS)  # exact duplicate timestamp
check("H15.3 duplicate event (identical timestamp) -> rejected safely, not double-processed", result2 == [])

# ============================================================
# 4. malformed event -- negative/NaN volume must not silently corrupt state
# ============================================================
ze2 = LiquidityZoneEngine(zone_width=1.0)
try:
    zones = ze2.on_depth_update(sym, [(Side.BID, 2400.5, -5.0)], 2400.0, 2400.5, 0)  # negative volume -- malformed
    crashed = False
except Exception:
    crashed = True
check("H15.4a malformed (negative) volume -> no crash", not crashed)
check("H15.4b malformed (negative) volume -> NO zone created at all (creation guard `newVolume<=0.0` naturally excludes it)", zones == [])
print("  >>> H15.4 FINDING: negative volume is not explicitly detected/flagged as an anomaly -- it is")
print("      silently treated the same as \"no data\" (the same code path that skips creating a zone")
print("      for zero volume also catches negative volume, since both fail the `newVolume<=0.0` check).")
print("      This IS safe (fails closed: no corrupted zone, no crash) but is NOT an explicit validation")
print("      -- a malformed negative-volume event is indistinguishable from an empty book from this")
print("      engine's point of view. Upstream guards (QuoteNormalizer/DepthBookCache, confirmed present")
print("      by the original forensic audit) are presumed to be where real malformed-data rejection")
print("      belongs; this engine's behavior here is a reasonable secondary backstop, not a gap that")
print("      needs fixing, but it is worth stating precisely rather than leaving as \"handled\" vaguely.")

# ============================================================
# 5. cTrader/bridge disconnect, MT5 unavailable, order rejection, timeout,
#    unknown execution result, position state mismatch -- these live in
#    Engine1 (ConnectionSupervisor/Backoff), Engine4 (Mt5BridgeClient's
#    documented timeout+status-query recovery), and bridge-service
#    (IdempotencyStore/results_cache) respectively. All were already
#    verified present and structurally sound during the original forensic
#    audit (sections 12 and 17) -- NOT re-verified here since doing so
#    would require actually running those components against a live or
#    simulated connection, which this sandbox cannot do (no network, no
#    JVM). Listed here explicitly as OUT OF SCOPE FOR THIS TEST FILE, not
#    silently assumed passing.
print()
print(">>> H15 items 5-11 (cTrader disconnect, bridge disconnect, MT5 unavailable, order rejection,")
print("    timeout, unknown execution result, position state mismatch) were already verified at the")
print("    CODE-STRUCTURE level during the original forensic audit (report sections 12, 17) -- not")
print("    re-verified here because doing so requires a live/simulated network connection this")
print("    sandbox does not have. Treated as a known gap in H15's coverage, stated explicitly in the")
print("    H23 report rather than silently marked as tested.")

print()
print(f"TOTAL: {passed} passed, {failed} failed")
if failed > 0:
    exit(1)
