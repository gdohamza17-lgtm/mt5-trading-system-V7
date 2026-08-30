import os
"""PROXY BENCHMARK ONLY -- Python 3. NOT a JVM/Kotlin/Android number. JVM/Kotlin Verification = PENDING."""
import time, sys, random
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseA"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseB"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseC"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseD"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseE"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseF"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseG"))

from price_level_tracker import PriceLevelTracker
from liquidity_zone_engine import LiquidityZoneEngine, WallClassifier, Side
from sweep_detector import SweepDetector
from absorption_detector import AbsorptionDetector
from replenishment_tracker import ReplenishmentTracker
from microstructure_d0_d1_d2 import OrderFlowImbalanceEngine, QueueImbalanceEngine, MicropriceEngine, FlowEngine
from fusion_engine import MicrostructureFusionEngine
from entry_engine import TradeDirection, EvidenceSnapshot, EntryQualityScoreEngine, HardVetoChecker, VetoInputs
from risk_engine import RiskBudgetController, LayerDecisionEngine, LayerDecisionInputs, RiskAllocationMapper
from exit_intel import ThesisHealthEngine, ExitConfluenceEngine, ExitConfluenceInputs, ExitDecisionEngine, HardExitConditions, BasketExitContext

random.seed(3)
N = 20_000
sym = "XAUUSD"
NS = 1_000_000_000

tracker = PriceLevelTracker()
zone_engine = LiquidityZoneEngine(zone_width=0.5)
wall = WallClassifier(wall_min_peak_volume=3.0)
sweep = SweepDetector(zone_width=0.5)
absorption = AbsorptionDetector(min_volume_for_consideration=1.0, min_duration_ns=1 * NS, strong_displacement_per_volume_threshold=0.5, weak_displacement_per_volume_threshold=0.1)
replenishment = ReplenishmentTracker()
ofi_engine, qi_engine, mp_engine, flow_engine = OrderFlowImbalanceEngine(), QueueImbalanceEngine(), MicropriceEngine(), FlowEngine()
fusion = MicrostructureFusionEngine()
confluence_engine = EntryQualityScoreEngine()
entry_veto = HardVetoChecker()
controller = RiskBudgetController(configured_max_risk_budget=1_000_000_000.0)
layer_engine = LayerDecisionEngine(controller)
allocation_mapper = RiskAllocationMapper()
thesis_engine, exit_confluence_engine, exit_decision_engine = ThesisHealthEngine(), ExitConfluenceEngine(), ExitDecisionEngine()

good_evidence = EvidenceSnapshot(liquidity_zone_confirmed=True, wall_reliability=0.8, ofi=0.6, queue_imbalance=0.5,
                                   depth_adjusted_ofi=0.5, flow_net_pressure=0.6, microprice_bias=0.4,
                                   price_response_confirmed=True, freshness_valid=True, regime_valid=True)
origin = confluence_engine.evaluate(sym, TradeDirection.BUY, good_evidence)

base = 2400.0
now = 0
stage_times = {k: 0.0 for k in ["normalize+depth", "priceLevel+zone", "sweep+absorption+replenishment",
                                  "ofi+qi+microprice+flow", "fusion", "entry_confluence+veto",
                                  "risk_allocation+layer_decision", "exit_chain"]}

t_start = time.perf_counter()
for i in range(N):
    now += 500_000
    base += random.uniform(-0.03, 0.03)
    bid, ask = round(base, 2), round(base + 0.3, 2)
    bidv, askv = round(random.uniform(1, 15), 2), round(random.uniform(1, 15), 2)
    levels = [(round(bid - j * 0.1, 2), round(random.uniform(0.5, 10), 2)) for j in range(5)]

    t0 = time.perf_counter()
    tracker.on_depth_update(sym, levels, [], now)
    t1 = time.perf_counter(); stage_times["normalize+depth"] += t1 - t0

    t0 = time.perf_counter()
    zones = zone_engine.on_depth_update(sym, [(Side.BID, p, v) for p, v in levels], bid, ask, now)
    t1 = time.perf_counter(); stage_times["priceLevel+zone"] += t1 - t0

    t0 = time.perf_counter()
    sweep.on_update(sym, zones, bid, ask, now)
    for z in zones:
        absorption.on_zone_update(z, now)
        replenishment.on_zone_update(z, z.status.name == "REPLENISHING", now)
    t1 = time.perf_counter(); stage_times["sweep+absorption+replenishment"] += t1 - t0

    t0 = time.perf_counter()
    o = ofi_engine.on_quote_tick(sym, now, bid, ask, bidv, askv)
    q = qi_engine.on_quote_tick(sym, bidv, askv)
    m = mp_engine.on_quote_tick(sym, now, bid, ask, bidv, askv)
    f = flow_engine.on_quote_tick(sym, now, m.microprice)
    t1 = time.perf_counter(); stage_times["ofi+qi+microprice+flow"] += t1 - t0

    t0 = time.perf_counter()
    from microstructure_d0_d1_d2 import DepthAdjustedOfiCalculator
    dao = DepthAdjustedOfiCalculator().compute(o.raw_sum, bidv + askv)
    t1 = time.perf_counter(); stage_times["fusion"] += t1 - t0

    t0 = time.perf_counter()
    current = confluence_engine.evaluate(sym, TradeDirection.BUY, good_evidence)
    entry_veto.check(VetoInputs(True, True, True, ask - bid, 2.0, 10.0, 1.0, True, True, current, False, True))
    t1 = time.perf_counter(); stage_times["entry_confluence+veto"] += t1 - t0

    t0 = time.perf_counter()
    allocation_mapper.map_to_allocation_fraction(current.quality_score.score)
    layer_engine.decide(LayerDecisionInputs(True, True, True, True, True, True, 1.0, f"b_{i % 500}", 50000.0, 1.0, 20000.0, now))
    t1 = time.perf_counter(); stage_times["risk_allocation+layer_decision"] += t1 - t0

    t0 = time.perf_counter()
    thesis = thesis_engine.evaluate(f"b_{i % 500}", origin.quality_score.score, current)
    exitc = exit_confluence_engine.evaluate(ExitConfluenceInputs(thesis, ask - bid, 2.0, False, False))
    exit_decision_engine.decide(f"b_{i % 500}", HardExitConditions(False, False, False, False, False, False), exitc, thesis, BasketExitContext(bid, 1.0, 10.0, 3.0, 5000.0, 1, True))
    t1 = time.perf_counter(); stage_times["exit_chain"] += t1 - t0

total = time.perf_counter() - t_start

print(f"N = {N} full A-G decision cycles chained end-to-end\n")
print(f"{'stage':<38s}{'us/event':>12s}{'% of total':>12s}")
for k, v in stage_times.items():
    print(f"{k:<38s}{v/N*1e6:>12.3f}{v/total*100:>11.1f}%")
print(f"\n{'TOTAL decision latency':<38s}{total/N*1e6:>12.3f} us/event (Python proxy, NOT JVM)")
print()
print("JVM/Kotlin Verification = PENDING. Every number above is a Python-only proxy measurement of")
print("algorithmic shape (relative stage cost), NOT a real Kotlin/Android/JVM latency figure, and must")
print("never be cited or compared as one. \"decision -> bridge -> MT5 -> acknowledgement\" latency cannot")
print("be measured at all without a running JVM/Android build and a live or simulated bridge connection")
print("-- neither exists in this sandbox.")
