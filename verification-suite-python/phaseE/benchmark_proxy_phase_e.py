import os
"""
PROXY BENCHMARK ONLY -- Python 3, this sandbox. NOT a JVM/Kotlin number.
JVM/Kotlin performance verification remains PENDING (unchanged since Phase
A). Measures the full E1-E10 "decision cycle" cost per opportunity
evaluation -- confluence + vetoes + timing + campaign + feasibility --
using already-computed inputs only (no I/O, no allocation-heavy work,
matching E14's hot-path requirement).
"""
import time
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseE"))
from entry_engine import (
    TradeDirection, EvidenceSnapshot, EntryQualityScoreEngine,
    HardVetoChecker, VetoInputs, EntryTimingStateMachine, TriggerEvaluationInputs,
    CampaignTracker, ExecutionFeasibilityGate, ExecutionFeasibilityInputs
)

N = 100_000
confluence_engine = EntryQualityScoreEngine()
veto_checker = HardVetoChecker()
timing = EntryTimingStateMachine()
campaign_tracker = CampaignTracker()
feasibility_gate = ExecutionFeasibilityGate()

evidence = EvidenceSnapshot(
    liquidity_zone_confirmed=True, wall_reliability=0.9, ofi=0.8, queue_imbalance=0.7,
    depth_adjusted_ofi=0.6, sweep_implied_direction=TradeDirection.BUY, sweep_outcome="CONFIRMED",
    absorption_direction=TradeDirection.BUY, absorption_confidence=0.7, replenishment_level="HIGH",
    replenishment_direction=TradeDirection.BUY, flow_net_pressure=0.8, microprice_bias=0.7,
    price_response_confirmed=True, freshness_valid=True, regime_valid=True
)

start = time.perf_counter()
for i in range(N):
    now_ns = i * 1_000_000
    confluence = confluence_engine.evaluate("XAUUSD", TradeDirection.BUY, evidence)
    veto = veto_checker.check(VetoInputs(
        market_data_fresh=True, depth_state_valid=True, zone_valid=True,
        current_spread=0.5, max_acceptable_spread=2.0, available_liquidity=10.0, minimum_required_liquidity=1.0,
        contract_specs_valid=True, risk_gate_passed=True, confluence=confluence,
        opportunity_expired=False, execution_feasible=True
    ))
    opp_id = f"opp_{i}"
    timing.start_session(opp_id, now_ns, now_ns + 60_000_000_000, 30_000_000_000)
    trig = timing.evaluate(opp_id, TriggerEvaluationInputs(
        now_ns=now_ns, zone_still_valid=True, price_entered_zone=True, ofi_confirms=True,
        microprice_confirms=True, flow_confirms=True, sweep_or_absorption_confirms=True, wall_reliability_still_valid=True
    ))
    camp = campaign_tracker.assign_campaign("XAUUSD", TradeDirection.BUY, 2400.0 + (i % 1000) * 0.01, now_ns)
    feas = feasibility_gate.evaluate(ExecutionFeasibilityInputs(
        current_spread=0.5, available_liquidity_at_best=10.0, intended_volume=1.0, expected_edge=2.0, current_price=2400.0
    ))
elapsed = time.perf_counter() - start

print(f"N = {N} full decision cycles (confluence + veto + timing + campaign + feasibility)")
print(f"Total: {elapsed:.4f}s, {elapsed / N * 1e6:.3f} us/cycle (Python proxy, NOT JVM)")
print()
print("JVM/Kotlin performance verification = PENDING. This is a Python-only proxy")
print("measurement and must NOT be cited as a real Kotlin/Android latency figure.")
