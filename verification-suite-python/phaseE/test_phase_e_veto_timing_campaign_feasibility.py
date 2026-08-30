import os
import sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseE"))
from entry_engine import (
    TradeDirection, EvidenceSnapshot, EntryQualityScoreEngine,
    HardVetoChecker, VetoInputs, VetoReason,
    EntryTimingStateMachine, TriggerEvaluationInputs, TriggerState,
    CampaignTracker, ExecutionFeasibilityGate, ExecutionFeasibilityInputs
)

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


engine = EntryQualityScoreEngine()
good_confluence = engine.evaluate("XAUUSD", TradeDirection.BUY, EvidenceSnapshot(ofi=0.8, queue_imbalance=0.7, flow_net_pressure=0.7, microprice_bias=0.6))

# ============================================================
# E6 -- Hard vetoes (each one individually)
# ============================================================
def base_inputs(**overrides):
    d = dict(market_data_fresh=True, depth_state_valid=True, zone_valid=True,
             current_spread=0.5, max_acceptable_spread=2.0,
             available_liquidity=10.0, minimum_required_liquidity=1.0,
             contract_specs_valid=True, risk_gate_passed=True,
             confluence=good_confluence, opportunity_expired=False, execution_feasible=True)
    d.update(overrides)
    return VetoInputs(**d)


checker = HardVetoChecker()
tests = [
    ("stale market data", base_inputs(market_data_fresh=False), VetoReason.STALE_MARKET_DATA),
    ("invalid depth state", base_inputs(depth_state_valid=False), VetoReason.INVALID_DEPTH_STATE),
    ("invalid zone", base_inputs(zone_valid=False), VetoReason.INVALID_ZONE),
    ("severe spread deterioration", base_inputs(current_spread=5.0), VetoReason.SEVERE_SPREAD_DETERIORATION),
    ("insufficient liquidity", base_inputs(available_liquidity=0.1), VetoReason.INSUFFICIENT_LIQUIDITY),
    ("invalid ContractSpecs", base_inputs(contract_specs_valid=False), VetoReason.INVALID_CONTRACT_SPECS),
    ("risk gate failure", base_inputs(risk_gate_passed=False), VetoReason.RISK_GATE_FAILURE),
    ("opportunity expired", base_inputs(opportunity_expired=True), VetoReason.OPPORTUNITY_EXPIRED),
    ("execution not feasible", base_inputs(execution_feasible=False), VetoReason.EXECUTION_NOT_FEASIBLE),
]
for name, inputs, expected_reason in tests:
    result = checker.check(inputs)
    check(f"E6 veto: {name} -> vetoed + correct reason", result.vetoed and expected_reason in result.reasons)

# severe contradictory evidence veto
bad_confluence = engine.evaluate("XAUUSD", TradeDirection.BUY, EvidenceSnapshot(
    ofi=-0.9, queue_imbalance=-0.9, flow_net_pressure=-0.9, microprice_bias=0.7))  # 3 strong conflicts, 1 confirmation
result = checker.check(base_inputs(confluence=bad_confluence))
check("E6 veto: severe contradictory evidence -> vetoed", result.vetoed and VetoReason.SEVERE_CONTRADICTORY_EVIDENCE in result.reasons)

# clean case -> no veto
result = checker.check(base_inputs())
check("E6: clean inputs -> not vetoed", not result.vetoed)

print(f"\n[E6 vetoes] subtotal: {passed} passed, {failed} failed\n")

# ============================================================
# E7/E8 -- Entry timing state machine
# ============================================================
sm = EntryTimingStateMachine()
sm.start_session("opp1", now_ns=0, expires_at_ns=60 * NS, max_trigger_age_ns=30 * NS)
r = sm.evaluate("opp1", TriggerEvaluationInputs(now_ns=1 * NS, zone_still_valid=True, price_entered_zone=False,
                ofi_confirms=False, microprice_confirms=False, flow_confirms=False,
                sweep_or_absorption_confirms=False, wall_reliability_still_valid=True))
check("E7: not all conditions met -> WAITING_FOR_TRIGGER", r.state == TriggerState.WAITING_FOR_TRIGGER)

r = sm.evaluate("opp1", TriggerEvaluationInputs(now_ns=2 * NS, zone_still_valid=True, price_entered_zone=True,
                ofi_confirms=True, microprice_confirms=True, flow_confirms=True,
                sweep_or_absorption_confirms=True, wall_reliability_still_valid=True))
check("E7: all conditions met -> TRIGGERED", r.state == TriggerState.TRIGGERED)
sm.confirm_execute("opp1")
check("E7: after confirmExecute -> EXECUTE (terminal)", sm.current_state("opp1") == TriggerState.EXECUTE)

