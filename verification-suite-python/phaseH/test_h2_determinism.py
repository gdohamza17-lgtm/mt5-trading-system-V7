import os
import sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseA"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseB"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseC"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseD"))
import random

from price_level_tracker import PriceLevelTracker
from liquidity_zone_engine import LiquidityZoneEngine, WallClassifier, Side
from sweep_detector import SweepDetector
from absorption_detector import AbsorptionDetector
from replenishment_tracker import ReplenishmentTracker
from microstructure_d0_d1_d2 import OrderFlowImbalanceEngine, QueueImbalanceEngine, MicropriceEngine, FlowEngine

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


def make_synthetic_stream(seed=99, n=2000):
    random.seed(seed)
    events = []
    now = 0
    base = 2400.0
    for i in range(n):
        now += 500_000  # 0.5ms spacing
        base += random.uniform(-0.05, 0.05)
        bid = round(base, 2)
        ask = round(base + random.uniform(0.1, 0.4), 2)
        bidv = round(random.uniform(0.5, 15.0), 2)
        askv = round(random.uniform(0.5, 15.0), 2)
        levels = [(round(bid - j * 0.1, 2), round(random.uniform(0.5, 10.0), 2)) for j in range(5)]
        events.append((now, bid, ask, bidv, askv, levels))
    return events


def run_pipeline(events):
    tracker = PriceLevelTracker()
    zone_engine = LiquidityZoneEngine(zone_width=0.5)
    wall = WallClassifier(wall_min_peak_volume=3.0)
    sweep = SweepDetector(zone_width=0.5)
    absorption = AbsorptionDetector(min_volume_for_consideration=1.0, min_duration_ns=1 * NS,
                                     strong_displacement_per_volume_threshold=0.5, weak_displacement_per_volume_threshold=0.1)
    replenishment = ReplenishmentTracker()
    ofi = OrderFlowImbalanceEngine()
    qi = QueueImbalanceEngine()
    mp = MicropriceEngine()
    flow = FlowEngine()

    trace = []
    for now, bid, ask, bidv, askv, levels in events:
        tracker.on_depth_update(sym, levels, [], now)
        zones = zone_engine.on_depth_update(sym, [(Side.BID, p, v) for p, v in levels], bid, ask, now)
        sweeps = sweep.on_update(sym, zones, bid, ask, now)
        for z in zones:
            absorption.on_zone_update(z, now)
            replenishment.on_zone_update(z, z.status.name == "REPLENISHING", now)

        o = ofi.on_quote_tick(sym, now, bid, ask, bidv, askv)
        q = qi.on_quote_tick(sym, bidv, askv)
        m = mp.on_quote_tick(sym, now, bid, ask, bidv, askv)
        f = flow.on_quote_tick(sym, now, m.microprice)

        trace.append((
            round(o.ofi, 8), round(q.queue_imbalance, 8), round(m.microprice, 8), round(m.velocity, 8),
            round(f.net_pressure, 8), f.direction.value,
            tuple(sorted((z.side.value, round(z.lower_price, 4), z.status.value) for z in zones)),
            tuple((s.direction.value, s.outcome.value, s.levels_traversed) for s in sweeps),
        ))
    return trace


events = make_synthetic_stream()
trace1 = run_pipeline(events)
trace2 = run_pipeline(events)  # identical input, fresh engine instances, run again

check("H2: identical trace length across two independent runs", len(trace1) == len(trace2))
check("H2: EVERY single event's full output tuple is byte-identical across two runs", trace1 == trace2)

if trace1 != trace2:
    for i, (a, b) in enumerate(zip(trace1, trace2)):
        if a != b:
            print(f"  first divergence at event {i}: run1={a} run2={b}")
            break

print()
print(f"TOTAL: {passed} passed, {failed} failed")
if failed > 0:
    exit(1)
