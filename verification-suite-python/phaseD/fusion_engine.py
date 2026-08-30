import math
from dataclasses import dataclass
from enum import Enum


class SweepSummary(Enum):
    NONE = "NONE"
    CONFIRMED = "CONFIRMED"
    FAILED = "FAILED"


class ReplenishmentLevel(Enum):
    NONE = "NONE"
    LOW = "LOW"
    MODERATE = "MODERATE"
    HIGH = "HIGH"


@dataclass
class ProvisionalFusionResult:
    value: float
    weights: dict
    components_used: list
    is_provisional: bool = True


@dataclass
class MicrostructureFusionState:
    symbol: str
    now_ns: int
    dom_imbalance: float
    queue_imbalance: float
    ofi: float
    depth_adjusted_ofi: float
    flow_net_pressure: float
    flow_persistence: float
    flow_reversal_detected: bool
    microprice_bias: float
    microprice_velocity: float
    zone_strength: "float | None"
    wall_reliability: "float | None"
    sweep: SweepSummary
    absorption_confidence: "float | None"
    replenishment: ReplenishmentLevel
    provisional_fusion: "ProvisionalFusionResult | None"


def equal_weighting():
    components = ["domImbalance", "queueImbalance", "ofi", "depthAdjustedOfi",
                  "flowNetPressure", "micropriceBias", "zoneStrength", "wallReliability"]
    w = 1.0 / len(components)
    return {c: w for c in components}


class MicrostructureFusionEngine:
    def __init__(self, enable_provisional_fusion=False, weights=None):
        self.enable_provisional_fusion = enable_provisional_fusion
        self.weights = weights or equal_weighting()

    def fuse(self, symbol, now_ns, dom_imbalance, queue_imbalance_state, ofi_state, depth_adjusted_ofi,
              flow_state, microprice_state, relevant_zone=None):
        microprice_bias = self._compute_microprice_bias(microprice_state)

        sweep_outcome = None
        zone_strength = None
        wall_reliability = None
        absorption_confidence = None
        replenishment = ReplenishmentLevel.NONE

        if relevant_zone is not None:
            zone_strength = relevant_zone.get("strength")
            wall = relevant_zone.get("wall")
            wall_reliability = wall.get("reliabilityScore") if wall else None
            sweep_ev = relevant_zone.get("sweepEvidence")
            if sweep_ev:
                sweep_outcome = sweep_ev.get("outcome")
            absorption_ev = relevant_zone.get("absorptionEvidence")
            if absorption_ev:
                absorption_confidence = absorption_ev.get("confidence")
            profile = relevant_zone.get("replenishmentProfile")
            if profile:
                if profile.get("isPersistent"):
                    replenishment = ReplenishmentLevel.HIGH
                elif profile.get("refillCount", 0) >= 2:
                    replenishment = ReplenishmentLevel.MODERATE
                elif profile.get("refillCount", 0) >= 1:
                    replenishment = ReplenishmentLevel.LOW

        sweep_summary = SweepSummary.NONE
        if sweep_outcome == "SUCCESSFUL":
            sweep_summary = SweepSummary.CONFIRMED
        elif sweep_outcome == "FAILED":
            sweep_summary = SweepSummary.FAILED

        components = {
            "domImbalance": dom_imbalance,
            "queueImbalance": queue_imbalance_state.queue_imbalance,
            "ofi": ofi_state.ofi,
            "depthAdjustedOfi": depth_adjusted_ofi.value,
            "flowNetPressure": flow_state.net_pressure,
            "micropriceBias": microprice_bias,
            "zoneStrength": zone_strength,
            "wallReliability": wall_reliability,
        }

        provisional = self._compute_provisional(components) if self.enable_provisional_fusion else None

        return MicrostructureFusionState(
            symbol=symbol, now_ns=now_ns,
            dom_imbalance=dom_imbalance, queue_imbalance=queue_imbalance_state.queue_imbalance,
            ofi=ofi_state.ofi, depth_adjusted_ofi=depth_adjusted_ofi.value,
            flow_net_pressure=flow_state.net_pressure, flow_persistence=flow_state.persistence_score,
            flow_reversal_detected=flow_state.reversal_detected,
            microprice_bias=microprice_bias, microprice_velocity=microprice_state.velocity,
            zone_strength=zone_strength, wall_reliability=wall_reliability,
            sweep=sweep_summary, absorption_confidence=absorption_confidence,
            replenishment=replenishment, provisional_fusion=provisional
        )

    def _compute_microprice_bias(self, microprice_state):
        half_spread = max(microprice_state.spread / 2.0, 1e-9)
        return max(-1.0, min(1.0, math.tanh(microprice_state.deviation_from_midpoint / half_spread)))

    def _compute_provisional(self, components):
        available = {k: v for k, v in components.items() if v is not None}
        if not available:
            return ProvisionalFusionResult(0.0, self.weights, [])
        available_weight_sum = sum(self.weights.get(k, 0.0) for k in available)
        if available_weight_sum <= 0.0:
            return ProvisionalFusionResult(0.0, self.weights, list(available.keys()))
        weighted_sum = sum(self.weights.get(k, 0.0) * v for k, v in available.items())
        value = max(-1.0, min(1.0, weighted_sum / available_weight_sum))
        return ProvisionalFusionResult(value=value, weights=self.weights, components_used=list(available.keys()))
