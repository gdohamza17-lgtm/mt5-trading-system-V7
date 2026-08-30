"""
Faithful algorithmic port of LiquidityZoneEngine.kt + WallClassifier.kt to
Python. SAME CAVEAT AS Phase A's price_level_tracker.py: no Kotlin/Java
compiler is available in this sandbox (no javac, no kotlinc, network egress
disabled). This exists to actually EXECUTE and check the state-machine
logic, not just hand-trace it. JVM/Kotlin performance verification remains
PENDING (see Phase A report and Phase B report) — nothing here is a JVM
number and nothing here should ever be reported as one.
"""
from collections import deque
from dataclasses import dataclass, field
from enum import Enum
import math


class Side(Enum):
    BID = "BID"
    ASK = "ASK"


class ZoneStatus(Enum):
    ACTIVE = "ACTIVE"
    WEAKENING = "WEAKENING"
    ABSORBING = "ABSORBING"
    REPLENISHING = "REPLENISHING"
    SWEPT = "SWEPT"
    CANCELLED = "CANCELLED"
    INVALIDATED = "INVALIDATED"


class PriceResponse(Enum):
    NONE = "NONE"
    PRICE_MOVED_THROUGH = "PRICE_MOVED_THROUGH"
    PRICE_STALLED_NEARBY = "PRICE_STALLED_NEARBY"


class WallType(Enum):
    PERSISTENT = "PERSISTENT"
    TEMPORARY = "TEMPORARY"
    DISAPPEARING = "DISAPPEARING"
    REPLENISHING = "REPLENISHING"
    UNCLASSIFIED = "UNCLASSIFIED"


EPSILON = 1e-9


@dataclass
class LiquidityZone:
    symbol: str
    side: Side
    lower_price: float
    upper_price: float
    total_volume: float
    peak_volume: float
    current_volume: float
    age_ns: int
    persistence_ns: int
    depletion_score: float
    replenishment_score: float
    distance_to_market: float
    price_response: PriceResponse
    strength: float
    status: ZoneStatus
    wall: "WallAssessment | None" = None
    volume_change_this_update: float = 0.0


@dataclass
class WallAssessment:
    type: WallType
    reliability_score: float
    cancellation_like_behavior: bool
    unreliability_hint: float


class _ZoneRecord:
    __slots__ = ("bucket_index", "current_volume", "peak_volume", "first_seen_at_ns",
                 "last_changed_at_ns", "replenishment_count", "last_direction_was_decrease",
                 "volume_history", "empty_since_ns")

    def __init__(self, bucket_index, volume, now_ns, history_window):
        self.bucket_index = bucket_index
        self.current_volume = volume
        self.peak_volume = volume
        self.first_seen_at_ns = now_ns
        self.last_changed_at_ns = now_ns
        self.replenishment_count = 0
        self.last_direction_was_decrease = False
        self.volume_history = deque(maxlen=history_window)
        self.volume_history.append(volume)
        self.empty_since_ns = None