# CANCEL: zone invalidated before trigger
sm2 = EntryTimingStateMachine()
sm2.start_session("opp2", now_ns=0, expires_at_ns=60 * NS, max_trigger_age_ns=30 * NS)
r = sm2.evaluate("opp2", TriggerEvaluationInputs(now_ns=1 * NS, zone_still_valid=False, price_entered_zone=True,
                 ofi_confirms=True, microprice_confirms=True, flow_confirms=True,
                 sweep_or_absorption_confirms=True, wall_reliability_still_valid=True))
check("E7: zone invalidated before trigger -> CANCELLED, not a late EXECUTE", r.state == TriggerState.CANCELLED)

# EXPIRED: too much time elapsed
sm3 = EntryTimingStateMachine()
sm3.start_session("opp3", now_ns=0, expires_at_ns=5 * NS, max_trigger_age_ns=5 * NS)
r = sm3.evaluate("opp3", TriggerEvaluationInputs(now_ns=10 * NS, zone_still_valid=True, price_entered_zone=True,
                 ofi_confirms=True, microprice_confirms=True, flow_confirms=True,
                 sweep_or_absorption_confirms=True, wall_reliability_still_valid=True))
check("E8: expired opportunity -> EXPIRED even though conditions look perfect", r.state == TriggerState.EXPIRED)

print(f"[E7/E8 timing] subtotal: {passed} passed, {failed} failed\n")

# ============================================================
# E9 -- Campaign grouping, explicitly NO daily count cap
# ============================================================
tracker = CampaignTracker(same_campaign_price_proximity=2.0, same_campaign_time_window_ns=30 * 60 * NS)
a1 = tracker.assign_campaign("XAUUSD", TradeDirection.BUY, 2400.0, 0)
check("E9: first opportunity -> NEW_OPPORTUNITY", a1.is_new_campaign)

a2 = tracker.assign_campaign("XAUUSD", TradeDirection.BUY, 2400.5, 5 * NS)  # close in price+time, same side
check("E9: nearby same-direction opportunity shortly after -> SAME_CAMPAIGN", not a2.is_new_campaign)
check("E9: layer number increments for same campaign", a2.layer_number == 2)

a3 = tracker.assign_campaign("XAUUSD", TradeDirection.BUY, 2450.0, 6 * NS)  # far away in price -> new
check("E9: far-away price, same direction -> NEW_OPPORTUNITY (not same campaign)", a3.is_new_campaign)

a4 = tracker.assign_campaign("XAUUSD", TradeDirection.SELL, 2400.0, 6 * NS)  # opposite direction -> always new
check("E9: opposite direction at the same price -> NEW_OPPORTUNITY", a4.is_new_campaign)

# No daily cap: generate 500 independent, well-separated opportunities and confirm every single one is accepted as NEW
tracker2 = CampaignTracker(same_campaign_price_proximity=0.5, same_campaign_time_window_ns=1 * NS)
all_new = True
for i in range(500):
    a = tracker2.assign_campaign("XAUUSD", TradeDirection.BUY, 2000.0 + i * 10.0, i * 100 * NS)  # always far apart, always new
    all_new = all_new and a.is_new_campaign
check("E9: 500 independent well-separated opportunities in one session -> ALL accepted as new, no throttle/cap anywhere", all_new)

print(f"[E9 campaigns] subtotal: {passed} passed, {failed} failed\n")

# ============================================================
# E10 -- Execution feasibility gate
# ============================================================
gate = ExecutionFeasibilityGate()

r = gate.evaluate(ExecutionFeasibilityInputs(current_spread=0.3, available_liquidity_at_best=10.0, intended_volume=1.0, expected_edge=2.0, current_price=2400.0))
check("E10: good edge, fits liquidity -> feasible", r.feasible)

r = gate.evaluate(ExecutionFeasibilityInputs(current_spread=0.3, available_liquidity_at_best=10.0, intended_volume=1.0, expected_edge=0.2, current_price=2400.0))
check("E10: ExpectedEdge <= EstimatedExecutionCost -> NOT feasible", not r.feasible and "ExpectedEdge" in r.reason)

r = gate.evaluate(ExecutionFeasibilityInputs(current_spread=0.3, available_liquidity_at_best=0.5, intended_volume=5.0, expected_edge=5.0, current_price=2400.0))
check("E10: insufficient liquidity for intended volume -> NOT feasible", not r.feasible)

r = gate.evaluate(ExecutionFeasibilityInputs(current_spread=0.3, available_liquidity_at_best=10.0, intended_volume=1.0, expected_edge=2.0, current_price=2400.0))
check("E10: slippage estimate always marked as rough (never claims false precision)", r.slippage.is_rough_estimate)

print(f"[E10 feasibility] subtotal: {passed} passed, {failed} failed\n")

print(f"TOTAL (this file): {passed} passed, {failed} failed")
if failed > 0:
    exit(1)
