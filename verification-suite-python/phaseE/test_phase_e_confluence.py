import os
import sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseE"))
from entry_engine import (
    TradeDirection, EvidenceSnapshot, EntryQualityScoreEngine, EntryQualityConfig,
    EvidenceCategory, HardVetoChecker, VetoInputs, VetoReason,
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


# ============================================================
# REAL BUY SCENARIO — matches the prompt's exact worked example
# ============================================================
engine = EntryQualityScoreEngine()
buy_evidence = EvidenceSnapshot(
    liquidity_zone_confirmed=True,
    wall_reliability=0.91,
    ofi=0.81,
    queue_imbalance=0.74,
    depth_adjusted_ofi=0.66,
    sweep_implied_direction=TradeDirection.BUY,  # a FAILED sell-side sweep IMPLIES bullish (the down-move failed) -- this is the implication, not the raw attempted direction
    sweep_outcome="FAILED_UPSIDE_SELL_SWEEP",
    absorption_direction=TradeDirection.BUY,
    absorption_confidence=0.7,
    replenishment_level="HIGH",
    replenishment_direction=TradeDirection.BUY,
    flow_net_pressure=0.83,
    microprice_bias=0.71,
    price_response_confirmed=True,
    freshness_valid=True,
    regime_valid=True,
)
buy_state = engine.evaluate("XAUUSD", TradeDirection.BUY, buy_evidence)

print("=== REAL BUY EXAMPLE ===")
for item in buy_state.items:
    print(f"  {item.name:16s} = {item.direction.value:8s} ({item.category.value})  magnitude={item.magnitude}")
print(f"  confirming={buy_state.confirming_count} conflicting={buy_state.conflicting_count} "
      f"missing={buy_state.missing_count} invalidating={buy_state.invalidating_count}")
print(f"  hasStrongConflict={buy_state.has_strong_conflict}")
print(f"  qualityScore={buy_state.quality_score.score:.3f} minimumEvidenceMet={buy_state.quality_score.minimum_evidence_met}")
print()

check("BUY example: all 13 evidence items present", len(buy_state.items) == 13)
check("BUY example: no missing evidence (fully populated scenario)", buy_state.missing_count == 0)
check("BUY example: zero conflicting items (fully confirming scenario)", buy_state.conflicting_count == 0)
check("BUY example: no strong conflict", not buy_state.has_strong_conflict)
check("BUY example: high quality score", buy_state.quality_score.score > 0.8)
check("BUY example: minimum evidence met", buy_state.quality_score.minimum_evidence_met)

# ============================================================
# REAL SELL SCENARIO — mirrored, with an explicit conflict included
# ============================================================
sell_evidence = EvidenceSnapshot(
    liquidity_zone_confirmed=True,
    wall_reliability=0.85,
    ofi=-0.78,
    queue_imbalance=-0.70,
    depth_adjusted_ofi=-0.60,
    sweep_implied_direction=TradeDirection.SELL,  # a FAILED buy-side sweep IMPLIES bearish -- the implication, not the raw attempted direction
    sweep_outcome="FAILED_DOWNSIDE_BUY_SWEEP",
    absorption_direction=TradeDirection.SELL,
    absorption_confidence=0.65,
    replenishment_level="MODERATE",
    replenishment_direction=TradeDirection.SELL,
    flow_net_pressure=-0.60,
    microprice_bias=0.15,  # CONFLICT: microprice mildly disagrees (bullish) while everything else is bearish
    price_response_confirmed=True,
    freshness_valid=True,
    regime_valid=True,
)
sell_state = engine.evaluate("XAUUSD", TradeDirection.SELL, sell_evidence)

print("=== REAL SELL EXAMPLE (with one deliberate conflict: Microprice) ===")
for item in sell_state.items:
    print(f"  {item.name:16s} = {item.direction.value:8s} ({item.category.value})  magnitude={item.magnitude}")
print(f"  confirming={sell_state.confirming_count} conflicting={sell_state.conflicting_count}")
print(f"  qualityScore={sell_state.quality_score.score:.3f}")
print()

check("SELL example: Microprice flagged as CONFLICTING (visible, not hidden)",
      next(i for i in sell_state.items if i.name == "Microprice").category == EvidenceCategory.CONFLICTING)
check("SELL example: conflictingCount == 1", sell_state.conflicting_count == 1)
check("SELL example: score still high but visibly lower than a zero-conflict case would be",
      sell_state.quality_score.score < buy_state.quality_score.score)

# ============================================================
# E4 -- conflict must be VISIBLE, not just averaged into a similar score:
# 4 bullish confirmations + 1 STRONG bearish contradiction must score
# meaningfully differently than 3 bullish + 0 contradiction.
# ============================================================
strong_conflict_evidence = EvidenceSnapshot(
    ofi=0.7, queue_imbalance=0.7, flow_net_pressure=0.7, microprice_bias=0.7,  # 4 strong bullish confirmations
    depth_adjusted_ofi=-0.9,  # 1 VERY strong bearish contradiction
)
weak_confirm_evidence = EvidenceSnapshot(
    ofi=0.7, queue_imbalance=0.7, flow_net_pressure=0.7,  # 3 bullish confirmations, no contradiction at all
)
s1 = engine.evaluate("XAUUSD", TradeDirection.BUY, strong_conflict_evidence)
s2 = engine.evaluate("XAUUSD", TradeDirection.BUY, weak_confirm_evidence)
check("E4: 4 confirmations + 1 strong contradiction scores LOWER than 3 confirmations + 0 contradiction",
      s1.quality_score.score < s2.quality_score.score)
check("E4: the strong-contradiction case is explicitly flagged", s1.has_strong_conflict)
check("E4: conflict penalty actually applied (< 1.0)", s1.quality_score.conflict_penalty_applied < 1.0)

print(f"\n[Confluence + conflict tests] subtotal: {passed} passed, {failed} failed\n")
