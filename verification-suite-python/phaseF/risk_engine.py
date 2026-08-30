"""
Faithful port of Phase F Kotlin sources. Same caveat as every phase since
A: no javac/kotlinc/network in this sandbox. JVM/Kotlin performance
verification remains PENDING.
"""
import math
from dataclasses import dataclass, field
from enum import Enum


class TradeDirection(Enum):
    BUY = "BUY"
    SELL = "SELL"


# ============================================================
# F5 -- ContractSpecs
# ============================================================

@dataclass
class ContractSpecs:
    symbol: str
    digits: int
    lot_size: float
    min_volume: float
    max_volume: float
    volume_step: float
    quote_currency: "str | None"
    deposit_currency: "str | None"
    conversion_rate_to_deposit: "float | None"
    margin_requirement_per_lot: "float | None"

    @property
    def tick_size(self):
        return 10 ** (-self.digits)

    @property
    def effective_conversion_rate(self):
        if self.quote_currency is not None and self.deposit_currency is not None and self.quote_currency == self.deposit_currency:
            return 1.0
        if self.conversion_rate_to_deposit is not None:
            return self.conversion_rate_to_deposit
        return None

    def tick_value_per_lot(self):
        rate = self.effective_conversion_rate
        if rate is None or self.lot_size <= 0.0 or self.digits < 0:
            return None
        return self.tick_size * self.lot_size * rate

    def validation_failure_reason(self):
        if self.digits < 0:
            return f"invalid digits ({self.digits})"
        if self.lot_size <= 0.0:
            return f"invalid lotSize ({self.lot_size})"
        if self.min_volume <= 0.0:
            return f"invalid minVolume ({self.min_volume})"
        if self.max_volume < self.min_volume:
            return f"maxVolume ({self.max_volume}) < minVolume ({self.min_volume})"
        if self.volume_step <= 0.0:
            return f"invalid volumeStep ({self.volume_step})"
        if self.quote_currency is None or self.deposit_currency is None:
            return f"missing currency info (quote={self.quote_currency}, deposit={self.deposit_currency})"
        if self.effective_conversion_rate is None:
            return f"quote currency ({self.quote_currency}) != deposit currency ({self.deposit_currency}) and no conversion rate resolved"
        if self.tick_value_per_lot() is None:
            return "could not derive tickValuePerLot"
        return None

    def is_valid(self):
        return self.validation_failure_reason() is None


# ============================================================
# F5 -- DynamicLotSizer
# ============================================================

@dataclass
class LotSizingValid:
    lot: float
    margin_required: float
    risk_amount: float


@dataclass
class LotSizingNoTrade:
    reason: str


class DynamicLotSizer:
    def compute_lot(self, risk_amount, specs: ContractSpecs):
        reason = specs.validation_failure_reason()
        if reason is not None:
            return LotSizingNoTrade(f"invalid ContractSpecs: {reason}")
        if risk_amount <= 0.0:
            return LotSizingNoTrade(f"riskAmount must be positive (was {risk_amount})")

        tick_value = specs.tick_value_per_lot()
        if tick_value is None:
            return LotSizingNoTrade("could not derive tickValuePerLot")
        if tick_value <= 0.0:
            return LotSizingNoTrade(f"derived tickValuePerLot is non-positive ({tick_value})")

        raw_lot = risk_amount / tick_value
        stepped_lot = self._round_to_step(raw_lot, specs.volume_step)

        if stepped_lot < specs.min_volume:
            return LotSizingNoTrade(f"computed lot ({stepped_lot}) below minVolume ({specs.min_volume})")
        if stepped_lot > specs.max_volume:
            return LotSizingNoTrade(f"computed lot ({stepped_lot}) above maxVolume ({specs.max_volume})")

        margin_per_lot = specs.margin_requirement_per_lot
        if margin_per_lot is None:
            return LotSizingNoTrade("marginRequirementPerLot not available -- cannot validate margin, refusing to guess")

        return LotSizingValid(lot=stepped_lot, margin_required=stepped_lot * margin_per_lot, risk_amount=risk_amount)

    def _round_to_step(self, raw_lot, step):
        if step <= 0.0:
            return raw_lot
        return round(raw_lot / step) * step


# ============================================================
# F1 -- RiskBudget
# ============================================================

