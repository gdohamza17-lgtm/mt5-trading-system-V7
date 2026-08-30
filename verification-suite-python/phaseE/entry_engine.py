"""
Faithful port of Phase E Kotlin sources. Same caveat as A/B/C/D: no
javac/kotlinc/network in this sandbox. JVM/Kotlin performance verification
remains PENDING.
"""
import math
from dataclasses import dataclass, field
from enum import Enum


class TradeDirection(Enum):
    BUY = "BUY"
    SELL = "SELL"


class EvidenceDirection(Enum):
    BULLISH = "BULLISH"
    BEARISH = "BEARISH"
    NEUTRAL = "NEUTRAL"
    MISSING = "MISSING"


class EvidenceCategory(Enum):
    CONFIRMING = "CONFIRMING"
    CONFLICTING = "CONFLICTING"
    MISSING = "MISSING"
    INVALIDATING = "INVALIDATING"


@dataclass
class EvidenceItem:
    name: str
    direction: EvidenceDirection
    category: EvidenceCategory
    magnitude: float
    detail: str


@dataclass
class EvidenceSnapshot:
    liquidity_zone_confirmed: "bool | None" = None
    wall_reliability: "float | None" = None
    ofi: "float | None" = None
    queue_imbalance: "float | None" = None
    depth_adjusted_ofi: "float | None" = None
    sweep_implied_direction: "TradeDirection | None" = None  # already-implied direction, NOT the raw attempted sweep direction -- see Kotlin kdoc
    sweep_outcome: "str | None" = None
    absorption_direction: "TradeDirection | None" = None
    absorption_confidence: "float | None" = None
    replenishment_level: "str | None" = None
    replenishment_direction: "TradeDirection | None" = None
    flow_net_pressure: "float | None" = None
    microprice_bias: "float | None" = None
    price_response_confirmed: "bool | None" = None
    freshness_valid: "bool | None" = None
    regime_valid: "bool | None" = None


def default_weights():
    names = ["LiquidityZone", "WallReliability", "OFI", "QueueImbalance", "DepthAdjustedOFI",
              "Sweep", "Absorption", "Replenishment", "Flow", "Microprice",
              "PriceResponse", "Freshness", "Regime"]
    w = 1.0 / len(names)
    return {n: w for n in names}


@dataclass
class EntryQualityConfig:
    weights: dict = field(default_factory=default_weights)
    strong_conflict_threshold: float = 0.6
    minimum_confirming_evidence: int = 4
    strong_conflict_penalty_per_item: float = 0.35


@dataclass
class EntryQualityScoreResult:
    score: float
    breakdown: dict
    conflict_penalty_applied: float
    minimum_evidence_met: bool
    components_used: list
    is_provisional: bool = True


@dataclass
class EntryConfluenceState:
    symbol: str
    direction: TradeDirection
    items: list
    confirming_count: int
    conflicting_count: int
    missing_count: int
    invalidating_count: int
    has_strong_conflict: bool
    quality_score: EntryQualityScoreResult


