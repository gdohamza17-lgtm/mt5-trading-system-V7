import os
"""PROXY BENCHMARK ONLY -- Python 3, this sandbox. NOT a JVM/Kotlin number. JVM/Kotlin performance verification remains PENDING."""
import time, sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseE"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseF"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseG"))
from entry_engine import TradeDirection, EvidenceSnapshot, EntryQualityScoreEngine
from exit_intel import ThesisHealthEngine, ExitConfluenceEngine, ExitConfluenceInputs, ExitDecisionEngine, HardExitConditions, BasketExitContext
from risk_engine import RiskRecalculator, ActualFillResult

N = 100_000
confluence_engine = EntryQualityScoreEngine()
thesis_engine = ThesisHealthEngine()
exit_confluence_engine = ExitConfluenceEngine()
exit_decision_engine = ExitDecisionEngine()
recalculator = RiskRecalculator()

evidence = EvidenceSnapshot(liquidity_zone_confirmed=True, wall_reliability=0.8, ofi=0.6, queue_imbalance=0.5,
                             depth_adjusted_ofi=0.5, flow_net_pressure=0.6, microprice_bias=0.4,
                             price_response_confirmed=True, freshness_valid=True, regime_valid=True)
origin = confluence_engine.evaluate("XAUUSD", TradeDirection.BUY, evidence)
origin_quality = origin.quality_score.score
hard = HardExitConditions(False, False, False, False, False, False)
ctx = BasketExitContext(2400.0, 1.0, 50.0, 3.0, 5000.0, 1, True)
fills = [ActualFillResult(0.3, 2400.0, 300.0), ActualFillResult(0.3, 2401.0, 300.0), ActualFillResult(0.4, 2399.5, 400.0)]


def bench(label, fn):
    start = time.perf_counter()
    fn()
    elapsed = time.perf_counter() - start
    print(f"{label:30s}: {elapsed:.4f}s total, {elapsed / N * 1e6:8.3f} us/update (Python proxy, NOT JVM)")


def run_thesis_health():
    for i in range(N):
        current = confluence_engine.evaluate("XAUUSD", TradeDirection.BUY, evidence)
        thesis_engine.evaluate(f"b_{i % 1000}", origin_quality, current)


def run_exit_confluence():
    current = confluence_engine.evaluate("XAUUSD", TradeDirection.BUY, evidence)
    thesis = thesis_engine.evaluate("b_bench", origin_quality, current)
    for i in range(N):
        exit_confluence_engine.evaluate(ExitConfluenceInputs(thesis, 0.5, 2.0, False, False))


def run_basket_recalc():
    for i in range(N):
        recalculator.recalculate_position(fills)


def run_full_exit_cycle():
    current = confluence_engine.evaluate("XAUUSD", TradeDirection.BUY, evidence)
    for i in range(N):
        thesis = thesis_engine.evaluate(f"b_{i % 1000}", origin_quality, current)
        exitc = exit_confluence_engine.evaluate(ExitConfluenceInputs(thesis, 0.5, 2.0, False, False))
        exit_decision_engine.decide(f"b_{i % 1000}", hard, exitc, thesis, ctx)


print(f"N = {N}\n")
bench("thesis health", run_thesis_health)
bench("exit confluence", run_exit_confluence)
bench("basket recalculation", run_basket_recalc)
bench("full exit decision cycle", run_full_exit_cycle)

print()
print("JVM/Kotlin performance verification = PENDING.")
