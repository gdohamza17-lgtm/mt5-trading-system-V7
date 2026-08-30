import os
import sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseF"))
from risk_engine import (
    ContractSpecs, DynamicLotSizer, RiskBudgetController, Reserved, Rejected,
    LayerDecisionEngine, LayerDecisionInputs, LayerDecision,
    RiskRecalculator, ActualFillResult, TradeDirection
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


specs = ContractSpecs("XAUUSD", 2, 100.0, 0.01, 50.0, 0.01, "USD", "USD", None, 1000.0)
sizer = DynamicLotSizer()

good_inputs = dict(distance_trigger_met=True, thesis_valid=True, entry_confluence_still_valid=True,
                    microstructure_aligned=True, execution_feasible=True, margin_available=True)

# 1. initial entry
controller = RiskBudgetController(configured_max_risk_budget=10000.0)
engine = LayerDecisionEngine(controller)
r1 = engine.decide(LayerDecisionInputs(**good_inputs, proposed_risk_amount=1000.0, basket_id="b1",
                                        account_equity=50000.0, current_exposure_lots=0.0, available_margin=20000.0, now_ns=0))
check("F12.1 initial entry -> ADD", r1.decision == LayerDecision.ADD)

# 2. second layer
r2 = engine.decide(LayerDecisionInputs(**good_inputs, proposed_risk_amount=1000.0, basket_id="b1",
                                        account_equity=50000.0, current_exposure_lots=1.0, available_margin=19000.0, now_ns=1 * NS))
check("F12.2 second layer, still within budget -> ADD", r2.decision == LayerDecision.ADD)

# 3. third layer
r3 = engine.decide(LayerDecisionInputs(**good_inputs, proposed_risk_amount=1000.0, basket_id="b1",
                                        account_equity=50000.0, current_exposure_lots=2.0, available_margin=18000.0, now_ns=2 * NS))
check("F12.3 third layer, still within budget -> ADD", r3.decision == LayerDecision.ADD)
check("F12.3 allocatedRisk correctly at 3000 after 3 layers of 1000 each", controller.allocated_for("b1") == 3000.0)

# 4. max risk reached -> further ADD requests are rejected (HOLD), hard cap = 10000*0.9=9000
controller2 = RiskBudgetController(configured_max_risk_budget=10000.0)
engine2 = LayerDecisionEngine(controller2)
engine2.decide(LayerDecisionInputs(**good_inputs, proposed_risk_amount=8500.0, basket_id="b2",
                                    account_equity=50000.0, current_exposure_lots=0.0, available_margin=40000.0, now_ns=0))
r4 = engine2.decide(LayerDecisionInputs(**good_inputs, proposed_risk_amount=1000.0, basket_id="b2",
                                         account_equity=50000.0, current_exposure_lots=8.5, available_margin=35000.0, now_ns=1 * NS))
check("F12.4 max risk reached (would exceed 90% cap) -> HOLD, not ADD", r4.decision == LayerDecision.HOLD)
check("F12.4 the 90% cap physically cannot be exceeded", controller2.total_allocated() <= 10000.0 * 0.90)

# 5. max exposure reached -> represented via forceExit/forceReduce path or a failing pre-check (distanceTrigger etc reflect exposure gating upstream) -- here tested via risk budget rejection directly with a huge proposal
r5 = engine2.decide(LayerDecisionInputs(**good_inputs, proposed_risk_amount=5000.0, basket_id="b2",
                                         account_equity=50000.0, current_exposure_lots=8.5, available_margin=35000.0, now_ns=2 * NS))
check("F12.5 an oversized single request that alone would breach the cap -> HOLD", r5.decision == LayerDecision.HOLD)

# 6. margin exhaustion -> marginAvailable=False forces HOLD regardless of budget headroom
controller3 = RiskBudgetController(configured_max_risk_budget=10000.0)
engine3 = LayerDecisionEngine(controller3)
r6 = engine3.decide(LayerDecisionInputs(distance_trigger_met=True, thesis_valid=True, entry_confluence_still_valid=True,
                                          microstructure_aligned=True, execution_feasible=True, margin_available=False,
                                          proposed_risk_amount=100.0, basket_id="b3",
                                          account_equity=50000.0, current_exposure_lots=0.0, available_margin=0.0, now_ns=0))
check("F12.6 margin exhausted -> HOLD even with tiny proposed risk and full budget headroom", r6.decision == LayerDecision.HOLD)
check("F12.6 nothing was reserved for a HOLD decision", controller3.allocated_for("b3") == 0.0)

# 7. thesis degradation -> thesisValid=False forces HOLD
r7 = engine3.decide(LayerDecisionInputs(distance_trigger_met=True, thesis_valid=False, entry_confluence_still_valid=True,
                                          microstructure_aligned=True, execution_feasible=True, margin_available=True,
                                          proposed_risk_amount=100.0, basket_id="b3",
                                          account_equity=50000.0, current_exposure_lots=0.0, available_margin=20000.0, now_ns=1 * NS))
check("F12.7 thesis degraded -> HOLD", r7.decision == LayerDecision.HOLD)

# 8. invalidation -> forceExit
r8 = engine3.decide(LayerDecisionInputs(**good_inputs, proposed_risk_amount=100.0, basket_id="b3",
                                          account_equity=50000.0, current_exposure_lots=1.0, available_margin=20000.0, now_ns=2 * NS,
                                          force_exit=True))
check("F12.8 invalidation (forceExit) -> EXIT, bypasses all other checks", r8.decision == LayerDecision.EXIT)

# 9. partial reduction -> forceReduce
r9 = engine3.decide(LayerDecisionInputs(**good_inputs, proposed_risk_amount=100.0, basket_id="b3",
                                          account_equity=50000.0, current_exposure_lots=1.0, available_margin=20000.0, now_ns=3 * NS,
                                          force_reduce=True))
check("F12.9 partial reduction signal (forceReduce) -> REDUCE", r9.decision == LayerDecision.REDUCE)

# 10. complete exit -> release all reserved risk for the basket
controller4 = RiskBudgetController(configured_max_risk_budget=10000.0)
engine4 = LayerDecisionEngine(controller4)
engine4.decide(LayerDecisionInputs(**good_inputs, proposed_risk_amount=2000.0, basket_id="b4",
                                    account_equity=50000.0, current_exposure_lots=0.0, available_margin=20000.0, now_ns=0))
check("F12.10a risk reserved before exit", controller4.allocated_for("b4") == 2000.0)
controller4.release("b4")
check("F12.10b complete exit releases ALL reserved risk for the basket", controller4.allocated_for("b4") == 0.0)

# 11. campaign reset -- a new basket_id after a prior one closed is tracked independently
controller5 = RiskBudgetController(configured_max_risk_budget=10000.0)
engine5 = LayerDecisionEngine(controller5)
engine5.decide(LayerDecisionInputs(**good_inputs, proposed_risk_amount=1000.0, basket_id="campaign_old",
                                    account_equity=50000.0, current_exposure_lots=0.0, available_margin=20000.0, now_ns=0))
controller5.release("campaign_old")
r11 = engine5.decide(LayerDecisionInputs(**good_inputs, proposed_risk_amount=1000.0, basket_id="campaign_new",
                                          account_equity=50000.0, current_exposure_lots=0.0, available_margin=20000.0, now_ns=100 * NS))
check("F12.11 new campaign after old basket closed -> ADD, full budget available again", r11.decision == LayerDecision.ADD)
check("F12.11 old campaign's risk fully released, doesn't linger", controller5.allocated_for("campaign_old") == 0.0)

# 12. new opportunity after previous basket closed -- same controller, independent basket id, full 90% cap available
check("F12.12 total allocated reflects ONLY the still-open basket", controller5.total_allocated() == 1000.0)

# Actual fill recalculation across a multi-layer basket (F7, exercised in basket context)
recalc = RiskRecalculator()
fills = [ActualFillResult(0.5, 2400.0, 500.0), ActualFillResult(0.5, 2405.0, 500.0), ActualFillResult(0.3, 2398.0, 300.0)]
total_vol, avg_price = recalc.recalculate_position(fills)
expected_avg = (0.5*2400.0 + 0.5*2405.0 + 0.3*2398.0) / 1.3
check("F7/F12 bonus: 3-layer basket recalculates exact volume-weighted average from ACTUAL fills",
      abs(total_vol - 1.3) < 1e-9 and abs(avg_price - expected_avg) < 1e-6)

print()
print(f"TOTAL: {passed} passed, {failed} failed")
if failed > 0:
    exit(1)