class EntryQualityScoreEngine:
    def __init__(self, config=None):
        self.config = config or EntryQualityConfig()

    def evaluate(self, symbol, direction, e: EvidenceSnapshot):
        items = self._build_items(direction, e)
        confirming = sum(1 for i in items if i.category == EvidenceCategory.CONFIRMING)
        conflicting = sum(1 for i in items if i.category == EvidenceCategory.CONFLICTING)
        missing = sum(1 for i in items if i.category == EvidenceCategory.MISSING)
        invalidating = sum(1 for i in items if i.category == EvidenceCategory.INVALIDATING)
        has_strong_conflict = any(i.category == EvidenceCategory.CONFLICTING and abs(i.magnitude) >= self.config.strong_conflict_threshold for i in items)

        score = self._compute_score(items, confirming)

        return EntryConfluenceState(symbol, direction, items, confirming, conflicting, missing, invalidating, has_strong_conflict, score)

    def _classify_signed(self, name, value, direction_sign, detail):
        if value is None:
            return EvidenceItem(name, EvidenceDirection.MISSING, EvidenceCategory.MISSING, 0.0, detail)
        evidence_dir = EvidenceDirection.BULLISH if value > 0 else (EvidenceDirection.BEARISH if value < 0 else EvidenceDirection.NEUTRAL)
        if value == 0.0:
            return EvidenceItem(name, evidence_dir, EvidenceCategory.MISSING, 0.0, detail)
        agrees = math.copysign(1.0, value) == direction_sign
        category = EvidenceCategory.CONFIRMING if agrees else EvidenceCategory.CONFLICTING
        return EvidenceItem(name, evidence_dir, category, value, detail)

    def _classify_directional(self, name, implied_direction, opportunity_direction, detail, magnitude=None):
        if implied_direction is None:
            return EvidenceItem(name, EvidenceDirection.MISSING, EvidenceCategory.MISSING, 0.0, detail)
        evidence_dir = EvidenceDirection.BULLISH if implied_direction == TradeDirection.BUY else EvidenceDirection.BEARISH
        category = EvidenceCategory.CONFIRMING if implied_direction == opportunity_direction else EvidenceCategory.CONFLICTING
        return EvidenceItem(name, evidence_dir, category, magnitude if magnitude is not None else 1.0, detail)

    def _classify_boolean(self, name, value, detail):
        if value is None:
            return EvidenceItem(name, EvidenceDirection.MISSING, EvidenceCategory.MISSING, 0.0, detail)
        category = EvidenceCategory.CONFIRMING if value else EvidenceCategory.INVALIDATING
        return EvidenceItem(name, EvidenceDirection.NEUTRAL, category, 1.0 if value else -1.0, detail)

    def _build_items(self, direction, e: EvidenceSnapshot):
        sign = 1.0 if direction == TradeDirection.BUY else -1.0
        items = []

        if e.liquidity_zone_confirmed is None:
            items.append(EvidenceItem("LiquidityZone", EvidenceDirection.MISSING, EvidenceCategory.MISSING, 0.0, "no relevant zone"))
        else:
            cat = EvidenceCategory.CONFIRMING if e.liquidity_zone_confirmed else EvidenceCategory.CONFLICTING
            items.append(EvidenceItem("LiquidityZone", EvidenceDirection.NEUTRAL, cat, 1.0 if e.liquidity_zone_confirmed else 1.0, "zone confirms" if e.liquidity_zone_confirmed else "zone does not confirm"))

        if e.wall_reliability is None:
            items.append(EvidenceItem("WallReliability", EvidenceDirection.MISSING, EvidenceCategory.MISSING, 0.0, "no wall classified"))
        else:
            cat = EvidenceCategory.CONFIRMING if e.wall_reliability >= 0.5 else EvidenceCategory.MISSING
            items.append(EvidenceItem("WallReliability", EvidenceDirection.NEUTRAL, cat, e.wall_reliability, "wall reliability score"))

        items.append(self._classify_signed("OFI", e.ofi, sign, "order flow imbalance"))
        items.append(self._classify_signed("QueueImbalance", e.queue_imbalance, sign, "queue imbalance"))
        items.append(self._classify_signed("DepthAdjustedOFI", e.depth_adjusted_ofi, sign, "depth-adjusted OFI"))
        items.append(self._classify_signed("Flow", e.flow_net_pressure, sign, "flow pressure"))
        items.append(self._classify_signed("Microprice", e.microprice_bias, sign, "microprice bias"))

        items.append(self._classify_directional("Sweep", e.sweep_implied_direction, direction, e.sweep_outcome or "no sweep evidence"))
        items.append(self._classify_directional("Absorption", e.absorption_direction, direction,
                                                   f"confidence={e.absorption_confidence}" if e.absorption_confidence else "no absorption evidence",
                                                   magnitude=e.absorption_confidence))
        items.append(self._classify_directional("Replenishment", e.replenishment_direction, direction, e.replenishment_level or "no replenishment evidence"))

        items.append(self._classify_boolean("PriceResponse", e.price_response_confirmed, "price reacted as implied"))
        items.append(self._classify_boolean("Freshness", e.freshness_valid, "market data freshness"))
        items.append(self._classify_boolean("Regime", e.regime_valid, "market regime permits entry"))

        return items

    def _compute_score(self, items, confirming_count):
        available = [i for i in items if i.category != EvidenceCategory.MISSING]
        if not available:
            return EntryQualityScoreResult(0.0, {}, 1.0, False, [])

        available_weight_sum = sum(self.config.weights.get(i.name, 0.0) for i in available)
        breakdown = {}
        weighted_sum = 0.0
        for item in available:
            w = self.config.weights.get(item.name, 0.0)
            if item.category == EvidenceCategory.CONFIRMING:
                contribution = abs(item.magnitude)
            elif item.category == EvidenceCategory.CONFLICTING:
                contribution = -abs(item.magnitude)
            elif item.category == EvidenceCategory.INVALIDATING:
                contribution = -1.0
            else:
                contribution = 0.0
            breakdown[item.name] = w * contribution
            weighted_sum += w * contribution

        raw_score = (weighted_sum / available_weight_sum) if available_weight_sum > 0 else 0.0
        normalized = min(1.0, max(0.0, (raw_score + 1.0) / 2.0))

        strong_conflict_count = sum(1 for i in items if i.category == EvidenceCategory.CONFLICTING and abs(i.magnitude) >= self.config.strong_conflict_threshold)
        conflict_penalty = min(1.0, max(0.0, (1.0 - self.config.strong_conflict_penalty_per_item) ** strong_conflict_count))
        final_score = min(1.0, max(0.0, normalized * conflict_penalty))

        minimum_evidence_met = confirming_count >= self.config.minimum_confirming_evidence

        return EntryQualityScoreResult(final_score, breakdown, conflict_penalty, minimum_evidence_met, [i.name for i in available])