HARD_CAP_FRACTION = 0.90


@dataclass
class RiskBudget:
    account_equity: float
    configured_max_risk_budget: float
    allocated_risk: float
    remaining_risk: float
    current_exposure: float
    available_margin: float
    basket_risk: float
    utilization: float


# ============================================================
# F2 -- RiskAllocationMapper
# ============================================================

class AllocationTier(Enum):
    WEAK = "WEAK"
    MODERATE = "MODERATE"
    STRONG = "STRONG"
    EXCEPTIONAL = "EXCEPTIONAL"


@dataclass
class AllocationMappingResult:
    allocation_fraction: float
    tier: AllocationTier
    is_provisional: bool = True


@dataclass
class RiskAllocationConfig:
    weak_threshold: float = 0.5
    strong_threshold: float = 0.75
    exceptional_threshold: float = 0.90
    floor_allocation_fraction: float = 0.05
    strong_allocation_fraction: float = 0.40
    exceptional_allocation_fraction: float = HARD_CAP_FRACTION


class RiskAllocationMapper:
    def __init__(self, config=None):
        self.config = config or RiskAllocationConfig()

    def map_to_allocation_fraction(self, composite_signal_strength):
        c = self.config
        clamped = min(1.0, max(0.0, composite_signal_strength))

        if clamped < c.weak_threshold:
            fraction = self._lerp(0.0, c.floor_allocation_fraction, clamped / max(c.weak_threshold, 1e-9))
        elif clamped < c.strong_threshold:
            fraction = self._lerp(c.floor_allocation_fraction, c.strong_allocation_fraction,
                                    (clamped - c.weak_threshold) / max(c.strong_threshold - c.weak_threshold, 1e-9))
        elif clamped < c.exceptional_threshold:
            fraction = self._lerp(c.strong_allocation_fraction, c.exceptional_allocation_fraction,
                                    (clamped - c.strong_threshold) / max(c.exceptional_threshold - c.strong_threshold, 1e-9))
        else:
            fraction = c.exceptional_allocation_fraction

        capped = min(HARD_CAP_FRACTION, max(0.0, fraction))
        tier = (AllocationTier.EXCEPTIONAL if clamped >= c.exceptional_threshold else
                AllocationTier.STRONG if clamped >= c.strong_threshold else
                AllocationTier.MODERATE if clamped >= c.weak_threshold else AllocationTier.WEAK)

        return AllocationMappingResult(allocation_fraction=capped, tier=tier)

    def _lerp(self, a, b, t):
        t = min(1.0, max(0.0, t))
        return a + (b - a) * t


# ============================================================
# F13 -- RiskBudgetController (the single authority)
# ============================================================

@dataclass
class RiskReservation:
    basket_id: str
    amount: float
    reserved_at_ns: int


@dataclass
class Reserved:
    budget: RiskBudget


@dataclass
class Rejected:
    reason: str
    budget: RiskBudget


