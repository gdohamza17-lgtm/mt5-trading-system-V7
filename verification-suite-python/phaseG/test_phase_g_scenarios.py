import os
import sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseE"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseG"))
from entry_engine import TradeDirection, EvidenceSnapshot, EntryQualityScoreEngine
from exit_intel import (
    ThesisHealthEngine, ExitConfluenceEngine, ExitConfluenceInputs, ExitDecisionEngine,
    HardExitConditions, BasketExitContext, ExitDecision, DegradationSeverity,
    ProfitProtectionEngine, PartialCloseCalculator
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


confluence_engine = EntryQualityScoreEngine()
thesis_engine = ThesisHealthEngine()
exit_confluence_engine = ExitConfluenceEngine()

# Healthy origin evidence (used as the frozen "entry" snapshot for most scenarios)
healthy_evidence = EvidenceSnapshot(
    liquidity_zone_confirmed=True, wall_reliability=0.9, ofi=0.8, queue_imbalance=0.7,
    depth_adjusted_ofi=0.6, flow_net_pressure=0.8, microprice_bias=0.7,
    price_response_confirmed=True, freshness_valid=True, regime_valid=True
)
origin_confluence = confluence_engine.evaluate("XAUUSD", TradeDirection.BUY, healthy_evidence)
origin_quality = origin_confluence.quality_score.score


def hard_none():
    return HardExitConditions(False, False, False, False, False, False)


def basket_ctx(pnl=100.0):
    return BasketExitContext(2400.0, 1.0, pnl, 3.0, 5000.0, 1, True)


def clean_exit_confluence_inputs(thesis_result, spread=0.5, liquidity_fail=False, stale=False):
    return ExitConfluenceInputs(thesis_result, spread, 2.0, liquidity_fail, stale)


# ============================================================
# 1. healthy basket -> HOLD
# ============================================================
engine = ExitDecisionEngine()
current = confluence_engine.evaluate("XAUUSD", TradeDirection.BUY, healthy_evidence)  # unchanged from origin
thesis = thesis_engine.evaluate("b1", origin_quality, current)
exitc = exit_confluence_engine.evaluate(clean_exit_confluence_inputs(thesis))
r = engine.decide("b1", hard_none(), exitc, thesis, basket_ctx())
check("G11.1 healthy basket (unchanged evidence) -> HOLD", r.decision == ExitDecision.HOLD)

# ============================================================
# 2. mild degradation -> HOLD (not enough to REDUCE)
# ============================================================
mild_evidence = EvidenceSnapshot(
    liquidity_zone_confirmed=True, wall_reliability=0.9, ofi=0.8, queue_imbalance=0.7,
    depth_adjusted_ofi=0.6, flow_net_pressure=0.8, microprice_bias=0.1,  # microprice weakened a bit
    price_response_confirmed=True, freshness_valid=True, regime_valid=True
)
current2 = confluence_engine.evaluate("XAUUSD", TradeDirection.BUY, mild_evidence)
thesis2 = thesis_engine.evaluate("b2", origin_quality, current2)
exitc2 = exit_confluence_engine.evaluate(clean_exit_confluence_inputs(thesis2))
r2 = engine.decide("b2", hard_none(), exitc2, thesis2, basket_ctx())
check("G11.2 mild degradation (single sustained mild signal) -> still HOLD", r2.decision == ExitDecision.HOLD)

# ============================================================
# 3. moderate degradation sustained -> REDUCE
# ============================================================
moderate_evidence = EvidenceSnapshot(
    liquidity_zone_confirmed=True,  # zone still confirmed -- kept True deliberately: LiquidityZone's
    # boolean-style classification always uses magnitude=1.0 when flipped, which alone crosses the
    # strongConflictThreshold (0.6) and escalates straight to SEVERE -- found while writing this
    # exact test case. Keeping it True isolates OFI+Flow reversal as genuinely MODERATE-only evidence.
    wall_reliability=0.9, ofi=-0.5,  # OFI reversal (magnitude 0.5, below the 0.6 strong-conflict threshold)
    queue_imbalance=0.7, depth_adjusted_ofi=0.6, flow_net_pressure=-0.4,  # flow reversal too (magnitude 0.4)
    microprice_bias=0.6, price_response_confirmed=True, freshness_valid=True, regime_valid=True
)
current3 = confluence_engine.evaluate("XAUUSD", TradeDirection.BUY, moderate_evidence)
thesis3 = thesis_engine.evaluate("b3", origin_quality, current3)
exitc3 = exit_confluence_engine.evaluate(clean_exit_confluence_inputs(thesis3))
last_decision = None
for i in range(3):  # sustain for moderateStreakForReduce=3 updates
    r3 = engine.decide("b3", hard_none(), exitc3, thesis3, basket_ctx())
    last_decision = r3.decision
check("G11.3 moderate degradation sustained for 3 updates -> REDUCE", last_decision == ExitDecision.REDUCE)

# ============================================================
# 4. severe degradation sustained -> FULL_CLOSE
# ============================================================
severe_evidence = EvidenceSnapshot(
    liquidity_zone_confirmed=False, wall_reliability=0.9,
    ofi=-0.9, queue_imbalance=-0.8, depth_adjusted_ofi=-0.7, flow_net_pressure=-0.9, microprice_bias=-0.6,
    price_response_confirmed=False, freshness_valid=True, regime_valid=True
)
current4 = confluence_engine.evaluate("XAUUSD", TradeDirection.BUY, severe_evidence)
thesis4 = thesis_engine.evaluate("b4", origin_quality, current4)
exitc4 = exit_confluence_engine.evaluate(clean_exit_confluence_inputs(thesis4))
check("G11.4 setup: severe evidence really triggers overallSeverity=SEVERE", thesis4.overall_severity == DegradationSeverity.SEVERE)
last_decision = None
for i in range(2):  # severeStreakForFullClose=2
    r4 = engine.decide("b4", hard_none(), exitc4, thesis4, basket_ctx())
    last_decision = r4.decision
check("G11.4 severe degradation sustained for 2 updates -> FULL_CLOSE", last_decision == ExitDecision.FULL_CLOSE)

# ============================================================
# 5. hard invalidation -> FULL_CLOSE immediately (no streak needed)
# ============================================================
hard = HardExitConditions(hard_invalidation=True, severe_thesis_reversal=False, unacceptable_risk=False,
                            execution_or_account_problem=False, stale_data_unverifiable=False,
                            zone_failure_with_strong_opposing_evidence=False)
r5 = engine.decide("b5", hard, exitc, thesis, basket_ctx())  # even with HEALTHY evidence/thesis
check("G11.5 hard invalidation -> FULL_CLOSE immediately, even with otherwise-healthy thesis", r5.decision == ExitDecision.FULL_CLOSE)
check("G11.5 hard-triggered flag set", r5.hard_triggered)

# ============================================================
# 6. profit + weakening thesis -> protect profit
# ============================================================
protection_engine = ProfitProtectionEngine()
prot_result = protection_engine.evaluate(basket_pnl=500.0, thesis_health=thesis3, exit_confluence=exitc3)
check("G11.6 profit open + moderate weakening -> a protective recommendation is made (not NONE)",
      prot_result.action.value != "NONE")

# ============================================================
# 7. loss + invalidation -> full exit
# ============================================================
hard_loss = HardExitConditions(hard_invalidation=True, severe_thesis_reversal=False, unacceptable_risk=False,
                                 execution_or_account_problem=False, stale_data_unverifiable=False,
                                 zone_failure_with_strong_opposing_evidence=False)
r7 = engine.decide("b7", hard_loss, exitc4, thesis4, basket_ctx(pnl=-800.0))
check("G11.7 loss + hard invalidation -> FULL_CLOSE", r7.decision == ExitDecision.FULL_CLOSE)

# ============================================================
# 8. adverse noise (single/2-3 adverse ticks) -> NO exit (G9)
# ============================================================
engine_noise = ExitDecisionEngine()
noisy_evidence = EvidenceSnapshot(  # one single conflicting item only, nothing severe
    liquidity_zone_confirmed=True, wall_reliability=0.9, ofi=0.8, queue_imbalance=0.7,
    depth_adjusted_ofi=0.6, flow_net_pressure=0.8, microprice_bias=-0.05,  # tiny flicker
    price_response_confirmed=True, freshness_valid=True, regime_valid=True
)
current_noisy = confluence_engine.evaluate("XAUUSD", TradeDirection.BUY, noisy_evidence)
thesis_noisy = thesis_engine.evaluate("b8", origin_quality, current_noisy)
exitc_noisy = exit_confluence_engine.evaluate(clean_exit_confluence_inputs(thesis_noisy))
decisions = []
for i in range(3):  # 1-3 adverse "ticks"
    r = engine_noise.decide("b8", hard_none(), exitc_noisy, thesis_noisy, basket_ctx())
    decisions.append(r.decision)
check("G11.8 1-3 adverse noise ticks -> NEVER triggers REDUCE/FULL_CLOSE", all(d == ExitDecision.HOLD for d in decisions))

# ============================================================
# 9. liquidity failure -> exit/reduce depending on severity
# ============================================================
liq_fail_inputs = clean_exit_confluence_inputs(thesis, liquidity_fail=True)
exitc_liqfail = exit_confluence_engine.evaluate(liq_fail_inputs)
check("G11.9 liquidity failure -> LiquidityFailure item is HIGH severity, visible in dominantReasons",
      "LiquidityFailure" in exitc_liqfail.dominant_reasons)

# ============================================================
# 10. OFI reversal + Flow reversal together -> stronger exit evidence than either alone
# ============================================================
ofi_only_evidence = EvidenceSnapshot(liquidity_zone_confirmed=True, wall_reliability=0.9, ofi=-0.5,
                                       queue_imbalance=0.7, depth_adjusted_ofi=0.6, flow_net_pressure=0.8,
                                       microprice_bias=0.7, price_response_confirmed=True, freshness_valid=True, regime_valid=True)
current_ofi_only = confluence_engine.evaluate("XAUUSD", TradeDirection.BUY, ofi_only_evidence)
thesis_ofi_only = thesis_engine.evaluate("b10a", origin_quality, current_ofi_only)
exitc_ofi_only = exit_confluence_engine.evaluate(clean_exit_confluence_inputs(thesis_ofi_only))

check("G11.10 OFI+Flow reversal together -> higher exitQuality than OFI reversal alone",
      exitc3.exit_quality > exitc_ofi_only.exit_quality)  # exitc3 has both OFI and Flow reversed, exitc_ofi_only has only OFI

# ============================================================
# 11. position state uncertainty -> safe behavior (treated as a hard condition input, caller decides)
# ============================================================
hard_uncertain = HardExitConditions(hard_invalidation=False, severe_thesis_reversal=False, unacceptable_risk=False,
                                      execution_or_account_problem=True,  # position/account state uncertainty mapped here
                                      stale_data_unverifiable=False, zone_failure_with_strong_opposing_evidence=False)
r11 = engine.decide("b11", hard_uncertain, exitc, thesis, basket_ctx())
check("G11.11 position/account state uncertainty -> safe behavior (FULL_CLOSE, not a guessed HOLD)", r11.decision == ExitDecision.FULL_CLOSE)

# ============================================================
# 12. execution failure -> safe behavior
# ============================================================
hard_exec_fail = HardExitConditions(hard_invalidation=False, severe_thesis_reversal=False, unacceptable_risk=False, execution_or_account_problem=True, stale_data_unverifiable=False, zone_failure_with_strong_opposing_evidence=False)
r12 = engine.decide("b12", hard_exec_fail, exitc, thesis, basket_ctx())
check("G11.12 execution failure -> safe behavior (hard exit, no guessing)", r12.decision == ExitDecision.FULL_CLOSE)

# ============================================================
# 13. reduction updates RiskBudget (exercised via Phase F's RiskBudgetController directly)
# ============================================================
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseF"))
from risk_engine import RiskBudgetController
controller = RiskBudgetController(configured_max_risk_budget=10000.0)
controller.reserve("b13", 3000.0, 50000.0, 1.0, 20000.0, 0)
before = controller.total_allocated()
controller.release_partial("b13", 1000.0)  # simulate a REDUCE releasing part of the risk
after = controller.total_allocated()
check("G11.13 REDUCE -> RiskBudget.remainingRisk correctly restored (partial release)", after == before - 1000.0)

# ============================================================
# 14. full close resets campaign/basket state
# ============================================================
controller.reserve("b14", 2000.0, 50000.0, 1.0, 18000.0, 1 * NS)
check("G11.14a risk reserved before full close", controller.allocated_for("b14") == 2000.0)
controller.release("b14")
check("G11.14b full close releases ALL risk for that basket", controller.allocated_for("b14") == 0.0)
engine.decide("b14_exit_engine", hard_none(), exitc, thesis, basket_ctx())  # just to have tracked state
engine.retire_closed_baskets(set())  # simulate all baskets closed
check("G11.14c ExitDecisionEngine's tracked streak state is cleared for closed baskets", engine.tracked_basket_count() == 0)

print()
print(f"TOTAL: {passed} passed, {failed} failed")
if failed > 0:
    exit(1)
