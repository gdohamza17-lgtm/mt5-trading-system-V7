"""
Faithful algorithmic port of SweepDetector.kt to Python. Same caveat as
Phase A/B: no javac/kotlinc/network here. JVM/Kotlin performance
verification remains PENDING. This exists to actually EXECUTE the
state-machine logic (candidate accumulation -> watch -> finalize) and
catch real bugs the way Phase B's isTrendingDown bug was caught.
"""
import math
from dataclasses import dataclass
from enum import Enum


class SweepDirection(Enum):
    DOWN = "DOWN"
    UP = "UP"


class SweepOutcome(Enum):
    SUCCESSFUL = "SUCCESSFUL"
    FAILED = "FAILED"


FOLLOW_THROUGH_STRONG_RATIO = 0.2


@dataclass
class SweepEvent:
    symbol: str
    direction: SweepDirection
    first_price: float
    last_price: float
    levels_traversed: int
    volume_observed_changed: float
    duration_ns: int
    price_displacement: float
    follow_through: bool
    outcome: SweepOutcome
    retrace_ratio: float


class _Candidate:
    def __init__(self, symbol, direction, zone, now_ns, bucket_index):
        self.symbol = symbol
        self.direction = direction
        self.zones_traversed = [zone]
        self.start_ns = now_ns
        self.last_zone_event_ns = now_ns
        self.last_bucket_index = bucket_index
        self.watching_since_ns = None
        self.extreme_price_during_watch = float("nan")