class RiskBudgetController:
    def __init__(self, configured_max_risk_budget):
        self.configured_max_risk_budget = configured_max_risk_budget
        self._reservations = {}  # basket_id -> list[RiskReservation]
        # PERFORMANCE FIX (found by this phase's own benchmark, not a
        # correctness bug -- same class of issue as Phase D's OFI running-sum
        # fix): the original total_allocated() recomputed a full nested sum
        # over EVERY reservation across EVERY basket on every single call,
        # and reserve() calls it internally on every reservation -- O(n) per
        # call, O(n^2) overall as reservations accumulate. A benchmark of
        # just 5000 reservations across ~1000 baskets took over 3 seconds;
        # the planned 100k-iteration Phase F benchmark timed out entirely.
        # Fixed to an incrementally maintained running total (add on
        # reserve, subtract on release/release_partial) -- identical final
        # value, O(1) amortized per call. Fixed here and in the Kotlin
        # source together; see the Phase F report.
        self._total_allocated_running = 0.0

    def reserve(self, basket_id, amount, account_equity, current_exposure, available_margin, now_ns):
        if amount <= 0.0:
            return Rejected(f"reserve amount must be positive (was {amount})",
                             self.snapshot(account_equity, current_exposure, available_margin, basket_id))

        current_allocated = self._total_allocated_running
        hard_cap = self.configured_max_risk_budget * HARD_CAP_FRACTION
        would_be = current_allocated + amount

        if would_be > hard_cap:
            return Rejected(
                f"reserving {amount} would bring allocated risk to {would_be}, exceeding the {HARD_CAP_FRACTION*100}% hard cap ({hard_cap})",
                self.snapshot(account_equity, current_exposure, available_margin, basket_id))

        self._reservations.setdefault(basket_id, []).append(RiskReservation(basket_id, amount, now_ns))
        self._total_allocated_running += amount
        return Reserved(self.snapshot(account_equity, current_exposure, available_margin, basket_id))

    def release(self, basket_id):
        lst = self._reservations.pop(basket_id, None)
        if lst:
            self._total_allocated_running -= sum(r.amount for r in lst)

    def release_partial(self, basket_id, amount):
        lst = self._reservations.get(basket_id)
        if not lst:
            return
        remaining = amount
        released = 0.0
        i = len(lst) - 1
        while i >= 0 and remaining > 0.0:
            r = lst[i]
            if r.amount <= remaining:
                remaining -= r.amount
                released += r.amount
                lst.pop(i)
            else:
                lst[i] = RiskReservation(r.basket_id, r.amount - remaining, r.reserved_at_ns)
                released += remaining
                remaining = 0.0
            i -= 1
        self._total_allocated_running -= released
        if not lst:
            self._reservations.pop(basket_id, None)

    def total_allocated(self):
        return self._total_allocated_running

    def allocated_for(self, basket_id):
        lst = self._reservations.get(basket_id)
        return sum(r.amount for r in lst) if lst else 0.0

    def snapshot(self, account_equity, current_exposure, available_margin, basket_id=None):
        allocated = self.total_allocated()
        hard_cap = self.configured_max_risk_budget * HARD_CAP_FRACTION
        remaining = max(0.0, hard_cap - allocated)
        utilization = min(1.0, max(0.0, allocated / hard_cap)) if hard_cap > 0 else 0.0
        return RiskBudget(
            account_equity=account_equity, configured_max_risk_budget=self.configured_max_risk_budget,
            allocated_risk=allocated, remaining_risk=remaining, current_exposure=current_exposure,
            available_margin=available_margin, basket_risk=self.allocated_for(basket_id) if basket_id else 0.0,
            utilization=utilization
        )

    def active_basket_count(self):
        return len(self._reservations)


# ============================================================
# F3 -- Hard Risk Vetoes
# ============================================================

class RiskVetoReason(Enum):
    CONTRACT_SPECS_INVALID = "CONTRACT_SPECS_INVALID"
    INSUFFICIENT_MARGIN = "INSUFFICIENT_MARGIN"
    EXPOSURE_LIMIT_EXCEEDED = "EXPOSURE_LIMIT_EXCEEDED"
    BASKET_RISK_EXCEEDED = "BASKET_RISK_EXCEEDED"
    SPREAD_OR_EXECUTION_FAILURE = "SPREAD_OR_EXECUTION_FAILURE"
    STALE_DATA = "STALE_DATA"
    INVALID_ACCOUNT_STATE = "INVALID_ACCOUNT_STATE"
    INVALID_VOLUME = "INVALID_VOLUME"
    UNRESOLVED_POSITION_STATE = "UNRESOLVED_POSITION_STATE"


@dataclass
class RiskVetoInputs:
    contract_specs: ContractSpecs
    available_margin: float
    required_margin: float
    current_exposure_lots: float
    max_exposure_lots: float
    basket_risk_percent: float
    max_basket_risk_percent: float
    execution_feasible: bool
    market_data_fresh: bool
    account_state_valid: bool
    proposed_volume: float
    has_unresolved_position_state: bool


@dataclass
class RiskVetoResult:
    vetoed: bool
    reasons: list