# ============================================================
# E6 -- Hard Vetoes
# ============================================================

class VetoReason(Enum):
    STALE_MARKET_DATA = "STALE_MARKET_DATA"
    INVALID_DEPTH_STATE = "INVALID_DEPTH_STATE"
    INVALID_ZONE = "INVALID_ZONE"
    SEVERE_SPREAD_DETERIORATION = "SEVERE_SPREAD_DETERIORATION"
    INSUFFICIENT_LIQUIDITY = "INSUFFICIENT_LIQUIDITY"
    INVALID_CONTRACT_SPECS = "INVALID_CONTRACT_SPECS"
    RISK_GATE_FAILURE = "RISK_GATE_FAILURE"
    SEVERE_CONTRADICTORY_EVIDENCE = "SEVERE_CONTRADICTORY_EVIDENCE"
    OPPORTUNITY_EXPIRED = "OPPORTUNITY_EXPIRED"
    EXECUTION_NOT_FEASIBLE = "EXECUTION_NOT_FEASIBLE"


@dataclass
class VetoInputs:
    market_data_fresh: bool
    depth_state_valid: bool
    zone_valid: bool
    current_spread: float
    max_acceptable_spread: float
    available_liquidity: float
    minimum_required_liquidity: float
    contract_specs_valid: bool
    risk_gate_passed: bool
    confluence: EntryConfluenceState
    opportunity_expired: bool
    execution_feasible: bool


@dataclass
class VetoCheckResult:
    vetoed: bool
    reasons: list


class HardVetoChecker:
    SEVERE_CONTRADICTION_MIN_COUNT = 3

    def check(self, inputs: VetoInputs):
        reasons = []
        if not inputs.market_data_fresh: reasons.append(VetoReason.STALE_MARKET_DATA)
        if not inputs.depth_state_valid: reasons.append(VetoReason.INVALID_DEPTH_STATE)
        if not inputs.zone_valid: reasons.append(VetoReason.INVALID_ZONE)
        if inputs.current_spread > inputs.max_acceptable_spread: reasons.append(VetoReason.SEVERE_SPREAD_DETERIORATION)
        if inputs.available_liquidity < inputs.minimum_required_liquidity: reasons.append(VetoReason.INSUFFICIENT_LIQUIDITY)
        if not inputs.contract_specs_valid: reasons.append(VetoReason.INVALID_CONTRACT_SPECS)
        if not inputs.risk_gate_passed: reasons.append(VetoReason.RISK_GATE_FAILURE)
        if inputs.confluence.has_strong_conflict and inputs.confluence.conflicting_count >= self.SEVERE_CONTRADICTION_MIN_COUNT:
            reasons.append(VetoReason.SEVERE_CONTRADICTORY_EVIDENCE)
        if inputs.opportunity_expired: reasons.append(VetoReason.OPPORTUNITY_EXPIRED)
        if not inputs.execution_feasible: reasons.append(VetoReason.EXECUTION_NOT_FEASIBLE)
        return VetoCheckResult(vetoed=len(reasons) > 0, reasons=reasons)


