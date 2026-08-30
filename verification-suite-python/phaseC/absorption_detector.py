"""Faithful port of AbsorptionDetector.kt. Same honesty caveat as the rest of Phase A/B/C."""
from collections import deque
from dataclasses import dataclass


@dataclass
class AbsorptionEvent:
    symbol: str
    side: object
    observed_volume_change: float
    price_displacement: float
    duration_ns: int
    displacement_per_volume: float
    confidence: float
    zone_id: str


class _Sample:
    __slots__ = ("now_ns", "volume", "best_price")

    def __init__(self, now_ns, volume, best_price):
        self.now_ns = now_ns
        self.volume = volume
        self.best_price = best_price


class _ZoneRecord:
    __slots__ = ("history", "repeat_count", "last_seen_ns")

    def __init__(self, window):
        self.history = deque(maxlen=window)
        self.repeat_count = 0
        self.last_seen_ns = 0


class AbsorptionDetector:
    def __init__(self, min_volume_for_consideration, min_duration_ns,
                 strong_displacement_per_volume_threshold, weak_displacement_per_volume_threshold,
                 history_window_size=5, repeat_boost_cap=3, repeat_boost_per_repeat=0.1,
                 max_tracked_zones=200):
        self.min_volume_for_consideration = min_volume_for_consideration
        self.min_duration_ns = min_duration_ns
        self.strong = strong_displacement_per_volume_threshold
        self.weak = weak_displacement_per_volume_threshold
        self.history_window_size = history_window_size
        self.repeat_boost_cap = repeat_boost_cap
        self.repeat_boost_per_repeat = repeat_boost_per_repeat
        self.max_tracked_zones = max_tracked_zones
        self._records = {}

    def _zone_id(self, zone):
        return f"{zone.symbol}:{zone.side.name}:{zone.lower_price}"

    def _current_best_price(self, zone):
        if zone.side.name == "BID":
            return zone.upper_price + zone.distance_to_market
        else:
            return zone.lower_price - zone.distance_to_market

    def on_zone_update(self, zone, now_ns):
        zone_id = self._zone_id(zone)
        record = self._records.get(zone_id)
        if record is None:
            record = _ZoneRecord(self.history_window_size)
            self._records[zone_id] = record
        record.last_seen_ns = now_ns
        record.history.append(_Sample(now_ns, zone.current_volume, self._current_best_price(zone)))
        self._enforce_bound()

        if len(record.history) < 2:
            return None

        first = record.history[0]
        last = record.history[-1]
        observed_volume_change = first.volume - last.volume
        if observed_volume_change <= 0.0:
            return None  # only decreases are candidates

        duration_ns = last.now_ns - first.now_ns
        if observed_volume_change < self.min_volume_for_consideration or duration_ns < self.min_duration_ns:
            return None

        price_displacement = last.best_price - first.best_price
        displacement_per_volume = abs(price_displacement) / observed_volume_change

        if displacement_per_volume >= self.strong:
            return None  # real directional move, not absorption

        if displacement_per_volume <= self.weak:
            base_confidence = min(1.0, max(0.0, 1.0 - displacement_per_volume / self.weak))
        else:
            span = self.strong - self.weak
            base_confidence = min(0.5, max(0.0, 0.5 * (self.strong - displacement_per_volume) / span))

        record.repeat_count = min(self.repeat_boost_cap, record.repeat_count + 1)
        boost = record.repeat_count * self.repeat_boost_per_repeat
        confidence = min(1.0, max(0.0, base_confidence + boost))

        return AbsorptionEvent(
            symbol=zone.symbol, side=zone.side,
            observed_volume_change=observed_volume_change, price_displacement=price_displacement,
            duration_ns=duration_ns, displacement_per_volume=displacement_per_volume,
            confidence=confidence, zone_id=zone_id
        )

    def _enforce_bound(self):
        if len(self._records) <= self.max_tracked_zones:
            return
        excess = len(self._records) - self.max_tracked_zones
        for k, _ in sorted(self._records.items(), key=lambda kv: kv[1].last_seen_ns)[:excess]:
            del self._records[k]

    def tracked_zone_count(self):
        return len(self._records)