class SweepDetector:
    def __init__(self, zone_width, max_sweep_window_ns=2_000_000_000, follow_through_window_ns=3_000_000_000,
                 min_levels_for_sweep=2, retrace_failure_ratio=0.5, min_price_displacement_for_sweep=0.0):
        self.zone_width = zone_width
        self.max_sweep_window_ns = max_sweep_window_ns
        self.follow_through_window_ns = follow_through_window_ns
        self.min_levels_for_sweep = min_levels_for_sweep
        self.retrace_failure_ratio = retrace_failure_ratio
        self.min_price_displacement_for_sweep = min_price_displacement_for_sweep
        self._candidates = {}  # (symbol, direction) -> _Candidate
        self._last_seen_ns = {}  # symbol -> ns

    def on_update(self, symbol, zones, best_bid, best_ask, now_ns):
        last = self._last_seen_ns.get(symbol)
        if last is not None and now_ns <= last:
            return []  # stale/duplicate/out-of-order -- defensive backstop
        self._last_seen_ns[symbol] = now_ns

        finalized = []

        # Track the extreme (furthest-displaced) price for EVERY live candidate
        # of this symbol on EVERY call, starting from candidate creation --
        # NOT only once the "watching" phase begins. Real bug found during
        # Phase C testing (scenario 2): if price already retraces back DURING
        # the accumulation window (before max_sweep_window_ns even elapses),
        # the old code only started tracking the extreme once watching began
        # and so completely missed how far price had actually traveled,
        # making every retrace look like "no retrace at all" (retraceRatio
        # stuck at 0.0). Fixed here and in the Kotlin source together.
        for key, candidate in self._candidates.items():
            if candidate.symbol != symbol:
                continue
            current_price = best_bid if candidate.direction == SweepDirection.DOWN else best_ask
            if math.isnan(candidate.extreme_price_during_watch):
                candidate.extreme_price_during_watch = current_price
            elif candidate.direction == SweepDirection.DOWN:
                candidate.extreme_price_during_watch = min(candidate.extreme_price_during_watch, current_price)
            else:
                candidate.extreme_price_during_watch = max(candidate.extreme_price_during_watch, current_price)

        # Process SWEPT zones in traversal order (bucket descending for DOWN,
        # ascending for UP) -- NOT input order, which is unordered (comes from
        # a set union upstream). See SweepDetector.kt kdoc for why: a
        # same-update multi-level burst sweep could otherwise chain in the
        # wrong order and fragment into multiple too-short candidates. Real
        # bug, found by scenario 1 (3-level same-update sweep) during this
        # test run, fixed here and in the Kotlin source together.
        swept_this_update = [z for z in zones if z.status.name == "SWEPT"]
        sorted_swept = sorted(swept_this_update, key=lambda z: -z.lower_price if z.side.name == "BID" else z.lower_price)

        for zone in sorted_swept:
            direction = SweepDirection.DOWN if zone.side.name == "BID" else SweepDirection.UP
            bucket_index = round(zone.lower_price / self.zone_width)
            key = (symbol, direction)
            existing = self._candidates.get(key)

            if existing is None:
                self._candidates[key] = _Candidate(symbol, direction, zone, now_ns, bucket_index)
            else:
                expected_next = existing.last_bucket_index - 1 if direction == SweepDirection.DOWN else existing.last_bucket_index + 1
                within_window = (now_ns - existing.last_zone_event_ns) <= self.max_sweep_window_ns
                already_watching = existing.watching_since_ns is not None
                if not already_watching and within_window and bucket_index == expected_next:
                    existing.zones_traversed.append(zone)
                    existing.last_zone_event_ns = now_ns
                    existing.last_bucket_index = bucket_index
                elif not already_watching and not within_window:
                    ev = self._finalize_or_discard(existing, best_bid, best_ask, now_ns)
                    if ev:
                        finalized.append(ev)
                    self._candidates[key] = _Candidate(symbol, direction, zone, now_ns, bucket_index)
                # else: unrelated non-adjacent zone or already watching -> ignore for this candidate

        # Transition lapsed accumulating candidates into watching phase (the
        # extreme price is already being tracked continuously above -- this
        # step now ONLY flips the phase, it does not touch extreme price).
        for key, candidate in list(self._candidates.items()):
            if candidate.symbol != symbol:
                continue
            if candidate.watching_since_ns is None and (now_ns - candidate.last_zone_event_ns) > self.max_sweep_window_ns:
                candidate.watching_since_ns = now_ns

        # Finalize watching candidates whose watch window elapsed.
        to_remove = []
        for key, candidate in self._candidates.items():
            if candidate.symbol != symbol:
                continue
            watch_start = candidate.watching_since_ns
            if watch_start is None:
                continue
            current_price = best_bid if candidate.direction == SweepDirection.DOWN else best_ask

            if now_ns - watch_start >= self.follow_through_window_ns:
                ev = self._finalize_candidate(candidate, current_price, now_ns)
                if ev:
                    finalized.append(ev)
                to_remove.append(key)

        for k in to_remove:
            del self._candidates[k]

        return finalized

    def _finalize_or_discard(self, candidate, best_bid, best_ask, now_ns):
        if len(candidate.zones_traversed) < self.min_levels_for_sweep:
            return None
        current_price = best_bid if candidate.direction == SweepDirection.DOWN else best_ask
        return self._finalize_candidate(candidate, current_price, now_ns)

    def _finalize_candidate(self, candidate, current_price_at_end, now_ns):
        if len(candidate.zones_traversed) < self.min_levels_for_sweep:
            return None

        first = candidate.zones_traversed[0]
        last = candidate.zones_traversed[-1]
        first_price = first.upper_price if candidate.direction == SweepDirection.DOWN else first.lower_price
        last_price = last.lower_price if candidate.direction == SweepDirection.DOWN else last.upper_price
        total_displacement = abs(first_price - last_price)
        if total_displacement < self.min_price_displacement_for_sweep:
            return None

        volume_observed = 0.0
        for z in candidate.zones_traversed:
            v = abs(z.volume_change_this_update)
            volume_observed += v if v > 0.0 else z.current_volume

        extreme = last_price if math.isnan(candidate.extreme_price_during_watch) else candidate.extreme_price_during_watch
        furthest_displacement = abs(first_price - extreme)
        retrace = abs(extreme - current_price_at_end)
        retrace_ratio = min(1.0, max(0.0, retrace / furthest_displacement)) if furthest_displacement > 0.0 else 0.0

        outcome = SweepOutcome.FAILED if retrace_ratio >= self.retrace_failure_ratio else SweepOutcome.SUCCESSFUL
        follow_through = retrace_ratio < FOLLOW_THROUGH_STRONG_RATIO

        signed_displacement = -furthest_displacement if candidate.direction == SweepDirection.DOWN else furthest_displacement

        return SweepEvent(
            symbol=candidate.symbol, direction=candidate.direction,
            first_price=first_price, last_price=extreme,
            levels_traversed=len(candidate.zones_traversed),
            volume_observed_changed=volume_observed,
            duration_ns=now_ns - candidate.start_ns,
            price_displacement=signed_displacement,
            follow_through=follow_through, outcome=outcome, retrace_ratio=retrace_ratio
        )
