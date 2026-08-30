import os
import sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseE"))
from entry_engine import (
    TradeDirection, EvidenceSnapshot, EntryQualityScoreEngine,
    HardVetoChecker, VetoInputs, EntryTimingStateMachine, TriggerEvaluationInputs, TriggerState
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


engine = EntryQualityScoreEngine()  # minimum_confirming_evidence defaults to 4

# 1. large wall only, no confirmation
e = EvidenceSnapshot(wall_reliability=0.95)
s = engine.evaluate("XAUUSD", TradeDirection.BUY, e)
check("FP1: large wall alone -> minimumEvidenceMet is False (wall alone is not enough)", not s.quality_score.minimum_evidence_met)

# 2. strong OFI only
e = EvidenceSnapshot(ofi=0.9)
s = engine.evaluate("XAUUSD", TradeDirection.BUY, e)
check("FP2: strong OFI alone -> minimumEvidenceMet is False", not s.quality_score.minimum_evidence_met)

# 3. strong flow only
e = EvidenceSnapshot(flow_net_pressure=0.9)
s = engine.evaluate("XAUUSD", TradeDirection.BUY, e)
check("FP3: strong flow alone -> minimumEvidenceMet is False", not s.quality_score.minimum_evidence_met)

# 4. microprice only
e = EvidenceSnapshot(microprice_bias=0.9)
s = engine.evaluate("XAUUSD", TradeDirection.BUY, e)
check("FP4: microprice alone -> minimumEvidenceMet is False", not s.quality_score.minimum_evidence_met)

# 5. strong zone but bad spread -> hard veto regardless of confluence score
good_evidence = EvidenceSnapshot(ofi=0.8, queue_imbalance=0.7, flow_net_pressure=0.7, microprice_bias=0.6, liquidity_zone_confirmed=True)
s = engine.evaluate("XAUUSD", TradeDirection.BUY, good_evidence)
checker = HardVetoChecker()
result = checker.check(VetoInputs(market_data_fresh=True, depth_state_valid=True, zone_valid=True,
                                    current_spread=10.0, max_acceptable_spread=2.0,
                                    available_liquidity=10.0, minimum_required_liquidity=1.0,
                                    contract_specs_valid=True, risk_gate_passed=True,
                                    confluence=s, opportunity_expired=False, execution_feasible=True))
check("FP5: strong zone/confluence but bad spread -> vetoed regardless of score", result.vetoed)

# 6. strong zone but stale freshness -> INVALIDATING evidence + veto
e = EvidenceSnapshot(ofi=0.8, queue_imbalance=0.7, flow_net_pressure=0.7, microprice_bias=0.6, freshness_valid=False)
s = engine.evaluate("XAUUSD", TradeDirection.BUY, e)
check("FP6: freshness False -> categorized INVALIDATING, not silently ignored",
      any(i.name == "Freshness" and i.category.name == "INVALIDATING" for i in s.items))
result = checker.check(VetoInputs(market_data_fresh=False, depth_state_valid=True, zone_valid=True,
                                    current_spread=0.5, max_acceptable_spread=2.0,
                                    available_liquidity=10.0, minimum_required_liquidity=1.0,
                                    contract_specs_valid=True, risk_gate_passed=True,
                                    confluence=s, opportunity_expired=False, execution_feasible=True))
check("FP6: stale data -> hard vetoed", result.vetoed)

# 7. bullish DOM + bearish OFI -> must show as conflict, not silently favor DOM
e = EvidenceSnapshot(liquidity_zone_confirmed=True, ofi=-0.8, queue_imbalance=0.7, flow_net_pressure=0.7, microprice_bias=0.6)
s = engine.evaluate("XAUUSD", TradeDirection.BUY, e)
check("FP7: bearish OFI vs bullish direction -> OFI flagged CONFLICTING",
      next(i for i in s.items if i.name == "OFI").category.name == "CONFLICTING")

# 8. bullish OFI + bearish flow -> same, must show conflict
e = EvidenceSnapshot(ofi=0.8, flow_net_pressure=-0.7, queue_imbalance=0.6, microprice_bias=0.5)
s = engine.evaluate("XAUUSD", TradeDirection.BUY, e)
check("FP8: bearish Flow vs bullish direction -> Flow flagged CONFLICTING",
      next(i for i in s.items if i.name == "Flow").category.name == "CONFLICTING")

# 9. sweep without follow-through (FAILED outcome) -> must not be treated as confirming
e = EvidenceSnapshot(sweep_implied_direction=TradeDirection.SELL, sweep_outcome="FAILED",  # implies bearish, but we're testing BUY -> conflicting either way; the point is FAILED outcome is visible in detail text
                      ofi=0.7, queue_imbalance=0.6, flow_net_pressure=0.6)
s = engine.evaluate("XAUUSD", TradeDirection.BUY, e)
sweep_item = next(i for i in s.items if i.name == "Sweep")
check("FP9: FAILED sweep outcome is visible in the evidence detail (not silently treated as a clean confirmation)",
      "FAILED" in sweep_item.detail)

# 10. absorption without valid price response -> PriceResponse should be MISSING/INVALIDATING, not assumed confirming
e = EvidenceSnapshot(absorption_direction=TradeDirection.BUY, absorption_confidence=0.6, price_response_confirmed=None)
s = engine.evaluate("XAUUSD", TradeDirection.BUY, e)
check("FP10: absorption present but priceResponse unevaluated -> PriceResponse stays MISSING, not assumed true",
      next(i for i in s.items if i.name == "PriceResponse").category.name == "MISSING")

# 11. expired opportunity
sm = EntryTimingStateMachine()
sm.start_session("fp11", now_ns=0, expires_at_ns=5 * NS, max_trigger_age_ns=5 * NS)
r = sm.evaluate("fp11", TriggerEvaluationInputs(now_ns=100 * NS, zone_still_valid=True, price_entered_zone=True,
                ofi_confirms=True, microprice_confirms=True, flow_confirms=True,
                sweep_or_absorption_confirms=True, wall_reliability_still_valid=True))
check("FP11: expired opportunity -> EXPIRED, never TRIGGERED/EXECUTE", r.state == TriggerState.EXPIRED)

# 12. disappearing wall before trigger -> CANCEL, not late execute
sm2 = EntryTimingStateMachine()
sm2.start_session("fp12", now_ns=0, expires_at_ns=60 * NS, max_trigger_age_ns=60 * NS)
r = sm2.evaluate("fp12", TriggerEvaluationInputs(now_ns=1 * NS, zone_still_valid=True, price_entered_zone=False,
                 ofi_confirms=False, microprice_confirms=False, flow_confirms=False,
                 sweep_or_absorption_confirms=False, wall_reliability_still_valid=True))
check("FP12a: still waiting (wall valid, no trigger yet)", r.state == TriggerState.WAITING_FOR_TRIGGER)
r = sm2.evaluate("fp12", TriggerEvaluationInputs(now_ns=2 * NS, zone_still_valid=False, price_entered_zone=True,
                 ofi_confirms=True, microprice_confirms=True, flow_confirms=True,
                 sweep_or_absorption_confirms=True, wall_reliability_still_valid=False))  # wall disappeared -> zone invalidated
check("FP12b: wall disappears before trigger -> CANCELLED", r.state == TriggerState.CANCELLED)

# 13. contradictory evidence (severe) -> hard veto
e = EvidenceSnapshot(ofi=-0.9, queue_imbalance=-0.9, flow_net_pressure=-0.9, microprice_bias=0.7)  # 3 strong conflicts vs BUY
s = engine.evaluate("XAUUSD", TradeDirection.BUY, e)
result = checker.check(VetoInputs(market_data_fresh=True, depth_state_valid=True, zone_valid=True,
                                    current_spread=0.5, max_acceptable_spread=2.0,
                                    available_liquidity=10.0, minimum_required_liquidity=1.0,
                                    contract_specs_valid=True, risk_gate_passed=True,
                                    confluence=s, opportunity_expired=False, execution_feasible=True))
check("FP13: severe contradictory evidence -> hard vetoed", result.vetoed)

# 14. invalid ContractSpecs -> hard veto regardless of everything else being perfect
result = checker.check(VetoInputs(market_data_fresh=True, depth_state_valid=True, zone_valid=True,
                                    current_spread=0.3, max_acceptable_spread=2.0,
                                    available_liquidity=10.0, minimum_required_liquidity=1.0,
                                    contract_specs_valid=False, risk_gate_passed=True,
                                    confluence=engine.evaluate("XAUUSD", TradeDirection.BUY,
                                        EvidenceSnapshot(ofi=0.9, queue_imbalance=0.9, flow_net_pressure=0.9, microprice_bias=0.9)),
                                    opportunity_expired=False, execution_feasible=True))
check("FP14: invalid ContractSpecs -> vetoed even with a near-perfect confluence score", result.vetoed)

print()
print(f"TOTAL: {passed} passed, {failed} failed")
if failed > 0:
    exit(1)