class HardRiskVetoChecker:
    def check(self, inputs: RiskVetoInputs):
        reasons = []
        if not inputs.contract_specs.is_valid(): reasons.append(RiskVetoReason.CONTRACT_SPECS_INVALID)
        if inputs.available_margin < inputs.required_margin: reasons.append(RiskVetoReason.INSUFFICIENT_MARGIN)
        if inputs.current_exposure_lots >= inputs.max_exposure_lots: reasons.append(RiskVetoReason.EXPOSURE_LIMIT_EXCEEDED)
        if inputs.basket_risk_percent >= inputs.max_basket_risk_percent: reasons.append(RiskVetoReason.BASKET_RISK_EXCEEDED)
        if not inputs.execution_feasible: reasons.append(RiskVetoReason.SPREAD_OR_EXECUTION_FAILURE)
        if not inputs.market_data_fresh: reasons.append(RiskVetoReason.STALE_DATA)
        if not inputs.account_state_valid: reasons.append(RiskVetoReason.INVALID_ACCOUNT_STATE)
        if (inputs.proposed_volume <= 0.0 or inputs.proposed_volume < inputs.contract_specs.min_volume
                or inputs.proposed_volume > inputs.contract_specs.max_volume):
            reasons.append(RiskVetoReason.INVALID_VOLUME)
        if inputs.has_unresolved_position_state: reasons.append(RiskVetoReason.UNRESOLVED_POSITION_STATE)
        return RiskVetoResult(vetoed=len(reasons) > 0, reasons=reasons)


# ============================================================
# F6 -- LayerDecisionEngine
# ============================================================

class LayerDecision(Enum):
    ADD = "ADD"
    HOLD = "HOLD"
    REDUCE = "REDUCE"
    EXIT = "EXIT"


@dataclass
class LayerDecisionInputs:
    distance_trigger_met: bool
    thesis_valid: bool
    entry_confluence_still_valid: bool
    microstructure_aligned: bool
    execution_feasible: bool
    margin_available: bool
    proposed_risk_amount: float
    basket_id: str
    account_equity: float
    current_exposure_lots: float
    available_margin: float
    now_ns: int
    force_exit: bool = False
    force_reduce: bool = False


@dataclass
class LayerDecisionResult:
    decision: LayerDecision
    reasons: list
    risk_budget_snapshot: "RiskBudget | None"


class LayerDecisionEngine:
    def __init__(self, risk_budget_controller: RiskBudgetController):
        self.controller = risk_budget_controller

    def decide(self, inputs: LayerDecisionInputs):
        if inputs.force_exit:
            return LayerDecisionResult(LayerDecision.EXIT, ["forced exit condition"], None)
        if inputs.force_reduce:
            return LayerDecisionResult(LayerDecision.REDUCE, ["forced reduce condition"], None)

        checks = {
            "distance trigger": inputs.distance_trigger_met,
            "thesis valid": inputs.thesis_valid,
            "entry confluence still valid": inputs.entry_confluence_still_valid,
            "microstructure aligned": inputs.microstructure_aligned,
            "execution feasible": inputs.execution_feasible,
            "margin available": inputs.margin_available,
        }
        failed = [f"{k} not met" for k, v in checks.items() if not v]
        if failed:
            return LayerDecisionResult(LayerDecision.HOLD, failed, None)

        reservation = self.controller.reserve(
            basket_id=inputs.basket_id, amount=inputs.proposed_risk_amount,
            account_equity=inputs.account_equity, current_exposure=inputs.current_exposure_lots,
            available_margin=inputs.available_margin, now_ns=inputs.now_ns
        )

        if isinstance(reservation, Reserved):
            return LayerDecisionResult(LayerDecision.ADD, ["all conditions met, risk reserved"], reservation.budget)
        else:
            return LayerDecisionResult(LayerDecision.HOLD, [f"risk budget rejected: {reservation.reason}"], reservation.budget)


# ============================================================
# F7 -- RiskRecalculator
# ============================================================

@dataclass
class ActualFillResult:
    filled_volume: float
    filled_price: float
    margin_used: float


class RiskRecalculator:
    def recalculate_position(self, all_fills):
        total_volume = sum(f.filled_volume for f in all_fills)
        average_entry_price = (sum(f.filled_volume * f.filled_price for f in all_fills) / total_volume) if total_volume > 0 else 0.0
        return total_volume, average_entry_price

    def recalculate_basket_risk_percent(self, average_entry_price, current_price, total_volume, direction, tick_value_per_lot, account_equity):
        if account_equity <= 0.0:
            return 100.0
        adverse_move = (average_entry_price - current_price) if direction == TradeDirection.BUY else (current_price - average_entry_price)
        unrealized_loss = max(0.0, adverse_move) * total_volume * tick_value_per_lot
        return (unrealized_loss / account_equity) * 100.0
