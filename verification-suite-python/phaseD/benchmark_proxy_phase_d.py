import os
"""
PROXY BENCHMARK ONLY -- Python 3, this sandbox. NOT a JVM/Kotlin number.
JVM/Kotlin performance verification remains PENDING (unchanged since Phase
A/B/C -- still no javac/kotlinc/network here). Measures per-stage cost of
each Phase D addition individually, as requested.
"""
import random
import time
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseD"))
from microstructure_d0_d1_d2 import (
    OrderFlowImbalanceEngine, QueueImbalanceEngine, DepthAdjustedOfiCalculator, MicropriceEngine, FlowEngine
)
from fusion_engine import MicrostructureFusionEngine

random.seed(21)
N_UPDATES = 100_000
sym = "XAUUSD"


def gen_tick(i, base=2400.0):
    bid = base + random.uniform(-0.5, 0.5)
    ask = bid + random.uniform(0.1, 0.5)
    bid_volume = random.uniform(1.0, 20.0)
    ask_volume = random.uniform(1.0, 20.0)
    return bid, ask, bid_volume, ask_volume


def bench(label, fn):
    start = time.perf_counter()
    fn()
    elapsed = time.perf_counter() - start
    print(f"{label:35s}: {elapsed:.4f}s total, {elapsed / N_UPDATES * 1e6:8.3f} us/update (Python proxy, NOT JVM)")
    return elapsed


ofi_engine = OrderFlowImbalanceEngine()
def run_ofi():
    now = 0
    for i in range(N_UPDATES):
        now += 1_000_000
        bid, ask, bv, av = gen_tick(i)
        ofi_engine.on_quote_tick(sym, now, bid, ask, bv, av)


qi_engine = QueueImbalanceEngine()
def run_qi():
    for i in range(N_UPDATES):
        _, _, bv, av = gen_tick(i)
        qi_engine.on_quote_tick(sym, bv, av)


dao_calc = DepthAdjustedOfiCalculator()
def run_dao():
    for i in range(N_UPDATES):
        dao_calc.compute(ofi_raw_sum=random.uniform(-50, 50), available_depth=random.uniform(1, 100))


mp_engine = MicropriceEngine()
def run_microprice():
    now = 0
    for i in range(N_UPDATES):
        now += 1_000_000
        bid, ask, bv, av = gen_tick(i)
        mp_engine.on_quote_tick(sym, now, bid, ask, bv, av)


flow_engine = FlowEngine()
def run_flow():
    now = 0
    price = 2400.0
    for i in range(N_UPDATES):
        now += 1_000_000
        price += random.uniform(-0.05, 0.05)
        flow_engine.on_quote_tick(sym, now, price)


fusion_engine = MicrostructureFusionEngine(enable_provisional_fusion=True)
def run_fusion():
    now = 0
    for i in range(N_UPDATES // 10):  # fusion runs once per "decision cycle", not every raw tick -- 1/10th the rate is a reasonable proxy assumption, stated explicitly
        now += 10_000_000
        ofi = ofi_engine.on_quote_tick(sym, now, 2400.0, 2400.5, 10.0, 10.0)
        qi = qi_engine.on_quote_tick(sym, 10.0, 10.0)
        dao = dao_calc.compute(5.0, 50.0)
        flow = flow_engine.on_quote_tick(sym, now, 2400.25)
        mp = mp_engine.on_quote_tick(sym, now, 2400.0, 2400.5, 10.0, 10.0)
        fusion_engine.fuse(sym, now, 0.1, qi, ofi, dao, flow, mp, relevant_zone=None)


print(f"N_UPDATES = {N_UPDATES} (fusion uses N_UPDATES/10 -- see note in source)\n")
bench("D0 OFI update", run_ofi)
bench("D0.1 Queue Imbalance update", run_qi)
bench("D0.2 DepthAdjustedOFI update", run_dao)
bench("D1 Microprice update", run_microprice)
bench("D2 Flow update", run_flow)
bench("D3 Microstructure fusion (incl. provisional)", run_fusion)

print()
print("JVM/Kotlin performance verification = PENDING. These numbers are Python-only proxy")
print("measurements of algorithmic shape and must NOT be cited as, compared against, or")
print("presented as real Kotlin/Android latency figures in this or any later report.")