# ============================================================
# E7/E8 -- Entry timing state machine
# ============================================================

class TriggerState(Enum):
    ZONE_DETECTED = "ZONE_DETECTED"
    WAITING_FOR_TRIGGER = "WAITING_FOR_TRIGGER"
    TRIGGERED = "TRIGGERED"
    EXECUTE = "EXECUTE"
    CANCELLED = "CANCELLED"
    EXPIRED = "EXPIRED"


@dataclass
class TriggerEvaluationInputs:
    now_ns: int
    zone_still_valid: bool
    price_entered_zone: bool
    ofi_confirms: bool
    microprice_confirms: bool
    flow_confirms: bool
    sweep_or_absorption_confirms: bool
    wall_reliability_still_valid: bool


@dataclass
class TriggerResult:
    state: TriggerState
    reasons_met: list
    reasons_pending: list


class _Session:
    def __init__(self, state, created_at_ns, expires_at_ns, max_trigger_age_ns):
        self.state = state
        self.created_at_ns = created_at_ns
        self.expires_at_ns = expires_at_ns
        self.max_trigger_age_ns = max_trigger_age_ns


class EntryTimingStateMachine:
    def __init__(self, require_all_trigger_conditions=True):
        self.require_all = require_all_trigger_conditions
        self._sessions = {}

    def start_session(self, opportunity_id, now_ns, expires_at_ns, max_trigger_age_ns):
        self._sessions[opportunity_id] = _Session(TriggerState.ZONE_DETECTED, now_ns, expires_at_ns, max_trigger_age_ns)

    def evaluate(self, opportunity_id, inputs: TriggerEvaluationInputs):
        session = self._sessions.get(opportunity_id)
        if session is None:
            return TriggerResult(TriggerState.CANCELLED, [], ["no session"])

        if session.state in (TriggerState.EXECUTE, TriggerState.CANCELLED, TriggerState.EXPIRED):
            return TriggerResult(session.state, [], [])

        if inputs.now_ns > session.expires_at_ns or (inputs.now_ns - session.created_at_ns) > session.max_trigger_age_ns:
            session.state = TriggerState.EXPIRED
            return TriggerResult(TriggerState.EXPIRED, [], ["opportunity expired"])

        if not inputs.zone_still_valid:
            session.state = TriggerState.CANCELLED
            return TriggerResult(TriggerState.CANCELLED, [], ["zone invalidated before trigger"])

        conditions = {
            "price entered zone": inputs.price_entered_zone,
            "OFI confirms": inputs.ofi_confirms,
            "microprice confirms": inputs.microprice_confirms,
            "flow confirms": inputs.flow_confirms,
            "sweep/absorption confirms": inputs.sweep_or_absorption_confirms,
            "wall reliability still valid": inputs.wall_reliability_still_valid,
        }
        met = [k for k, v in conditions.items() if v]
        pending = [k for k, v in conditions.items() if not v]
        all_met = (len(pending) == 0) if self.require_all else (len(met) > 0)

        session.state = TriggerState.TRIGGERED if all_met else TriggerState.WAITING_FOR_TRIGGER
        return TriggerResult(session.state, met, pending)

    def confirm_execute(self, opportunity_id):
        s = self._sessions.get(opportunity_id)
        if s and s.state == TriggerState.TRIGGERED:
            s.state = TriggerState.EXECUTE

    def current_state(self, opportunity_id):
        s = self._sessions.get(opportunity_id)
        return s.state if s else None

    def active_session_count(self):
        return len(self._sessions)


# ============================================================
# E9 -- Campaign tracker (NO daily count cap anywhere)
# ============================================================

@dataclass
class CampaignAssignment:
    campaign_id: str
    is_new_campaign: bool
    layer_number: int


class _Campaign:
    def __init__(self, campaign_id, symbol, direction, anchor_price, created_at_ns, last_opportunity_at_ns):
        self.campaign_id = campaign_id
        self.symbol = symbol
        self.direction = direction
        self.anchor_price = anchor_price
        self.created_at_ns = created_at_ns
        self.last_opportunity_at_ns = last_opportunity_at_ns
        self.opportunity_count = 1