class LiquidityZoneEngine:
    def __init__(self, zone_width, history_window_size=5, near_zero_ratio=0.05,
                 sharp_drop_ratio_single_update=0.4, weakening_ratio_over_window=0.2,
                 strength_persistence_reference_ns=30 * 1_000_000_000,
                 replenishment_score_cap=5, empty_retirement_horizon_ns=5 * 60 * 1_000_000_000,
                 max_zones_per_symbol_side=20):
        self.zone_width = zone_width
        self.history_window_size = history_window_size
        self.near_zero_ratio = near_zero_ratio
        self.sharp_drop_ratio_single_update = sharp_drop_ratio_single_update
        self.weakening_ratio_over_window = weakening_ratio_over_window
        self.strength_persistence_reference_ns = strength_persistence_reference_ns
        self.replenishment_score_cap = replenishment_score_cap
        self.empty_retirement_horizon_ns = empty_retirement_horizon_ns
        self.max_zones_per_symbol_side = max_zones_per_symbol_side
        self._zones: dict[tuple, _ZoneRecord] = {}

    def _bucket_of(self, price):
        return math.floor(price / self.zone_width)

    def on_depth_update(self, symbol, levels, best_bid, best_ask, now_ns):
        # levels: list of (side, price, volume) representing snapshotAll() output
        bid_levels = [(p, v) for (s, p, v) in levels if s == Side.BID]
        ask_levels = [(p, v) for (s, p, v) in levels if s == Side.ASK]
        bid_zones = self._build_side(symbol, Side.BID, bid_levels, best_bid, now_ns)
        ask_zones = self._build_side(symbol, Side.ASK, ask_levels, best_ask, now_ns)
        self._enforce_bound(symbol, Side.BID)
        self._enforce_bound(symbol, Side.ASK)
        return bid_zones + ask_zones

    def _has_crossed(self, side, lower, upper, best_price):
        if side == Side.BID:
            return best_price < lower
        else:
            return best_price > upper

    def _is_trending_down(self, history, peak_ref):
        # See LiquidityZoneEngine.kt's isTrendingDown kdoc: must be a genuine
        # (roughly) monotonic decline across the window, not just an
        # endpoints comparison -- otherwise a dip-then-recovery (e.g.
        # 10 -> 6 -> 8 -> 8) gets misread as still "weakening" against the
        # original 10, even after it already replenished back up. Real bug,
        # found by this test suite (case 2c), fixed here and in the Kotlin
        # source in the same commit/patch.
        if len(history) < 2:
            return False
        values = list(history)
        is_non_increasing = all(values[i] <= values[i - 1] for i in range(1, len(values)))
        if not is_non_increasing:
            return False
        first, last = values[0], values[-1]
        return (first - last) / peak_ref >= self.weakening_ratio_over_window

    def _build_side(self, symbol, side, raw_levels, best_price, now_ns):
        volume_by_bucket = {}
        for price, volume in raw_levels:
            b = self._bucket_of(price)
            volume_by_bucket[b] = volume_by_bucket.get(b, 0.0) + volume

        existing_buckets = {k[2] for k in self._zones if k[0] == symbol and k[1] == side}
        buckets_to_eval = set(volume_by_bucket.keys()) | existing_buckets

        out = []
        to_retire = []

        for bucket_index in buckets_to_eval:
            new_volume = volume_by_bucket.get(bucket_index, 0.0)
            key = (symbol, side, bucket_index)
            existing = self._zones.get(key)

            if existing is None:
                if new_volume <= 0.0:
                    continue
                record = _ZoneRecord(bucket_index, new_volume, now_ns, self.history_window_size)
                self._zones[key] = record
                out.append(self._emit(symbol, side, bucket_index, record, ZoneStatus.ACTIVE, PriceResponse.NONE, best_price, now_ns, volume_change_this_update=new_volume))
                continue

            previous_volume = existing.current_volume
            lower = bucket_index * self.zone_width
            upper = (bucket_index + 1) * self.zone_width
            crossed = self._has_crossed(side, lower, upper, best_price)

            existing.current_volume = new_volume
            existing.peak_volume = max(existing.peak_volume, new_volume)
            if new_volume != previous_volume:
                existing.last_changed_at_ns = now_ns
            existing.volume_history.append(new_volume)

            peak_ref = max(existing.peak_volume, EPSILON)
            was_near_zero = previous_volume <= self.near_zero_ratio * peak_ref
            is_near_zero = new_volume <= self.near_zero_ratio * peak_ref
            just_became_near_zero = is_near_zero and not was_near_zero
            single_update_drop = (previous_volume - new_volume) / peak_ref
            is_increase_after_decrease = new_volume > previous_volume and existing.last_direction_was_decrease

            if crossed:
                status = ZoneStatus.SWEPT if (just_became_near_zero or single_update_drop >= self.sharp_drop_ratio_single_update) else ZoneStatus.INVALIDATED
                price_response = PriceResponse.PRICE_MOVED_THROUGH
                to_retire.append(key)
            elif just_became_near_zero:
                status = ZoneStatus.CANCELLED
                price_response = PriceResponse.PRICE_STALLED_NEARBY
                existing.empty_since_ns = now_ns
            elif is_increase_after_decrease:
                status = ZoneStatus.REPLENISHING
                existing.replenishment_count += 1
                existing.empty_since_ns = None
                price_response = PriceResponse.NONE
            elif (not is_near_zero) and single_update_drop >= self.sharp_drop_ratio_single_update:
                status = ZoneStatus.ABSORBING
                price_response = PriceResponse.PRICE_STALLED_NEARBY
            elif self._is_trending_down(existing.volume_history, peak_ref):
                status = ZoneStatus.WEAKENING
                price_response = PriceResponse.PRICE_STALLED_NEARBY if new_volume < previous_volume else PriceResponse.NONE
            else:
                status = ZoneStatus.ACTIVE
                price_response = PriceResponse.NONE
                existing.empty_since_ns = None

            existing.last_direction_was_decrease = new_volume < previous_volume

            if existing.empty_since_ns is not None and is_near_zero and (now_ns - existing.empty_since_ns) > self.empty_retirement_horizon_ns:
                to_retire.append(key)

            out.append(self._emit(symbol, side, bucket_index, existing, status, price_response, best_price, now_ns, volume_change_this_update=new_volume - previous_volume))

        for k in to_retire:
            self._zones.pop(k, None)

        return out

    def _emit(self, symbol, side, bucket_index, record, status, price_response, best_price, now_ns, volume_change_this_update=0.0):
        lower = bucket_index * self.zone_width
        upper = (bucket_index + 1) * self.zone_width
        peak_ref = max(record.peak_volume, EPSILON)
        depletion_score = min(1.0, max(0.0, 1.0 - record.current_volume / peak_ref))
        replenishment_score = min(1.0, max(0.0, record.replenishment_count / self.replenishment_score_cap))
        persistence_ns = now_ns - record.last_changed_at_ns
        age_ns = now_ns - record.first_seen_at_ns
        distance_to_market = (best_price - upper) if side == Side.BID else (lower - best_price)
        persistence_factor = min(1.0, max(0.0, persistence_ns / self.strength_persistence_reference_ns))
        volume_factor = min(1.0, max(0.0, record.current_volume / peak_ref))
        strength = min(1.0, max(0.0, 0.6 * volume_factor + 0.4 * persistence_factor))

        return LiquidityZone(
            symbol=symbol, side=side, lower_price=lower, upper_price=upper,
            total_volume=record.current_volume, peak_volume=record.peak_volume, current_volume=record.current_volume,
            age_ns=age_ns, persistence_ns=persistence_ns,
            depletion_score=depletion_score, replenishment_score=replenishment_score,
            distance_to_market=distance_to_market, price_response=price_response,
            strength=strength, status=status, volume_change_this_update=volume_change_this_update
        )

    def _enforce_bound(self, symbol, side):
        keys = [k for k in self._zones if k[0] == symbol and k[1] == side]
        if len(keys) <= self.max_zones_per_symbol_side:
            return
        excess = len(keys) - self.max_zones_per_symbol_side
        keys.sort(key=lambda k: self._zones[k].last_changed_at_ns)
        for k in keys[:excess]:
            self._zones.pop(k, None)

    def live_zone_count(self, symbol):
        return sum(1 for k in self._zones if k[0] == symbol)


