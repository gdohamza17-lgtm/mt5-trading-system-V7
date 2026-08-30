"""Faithful port of ReplenishmentTracker.kt. Same honesty caveat as the rest of Phase A/B/C."""
from collections import deque
from dataclasses import dataclass
from enum import Enum


class ReplenishmentPriceResponse(Enum):
    PENDING = "PENDING"
    REJECTION = "REJECTION"
    CONTINUATION = "CONTINUATION"
    REPEATED_CONSUMPTION = "REPEATED_CONSUMPTION"


@dataclass
class ReplenishmentProfile:
    refill_count: int
    is_persistent: bool
    avg_interval_between_refills_ns: "int | None"
    last_price_response: ReplenishmentPriceResponse
    refined_score: float


class _RefillRecord:
    __slots__ = ("refill_timestamps", "watching_since_ns", "last_price_response", "last_seen_ns")

    def __init__(self, max_refills):
        self.refill_timestamps = deque(maxlen=max_refills)
        self.watching_since_ns = None
        self.last_price_response = ReplenishmentPriceResponse.PENDING
        self.last_seen_ns = 0


class ReplenishmentTracker:
    def __init__(self, persistent_refill_threshold=3, price_response_window_ns=3_000_000_000,
                 max_refills_remembered=10, max_tracked_zones=200):
        self.persistent_refill_threshold = persistent_refill_threshold
        self.price_response_window_ns = price_response_window_ns
        self.max_refills_remembered = max_refills_remembered
        self.max_tracked_zones = max_tracked_zones
        self._records = {}

    def on_zone_update(self, zone, just_replenished, now_ns):
        zone_id = f"{zone.symbol}:{zone.side.name}:{zone.lower_price}"
        record = self._records.get(zone_id)
        if record is None:
            record = _RefillRecord(self.max_refills_remembered)
            self._records[zone_id] = record
        record.last_seen_ns = now_ns
        self._enforce_bound()

        if just_replenished:
            record.refill_timestamps.append(now_ns)
            record.watching_since_ns = now_ns
            record.last_price_response = ReplenishmentPriceResponse.PENDING
        else:
            watch_start = record.watching_since_ns
            if watch_start is not None:
                status_name = zone.status.name
                if status_name in ("SWEPT", "INVALIDATED"):
                    record.last_price_response = ReplenishmentPriceResponse.CONTINUATION
                    record.watching_since_ns = None
                elif status_name in ("ABSORBING", "WEAKENING", "CANCELLED"):
                    record.last_price_response = ReplenishmentPriceResponse.REPEATED_CONSUMPTION
                    record.watching_since_ns = None
                else:
                    if now_ns - watch_start >= self.price_response_window_ns:
                        record.last_price_response = ReplenishmentPriceResponse.REJECTION
                        record.watching_since_ns = None
                    # else still pending

        if len(record.refill_timestamps) == 0:
            return None

        refill_count = len(record.refill_timestamps)
        is_persistent = refill_count >= self.persistent_refill_threshold
        avg_interval = None
        if refill_count >= 2:
            ts = list(record.refill_timestamps)
            gaps = [ts[i] - ts[i - 1] for i in range(1, len(ts))]
            avg_interval = sum(gaps) // len(gaps)

        count_term = min(1.0, max(0.0, refill_count / self.persistent_refill_threshold))
        multiplier = {
            ReplenishmentPriceResponse.REJECTION: 1.3,
            ReplenishmentPriceResponse.REPEATED_CONSUMPTION: 1.1,
            ReplenishmentPriceResponse.CONTINUATION: 0.6,
            ReplenishmentPriceResponse.PENDING: 1.0,
        }[record.last_price_response]
        refined_score = min(1.0, max(0.0, count_term * multiplier))

        return ReplenishmentProfile(
            refill_count=refill_count, is_persistent=is_persistent,
            avg_interval_between_refills_ns=avg_interval, last_price_response=record.last_price_response,
            refined_score=refined_score
        )

    def _enforce_bound(self):
        if len(self._records) <= self.max_tracked_zones:
            return
        excess = len(self._records) - self.max_tracked_zones
        for k, _ in sorted(self._records.items(), key=lambda kv: kv[1].last_seen_ns)[:excess]:
            del self._records[k]

    def tracked_zone_count(self):
        return len(self._records)
