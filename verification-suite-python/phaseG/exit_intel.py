import os
"""
Faithful port of Phase G Kotlin sources. Same caveat as every phase since
A: no javac/kotlinc/network in this sandbox. JVM/Kotlin performance
verification remains PENDING.
"""
import sys
from dataclasses import dataclass, field
from enum import IntEnum, Enum

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseE"))
from entry_engine import EvidenceCategory, EntryConfluenceState


# ============================================================
# G1/G2 -- ThesisHealthEngine
# ============================================================

class DegradationSeverity(IntEnum):
    NONE = 0
    MILD = 1
    MODERATE = 2
    SEVERE = 3


@dataclass
class DegradationSignal:
    name: str
    severity: DegradationSeverity
    detail: str


@dataclass
class ThesisHealthResult:
    basket_id: str
    thesis_health: float
    entry_quality_at_origin: float
    health_delta: float
    signals: list
    overall_severity: DegradationSeverity
    current_confluence: EntryConfluenceState


class ThesisHealthEngine:
    LOW_CONFIRMING_THRESHOLD = 3

    def evaluate(self, basket_id, entry_quality_at_origin, current_confluence: EntryConfluenceState):
        thesis_health = current_confluence.quality_score.score
        delta = thesis_health - entry_quality_at_origin
        signals = self._build_signals(current_confluence, delta)
        overall_severity = max((s.severity for s in signals), default=DegradationSeverity.NONE)
        return ThesisHealthResult(basket_id, thesis_health, entry_quality_at_origin, delta, signals, overall_severity, current_confluence)

    def _build_signals(self, confluence, delta):
        signals = []
        if -0.20 <= delta < -0.05:
            signals.append(DegradationSignal("gradual_weakening", DegradationSeverity.MILD, f"quality dropped by {-delta:.2f} from origin"))
        if delta < -0.20:
            signals.append(DegradationSignal("sudden_reversal", DegradationSeverity.SEVERE, f"quality dropped sharply by {-delta:.2f} from origin"))
        if confluence.confirming_count < self.LOW_CONFIRMING_THRESHOLD:
            signals.append(DegradationSignal("loss_of_confirming_evidence", DegradationSeverity.MODERATE, f"only {confluence.confirming_count} confirming items remain"))
        if confluence.has_strong_conflict:
            signals.append(DegradationSignal("strong_contradictory_evidence", DegradationSeverity.SEVERE, f"hasStrongConflict=true, conflicting={confluence.conflicting_count}"))

        by_name = {i.name: i for i in confluence.items}
        if "Flow" in by_name and by_name["Flow"].category == EvidenceCategory.CONFLICTING:
            signals.append(DegradationSignal("flow_decay_or_reversal", DegradationSeverity.MODERATE, by_name["Flow"].detail))
        if "OFI" in by_name and by_name["OFI"].category == EvidenceCategory.CONFLICTING:
            signals.append(DegradationSignal("ofi_reversal", DegradationSeverity.MODERATE, by_name["OFI"].detail))
        if "Microprice" in by_name and by_name["Microprice"].category == EvidenceCategory.CONFLICTING:
            signals.append(DegradationSignal("microprice_reversal", DegradationSeverity.MILD, by_name["Microprice"].detail))
        if "Absorption" in by_name and by_name["Absorption"].category == EvidenceCategory.CONFLICTING:
            signals.append(DegradationSignal("adverse_absorption", DegradationSeverity.MODERATE, by_name["Absorption"].detail))
        if "LiquidityZone" in by_name and by_name["LiquidityZone"].category != EvidenceCategory.CONFIRMING:
            signals.append(DegradationSignal("loss_of_zone_support", DegradationSeverity.MODERATE, by_name["LiquidityZone"].detail))
        if "WallReliability" in by_name and by_name["WallReliability"].category == EvidenceCategory.MISSING:
            signals.append(DegradationSignal("liquidity_deterioration", DegradationSeverity.MILD, "wall no longer classified as reliable"))

        return signals


# ============================================================
# G3 -- ExitConfluenceEngine
# ============================================================

class ExitEvidenceSeverity(IntEnum):
    OK = 0
    LOW = 1
    MEDIUM = 2
    HIGH = 3


@dataclass
class ExitEvidenceItem:
    name: str
    severity: ExitEvidenceSeverity
    detail: str


@dataclass
class ExitConfluenceState:
    basket_id: str
    items: list
    exit_quality: float
    dominant_reasons: list


@dataclass
class ExitConfluenceInputs:
    thesis_health_result: ThesisHealthResult
    current_spread: float
    max_acceptable_spread: float
    liquidity_failure_detected: bool
    stale_data: bool


