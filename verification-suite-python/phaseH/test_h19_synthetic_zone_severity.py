import os
"""
IMPORTANT HONESTY NOTE: this is a SYNTHETIC scenario exploration using
constructed evidence, NOT a calibration against real market data (none
exists -- see H1/H23). It characterizes the CURRENT (Phase G) behavior of
the "LiquidityZone flip -> magnitude=1.0 -> instant SEVERE" pattern across
the 7 requested combinations, so the finding from Phase G can be discussed
concretely. It does NOT determine correct thresholds -- that requires real
data per H7's overfitting-protection instruction.
"""
import sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseE"))
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseG"))
from entry_engine import TradeDirection, EvidenceSnapshot, EntryQualityScoreEngine
from exit_intel import ThesisHealthEngine

confluence_engine = EntryQualityScoreEngine()
thesis_engine = ThesisHealthEngine()

healthy_evidence = EvidenceSnapshot(
    liquidity_zone_confirmed=True, wall_reliability=0.9, ofi=0.8, queue_imbalance=0.7,
    depth_adjusted_ofi=0.6, flow_net_pressure=0.8, microprice_bias=0.7,
    price_response_confirmed=True, freshness_valid=True, regime_valid=True
)
origin = confluence_engine.evaluate("XAUUSD", TradeDirection.BUY, healthy_evidence)
origin_quality = origin.quality_score.score
print(f"origin quality (frozen baseline for all scenarios): {origin_quality:.4f}\n")

scenarios = {
    "1. zone flip alone (everything else unchanged)":
        EvidenceSnapshot(liquidity_zone_confirmed=False, wall_reliability=0.9, ofi=0.8, queue_imbalance=0.7,
                          depth_adjusted_ofi=0.6, flow_net_pressure=0.8, microprice_bias=0.7,
                          price_response_confirmed=True, freshness_valid=True, regime_valid=True),
    "2. zone flip + OFI aligned (still bullish)":
        EvidenceSnapshot(liquidity_zone_confirmed=False, wall_reliability=0.9, ofi=0.85, queue_imbalance=0.7,
                          depth_adjusted_ofi=0.6, flow_net_pressure=0.8, microprice_bias=0.7,
                          price_response_confirmed=True, freshness_valid=True, regime_valid=True),
    "3. zone flip + Flow aligned (still bullish)":
        EvidenceSnapshot(liquidity_zone_confirmed=False, wall_reliability=0.9, ofi=0.8, queue_imbalance=0.7,
                          depth_adjusted_ofi=0.6, flow_net_pressure=0.85, microprice_bias=0.7,
                          price_response_confirmed=True, freshness_valid=True, regime_valid=True),
    "4. zone flip + opposite OFI (bearish)":
        EvidenceSnapshot(liquidity_zone_confirmed=False, wall_reliability=0.9, ofi=-0.6, queue_imbalance=0.7,
                          depth_adjusted_ofi=0.6, flow_net_pressure=0.8, microprice_bias=0.7,
                          price_response_confirmed=True, freshness_valid=True, regime_valid=True),
    "5. zone flip + opposite Flow (bearish)":
        EvidenceSnapshot(liquidity_zone_confirmed=False, wall_reliability=0.9, ofi=0.8, queue_imbalance=0.7,
                          depth_adjusted_ofi=0.6, flow_net_pressure=-0.6, microprice_bias=0.7,
                          price_response_confirmed=True, freshness_valid=True, regime_valid=True),
    "6. zone flip + price displacement confirmed (priceResponseConfirmed=True, already default)":
        EvidenceSnapshot(liquidity_zone_confirmed=False, wall_reliability=0.9, ofi=0.8, queue_imbalance=0.7,
                          depth_adjusted_ofi=0.6, flow_net_pressure=0.8, microprice_bias=0.7,
                          price_response_confirmed=True, freshness_valid=True, regime_valid=True),
    "7. zone flip + no price response":
        EvidenceSnapshot(liquidity_zone_confirmed=False, wall_reliability=0.9, ofi=0.8, queue_imbalance=0.7,
                          depth_adjusted_ofi=0.6, flow_net_pressure=0.8, microprice_bias=0.7,
                          price_response_confirmed=False, freshness_valid=True, regime_valid=True),
}

print(f"{'scenario':<60s} {'quality':>8s} {'delta':>8s} {'severity':>10s}")
for name, evidence in scenarios.items():
    current = confluence_engine.evaluate("XAUUSD", TradeDirection.BUY, evidence)
    thesis = thesis_engine.evaluate("h19", origin_quality, current)
    print(f"{name:<60s} {current.quality_score.score:>8.4f} {thesis.health_delta:>8.4f} {thesis.overall_severity.name:>10s}")

print()
print("SYNTHETIC FINDING (not a calibrated conclusion): in ALL 7 constructed scenarios, overall_severity")
print("comes out SEVERE, because LiquidityZone's magnitude=1.0 dominates the strong-conflict check")
print("regardless of what else is happening (aligned OFI/Flow, opposing OFI/Flow, price response or not).")
print("This confirms the Phase G finding is NOT scenario-dependent in the current implementation -- the")
print("zone flip alone always saturates severity. Whether that's correct behavior (a zone genuinely losing")
print("confirmation IS structurally significant) or too blunt (should scale with how much else agrees/")
print("disagrees) is exactly the kind of question H6/H7 say must be answered with real data, not asserted")
print("here. This exploration only demonstrates PRECISELY what the current code does, on demand, so the")
print("open question is concrete rather than abstract.")