class WallClassifier:
    def __init__(self, wall_min_peak_volume, persistent_age_threshold_ns=15 * 1_000_000_000):
        self.wall_min_peak_volume = wall_min_peak_volume
        self.persistent_age_threshold_ns = persistent_age_threshold_ns

    def classify(self, zone: LiquidityZone):
        if zone.peak_volume < self.wall_min_peak_volume:
            return None

        size_factor = min(3.0, zone.peak_volume / self.wall_min_peak_volume) / 3.0
        age_factor = min(1.0, max(0.0, zone.age_ns / self.persistent_age_threshold_ns))
        replenishment_factor = zone.replenishment_score

        if zone.status == ZoneStatus.CANCELLED:
            return WallAssessment(
                type=WallType.DISAPPEARING,
                reliability_score=min(1.0, max(0.0, 0.10 * size_factor)),
                cancellation_like_behavior=True,
                unreliability_hint=min(1.0, max(0.0, 0.6 + 0.4 * size_factor))
            )
        if zone.status == ZoneStatus.SWEPT:
            return WallAssessment(
                type=WallType.DISAPPEARING,
                reliability_score=min(1.0, max(0.0, 0.4 * size_factor + 0.1 * age_factor)),
                cancellation_like_behavior=False,
                unreliability_hint=0.15
            )
        if zone.status == ZoneStatus.REPLENISHING:
            return WallAssessment(
                type=WallType.REPLENISHING,
                reliability_score=min(1.0, max(0.0, 0.3 * size_factor + 0.3 * age_factor + 0.4 * replenishment_factor)),
                cancellation_like_behavior=False,
                unreliability_hint=0.1
            )
        if zone.status in (ZoneStatus.ACTIVE, ZoneStatus.ABSORBING):
            wtype = WallType.PERSISTENT if zone.age_ns >= self.persistent_age_threshold_ns else WallType.TEMPORARY
            bonus = 0.1 if zone.status == ZoneStatus.ABSORBING else 0.0
            return WallAssessment(
                type=wtype,
                reliability_score=min(1.0, max(0.0, 0.35 * size_factor + 0.45 * age_factor + 0.10 * replenishment_factor + bonus)),
                cancellation_like_behavior=False,
                unreliability_hint=0.0
            )
        if zone.status == ZoneStatus.WEAKENING:
            wtype = WallType.PERSISTENT if zone.age_ns >= self.persistent_age_threshold_ns else WallType.TEMPORARY
            return WallAssessment(
                type=wtype,
                reliability_score=min(1.0, max(0.0, 0.25 * size_factor + 0.25 * age_factor)),
                cancellation_like_behavior=False,
                unreliability_hint=0.3 * zone.depletion_score
            )
        # INVALIDATED
        return WallAssessment(
            type=WallType.UNCLASSIFIED,
            reliability_score=0.0,
            cancellation_like_behavior=False,
            unreliability_hint=0.0
        )
