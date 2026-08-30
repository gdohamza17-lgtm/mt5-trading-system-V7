import os
import sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseD"))
from fusion_engine import MicrostructureFusionEngine, SweepSummary, ReplenishmentLevel
from microstructure_d0_d1_d2 import OfiState, QueueImbalanceState, DepthAdjustedOfi, FlowState, MicropriceState, TickDirection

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


sym = "XAUUSD"

# ============================================================
# Every component stays separate and named -- no rawScore
# ============================================================
engine = MicrostructureFusionEngine(enable_provisional_fusion=False)
ofi = OfiState(sym, 0.81, 40.5, 5_000_000_000, 5, 2.0)
qi = QueueImbalanceState(sym, 0.74, 18.0, 3.0, False, 5)
dao = DepthAdjustedOfi(0.66, 0.8, 40.5, 61.0, False)
flow = FlowState(sym, TickDirection.UP, 0.83, 5, 0, True, 20, 0.9, 0.1, 0.0, False, 3_000_000_000)
mp = MicropriceState(sym, 2400.35, 2400.25, 0.10, 0.02, 0.001, 0.5, 5)

zone = {
    "strength": 0.88, "wall": {"reliabilityScore": 0.91},
    "sweepEvidence": {"outcome": "SUCCESSFUL"},
    "absorptionEvidence": None,
    "replenishmentProfile": {"isPersistent": True, "refillCount": 4},
}

state = engine.fuse(sym, 0, dom_imbalance=0.6, queue_imbalance_state=qi, ofi_state=ofi,
                     depth_adjusted_ofi=dao, flow_state=flow, microprice_state=mp, relevant_zone=zone)

check("fusion: ofi preserved as its own field", state.ofi == 0.81)
check("fusion: queueImbalance preserved separately", state.queue_imbalance == 0.74)
check("fusion: depthAdjustedOfi preserved separately", state.depth_adjusted_ofi == 0.66)
check("fusion: flowNetPressure preserved separately", state.flow_net_pressure == 0.83)
check("fusion: zoneStrength preserved separately", state.zone_strength == 0.88)
check("fusion: wallReliability preserved separately", state.wall_reliability == 0.91)
check("fusion: sweep mapped to CONFIRMED (from SUCCESSFUL outcome)", state.sweep == SweepSummary.CONFIRMED)
check("fusion: absorption is None (no evidence), not zero", state.absorption_confidence is None)
check("fusion: replenishment mapped to HIGH (isPersistent)", state.replenishment == ReplenishmentLevel.HIGH)
check("fusion: no provisional fusion computed unless explicitly enabled", state.provisional_fusion is None)

# ============================================================
# CRITICAL TEST: Flow bullish + OFI bearish must NOT auto-merge into bullish consensus
# ============================================================
ofi_bearish = OfiState(sym, -0.7, -35.0, 5_000_000_000, 5, -2.0)
flow_bullish = FlowState(sym, TickDirection.UP, 0.85, 5, 0, True, 20, 0.9, 0.1, 0.0, False, 3_000_000_000)
state2 = engine.fuse(sym, 0, dom_imbalance=0.0, queue_imbalance_state=qi, ofi_state=ofi_bearish,
                      depth_adjusted_ofi=dao, flow_state=flow_bullish, microprice_state=mp, relevant_zone=None)

check("CONFLICT: ofi stays bearish (-0.7), unaffected by flow", state2.ofi == -0.7)
check("CONFLICT: flowNetPressure stays bullish (+0.85), unaffected by ofi", state2.flow_net_pressure == 0.85)
check("CONFLICT: the two fields disagree in sign -- proves no auto-merge collapsed them",
      (state2.ofi > 0) != (state2.flow_net_pressure > 0))
check("CONFLICT: no forced consensus field exists on MicrostructureFusionState (structural)",
      not hasattr(state2, "consensus") and not hasattr(state2, "agreement"))

# ============================================================
# Provisional fusion: explicit, labeled, auditable
# ============================================================
engine_provisional = MicrostructureFusionEngine(enable_provisional_fusion=True)
state3 = engine_provisional.fuse(sym, 0, dom_imbalance=0.5, queue_imbalance_state=qi, ofi_state=ofi,
                                  depth_adjusted_ofi=dao, flow_state=flow, microprice_state=mp, relevant_zone=zone)
check("provisional: computed when explicitly enabled", state3.provisional_fusion is not None)
check("provisional: isProvisional flag is True", state3.provisional_fusion.is_provisional)
check("provisional: weights are exposed (auditable, not hidden)", len(state3.provisional_fusion.weights) > 0)
check("provisional: componentsUsed lists what was actually available", len(state3.provisional_fusion.components_used) == 8)

# missing evidence (no zone) -> componentsUsed excludes zoneStrength/wallReliability, not zero-filled
state4 = engine_provisional.fuse(sym, 0, dom_imbalance=0.5, queue_imbalance_state=qi, ofi_state=ofi,
                                  depth_adjusted_ofi=dao, flow_state=flow, microprice_state=mp, relevant_zone=None)
check("provisional: missing zone evidence excluded from componentsUsed, not zero-filled",
      "zoneStrength" not in state4.provisional_fusion.components_used and
      "wallReliability" not in state4.provisional_fusion.components_used)
check("provisional: componentsUsed has exactly 6 when zone is absent (8 minus zoneStrength/wallReliability)",
      len(state4.provisional_fusion.components_used) == 6)

print()
print(f"TOTAL: {passed} passed, {failed} failed")
if failed > 0:
    exit(1)