_NAME_MAP = {
    "ofi_reversal": "OFIReversal", "flow_decay_or_reversal": "FlowDecay",
    "microprice_reversal": "MicropriceReversal", "adverse_absorption": "AdverseAbsorption",
    "loss_of_zone_support": "ZoneSupport", "sudden_reversal": "SuddenReversal",
    "gradual_weakening": "GradualWeakening", "strong_contradictory_evidence": "ContradictoryEvidence",
    "loss_of_confirming_evidence": "ConfirmingEvidenceLoss", "liquidity_deterioration": "LiquidityDeterioration",
}
_SEV_MAP = {
    DegradationSeverity.NONE: ExitEvidenceSeverity.OK, DegradationSeverity.MILD: ExitEvidenceSeverity.LOW,
    DegradationSeverity.MODERATE: ExitEvidenceSeverity.MEDIUM, DegradationSeverity.SEVERE: ExitEvidenceSeverity.HIGH,
}
_SEV_VALUE = {ExitEvidenceSeverity.OK: 0.0, ExitEvidenceSeverity.LOW: 0.3, ExitEvidenceSeverity.MEDIUM: 0.6, ExitEvidenceSeverity.HIGH: 1.0}


class ExitConfluenceEngine:
    def evaluate(self, inputs: ExitConfluenceInputs):
        items = []
        for signal in inputs.thesis_health_result.signals:
            items.append(ExitEvidenceItem(_NAME_MAP.get(signal.name, signal.name), _SEV_MAP[signal.severity], signal.detail))

        items.append(ExitEvidenceItem("Spread",
            ExitEvidenceSeverity.HIGH if inputs.current_spread > inputs.max_acceptable_spread else ExitEvidenceSeverity.OK,
            f"spread={inputs.current_spread}, max={inputs.max_acceptable_spread}"))
        items.append(ExitEvidenceItem("LiquidityFailure",
            ExitEvidenceSeverity.HIGH if inputs.liquidity_failure_detected else ExitEvidenceSeverity.OK,
            "supporting zone failed" if inputs.liquidity_failure_detected else "zone structure intact"))
        items.append(ExitEvidenceItem("StaleData",
            ExitEvidenceSeverity.HIGH if inputs.stale_data else ExitEvidenceSeverity.OK,
            "market data considered stale" if inputs.stale_data else "data fresh"))

        exit_quality = sum(_SEV_VALUE[i.severity] for i in items) / len(items) if items else 0.0
        dominant = [i.name for i in items if i.severity == ExitEvidenceSeverity.HIGH]

        return ExitConfluenceState(inputs.thesis_health_result.basket_id, items, exit_quality, dominant)


# ============================================================
# G4/G8 -- Partial close + Profit protection
# ============================================================

@dataclass
class PartialCloseConfig:
    min_fraction: float = 0.2
    max_fraction: float = 0.75
    exit_quality_weight: float = 0.6
    thesis_weakness_weight: float = 0.4


@dataclass
class PartialCloseDecision:
    fraction: float
    remaining_risk_fraction: float
    remaining_exposure_fraction: float
    remaining_thesis_quality: float
    is_provisional: bool = True


class PartialCloseCalculator:
    def __init__(self, config=None):
        self.config = config or PartialCloseConfig()

    def compute(self, thesis_health, exit_quality):
        c = self.config
        thesis_weakness = 1.0 - min(1.0, max(0.0, thesis_health))
        raw = min(1.0, max(0.0, exit_quality)) * c.exit_quality_weight + thesis_weakness * c.thesis_weakness_weight
        fraction = min(c.max_fraction, max(c.min_fraction, raw))
        return PartialCloseDecision(fraction, 1.0 - fraction, 1.0 - fraction, thesis_health)


class ProfitProtectionAction(Enum):
    NONE = "NONE"
    RECOMMEND_PARTIAL_LOCK = "RECOMMEND_PARTIAL_LOCK"
    RECOMMEND_FULL_LOCK = "RECOMMEND_FULL_LOCK"


@dataclass
class ProfitProtectionConfig:
    partial_lock_exit_quality_threshold: float = 0.4
    full_lock_exit_quality_threshold: float = 0.7


@dataclass
class ProfitProtectionResult:
    action: ProfitProtectionAction
    reason: str
    suggested_lock_fraction: float


