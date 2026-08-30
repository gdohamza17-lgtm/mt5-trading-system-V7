import os
import sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseE"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseG"))
from entry_engine import TradeDirection, EvidenceSnapshot, EntryQualityScoreEngine
from exit_intel import ThesisHealthEngine, ExitConfluenceEngine, ExitConfluenceInputs, ExitDecisionEngine, HardExitConditions, BasketExitContext, ExitDecision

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
engine = ExitDecisionEngine(moderate_streak_for_reduce=3, severe_streak_for_full_close=2)

healthy_evidence = EvidenceSnapshot(liquidity_zone_confirmed=True, wall_reliability=0.9, ofi=0.8, queue_imbalance=0.7,
    depth_adjusted_ofi=0.6, flow_net_pressure=0.8, microprice_bias=0.7, price_response_confirmed=True, freshness_valid=True, regime_valid=True)
origin = confluence_engine.evaluate("XAUUSD", TradeDirection.BUY, healthy_evidence)
origin_quality = origin.quality_score.score

moderate_evidence = EvidenceSnapshot(liquidity_zone_confirmed=True, wall_reliability=0.9, ofi=-0.5,
    queue_imbalance=0.7, depth_adjusted_ofi=0.6, flow_net_pressure=-0.4, microprice_bias=0.6, price_response_confirmed=True, freshness_valid=True, regime_valid=True)

hard = HardExitConditions(False, False, False, False, False, False)
ctx = BasketExitContext(2400.0, 1.0, 100.0, 3.0, 5000.0, 1, True)

# Build the two confluence/thesis/exit states once.
current_healthy = confluence_engine.evaluate("XAUUSD", TradeDirection.BUY, healthy_evidence)
thesis_healthy = thesis_engine.evaluate("b_recover", origin_quality, current_healthy)
exitc_healthy = exit_confluence_engine.evaluate(ExitConfluenceInputs(thesis_healthy, 0.5, 2.0, False, False))

current_moderate = confluence_engine.evaluate("XAUUSD", TradeDirection.BUY, moderate_evidence)
thesis_moderate = thesis_engine.evaluate("b_recover", origin_quality, current_moderate)
exitc_moderate = exit_confluence_engine.evaluate(ExitConfluenceInputs(thesis_moderate, 0.5, 2.0, False, False))

# Sequence: moderate, moderate, HEALTHY (recovery), moderate, moderate -- the
# streak must reset on the healthy tick, so 2+2 non-consecutive moderate
# updates must NOT add up to reach the 3-streak REDUCE threshold.
sequence = [thesis_moderate, thesis_moderate, thesis_healthy, thesis_moderate, thesis_moderate]
confluences = [exitc_moderate, exitc_moderate, exitc_healthy, exitc_moderate, exitc_moderate]

decisions = []
for t, e in zip(sequence, confluences):
    r = engine.decide("b_recover", hard, e, t, ctx)
    decisions.append(r.decision)

check("G9 extra: streak resets on a healthy recovery tick, non-consecutive moderate ticks never trigger REDUCE",
      all(d == ExitDecision.HOLD for d in decisions))

# Now truly sustained (3 in a row, no recovery in between) DOES trigger REDUCE -- contrast case.
engine2 = ExitDecisionEngine(moderate_streak_for_reduce=3, severe_streak_for_full_close=2)
decisions2 = []
for _ in range(3):
    r = engine2.decide("b_sustained", hard, exitc_moderate, thesis_moderate, ctx)
    decisions2.append(r.decision)
check("G9 contrast: genuinely sustained (3 consecutive, no recovery) DOES trigger REDUCE", decisions2[-1] == ExitDecision.REDUCE)

print()
print(f"TOTAL: {passed} passed, {failed} failed")
if failed > 0:
    exit(1)