class CampaignTracker:
    def __init__(self, same_campaign_price_proximity=2.0, same_campaign_time_window_ns=30 * 60 * 1_000_000_000, max_tracked_campaigns=100):
        self.same_campaign_price_proximity = same_campaign_price_proximity
        self.same_campaign_time_window_ns = same_campaign_time_window_ns
        self.max_tracked_campaigns = max_tracked_campaigns
        self._campaigns = {}  # key = symbol:direction

    def assign_campaign(self, symbol, direction, price, now_ns):
        key = f"{symbol}:{direction}"
        existing = self._campaigns.get(key)
        belongs = (existing is not None and
                   abs(price - existing.anchor_price) <= self.same_campaign_price_proximity and
                   (now_ns - existing.last_opportunity_at_ns) <= self.same_campaign_time_window_ns)
        if belongs:
            existing.last_opportunity_at_ns = now_ns
            existing.opportunity_count += 1
            self._enforce_bound()
            return CampaignAssignment(existing.campaign_id, False, existing.opportunity_count)

        new_id = f"{symbol}_{direction}_{now_ns}"
        self._campaigns[key] = _Campaign(new_id, symbol, direction, price, now_ns, now_ns)
        self._enforce_bound()
        return CampaignAssignment(new_id, True, 1)

    def _enforce_bound(self):
        if len(self._campaigns) <= self.max_tracked_campaigns:
            return
        excess = len(self._campaigns) - self.max_tracked_campaigns
        for k, _ in sorted(self._campaigns.items(), key=lambda kv: kv[1].last_opportunity_at_ns)[:excess]:
            del self._campaigns[k]

    def active_campaign_count(self):
        return len(self._campaigns)


# ============================================================
# E10 -- Execution Feasibility Gate
# ============================================================

@dataclass
class SlippageEstimate:
    estimated_slippage: float
    basis: str
    is_rough_estimate: bool = True


@dataclass
class ExecutionFeasibilityInputs:
    current_spread: float
    available_liquidity_at_best: float
    intended_volume: float
    expected_edge: float
    current_price: float


@dataclass
class ExecutionFeasibilityResult:
    feasible: bool
    reason: "str | None"
    slippage: SlippageEstimate
    estimated_execution_cost: float
    expected_edge: float


class ExecutionFeasibilityGate:
    SMALL_FIT_SLIPPAGE_FRACTION = 0.1
    EXCESS_VOLUME_SLIPPAGE_MULTIPLIER = 1.5

    def evaluate(self, inputs: ExecutionFeasibilityInputs):
        slippage = self._estimate_slippage(inputs.current_spread, inputs.available_liquidity_at_best, inputs.intended_volume)
        estimated_cost = inputs.current_spread + slippage.estimated_slippage

        if inputs.expected_edge <= estimated_cost:
            return ExecutionFeasibilityResult(False, f"ExpectedEdge ({inputs.expected_edge}) <= EstimatedExecutionCost ({estimated_cost})",
                                               slippage, estimated_cost, inputs.expected_edge)
        if inputs.available_liquidity_at_best < inputs.intended_volume:
            return ExecutionFeasibilityResult(False, "insufficient liquidity at best for intended volume",
                                               slippage, estimated_cost, inputs.expected_edge)
        return ExecutionFeasibilityResult(True, None, slippage, estimated_cost, inputs.expected_edge)

    def _estimate_slippage(self, spread, available_liquidity, intended_volume):
        if available_liquidity <= 0.0:
            return SlippageEstimate(spread * 2.0, "no liquidity data available at best -- conservative 2x-spread placeholder")
        fit_ratio = intended_volume / available_liquidity
        if fit_ratio <= 1.0:
            return SlippageEstimate(spread * self.SMALL_FIT_SLIPPAGE_FRACTION, f"volume fits within best-level liquidity ({int(fit_ratio*100)}% of it)")
        excess = fit_ratio - 1.0
        return SlippageEstimate(spread * (self.SMALL_FIT_SLIPPAGE_FRACTION + excess * self.EXCESS_VOLUME_SLIPPAGE_MULTIPLIER),
                                 f"volume exceeds best-level liquidity by {int(excess*100)}% -- coarse linear penalty applied")