class ProfitProtectionEngine:
    def __init__(self, config=None):
        self.config = config or ProfitProtectionConfig()

    def evaluate(self, basket_pnl, thesis_health: ThesisHealthResult, exit_confluence: ExitConfluenceState, partial_close_calculator=None):
        pcc = partial_close_calculator or PartialCloseCalculator()
        if basket_pnl <= 0.0:
            return ProfitProtectionResult(ProfitProtectionAction.NONE, "no open profit to protect", 0.0)

        if thesis_health.overall_severity == DegradationSeverity.SEVERE or exit_confluence.exit_quality >= self.config.full_lock_exit_quality_threshold:
            return ProfitProtectionResult(ProfitProtectionAction.RECOMMEND_FULL_LOCK,
                f"profit open ({basket_pnl}) and evidence deteriorated severely -- protect rather than risk full reversal", 1.0)

        if thesis_health.overall_severity == DegradationSeverity.MODERATE or exit_confluence.exit_quality >= self.config.partial_lock_exit_quality_threshold:
            decision = pcc.compute(thesis_health.thesis_health, exit_confluence.exit_quality)
            return ProfitProtectionResult(ProfitProtectionAction.RECOMMEND_PARTIAL_LOCK,
                "profit open and evidence weakening -- lock part of the gain, not the whole position", decision.fraction)

        return ProfitProtectionResult(ProfitProtectionAction.NONE, "profit open, evidence still healthy", 0.0)


# ============================================================
# G5/G6/G7/G9 -- ExitDecisionEngine
# ============================================================

@dataclass
class HardExitConditions:
    hard_invalidation: bool
    severe_thesis_reversal: bool
    unacceptable_risk: bool
    execution_or_account_problem: bool
    stale_data_unverifiable: bool
    zone_failure_with_strong_opposing_evidence: bool

    def triggered_reasons(self):
        reasons = []
        if self.hard_invalidation: reasons.append("hard_invalidation")
        if self.severe_thesis_reversal: reasons.append("severe_thesis_reversal")
        if self.unacceptable_risk: reasons.append("unacceptable_risk")
        if self.execution_or_account_problem: reasons.append("execution_or_account_problem")
        if self.stale_data_unverifiable: reasons.append("stale_data_unverifiable")
        if self.zone_failure_with_strong_opposing_evidence: reasons.append("zone_failure_with_strong_opposing_evidence")
        return reasons

    def any_triggered(self):
        return len(self.triggered_reasons()) > 0


@dataclass
class BasketExitContext:
    average_price: float
    total_volume: float
    basket_pnl: float
    current_risk_percent: float
    remaining_risk_budget: float
    layer_count: int
    current_execution_feasible: bool


class ExitDecision(Enum):
    HOLD = "HOLD"
    REDUCE = "REDUCE"
    FULL_CLOSE = "FULL_CLOSE"


@dataclass
class ExitDecisionResult:
    decision: ExitDecision
    reasons: list
    hard_triggered: bool
    exit_confluence: ExitConfluenceState
    consecutive_moderate_or_worse: int
    consecutive_severe: int


class _Streaks:
    def __init__(self):
        self.moderate_or_worse = 0
        self.severe = 0


class ExitDecisionEngine:
    def __init__(self, moderate_streak_for_reduce=3, severe_streak_for_full_close=2):
        self.moderate_streak_for_reduce = moderate_streak_for_reduce
        self.severe_streak_for_full_close = severe_streak_for_full_close
        self._streaks = {}

    def decide(self, basket_id, hard_conditions: HardExitConditions, exit_confluence: ExitConfluenceState, thesis_health: ThesisHealthResult, basket_context: BasketExitContext):
        if hard_conditions.any_triggered():
            self._streaks.pop(basket_id, None)
            return ExitDecisionResult(ExitDecision.FULL_CLOSE, hard_conditions.triggered_reasons(), True, exit_confluence, 0, 0)

        streaks = self._streaks.setdefault(basket_id, _Streaks())
        severity = thesis_health.overall_severity

        streaks.moderate_or_worse = streaks.moderate_or_worse + 1 if severity >= DegradationSeverity.MODERATE else 0
        streaks.severe = streaks.severe + 1 if severity == DegradationSeverity.SEVERE else 0

        if streaks.severe >= self.severe_streak_for_full_close:
            decision = ExitDecision.FULL_CLOSE
        elif streaks.moderate_or_worse >= self.moderate_streak_for_reduce:
            decision = ExitDecision.REDUCE
        else:
            decision = ExitDecision.HOLD

        if decision == ExitDecision.FULL_CLOSE:
            self._streaks.pop(basket_id, None)

        if decision == ExitDecision.FULL_CLOSE:
            reasons = [f"severe degradation sustained for {streaks.severe} consecutive updates"] + exit_confluence.dominant_reasons
        elif decision == ExitDecision.REDUCE:
            reasons = [f"moderate-or-worse degradation sustained for {streaks.moderate_or_worse} consecutive updates"] + exit_confluence.dominant_reasons
        else:
            reasons = [f"no sustained degradation (current streak: moderate={streaks.moderate_or_worse}, severe={streaks.severe})"]

        return ExitDecisionResult(decision, reasons, False, exit_confluence, streaks.moderate_or_worse, streaks.severe)

    def retire_closed_baskets(self, still_open_basket_ids):
        for k in list(self._streaks.keys()):
            if k not in still_open_basket_ids:
                del self._streaks[k]

    def tracked_basket_count(self):
        return len(self._streaks)
