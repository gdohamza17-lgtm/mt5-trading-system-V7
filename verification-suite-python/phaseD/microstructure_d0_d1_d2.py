"""
Faithful algorithmic ports of Phase D Kotlin sources. Same caveat as
Phase A/B/C: no javac/kotlinc/network in this sandbox. JVM/Kotlin
performance verification remains PENDING.
"""
import math
from collections import deque
from dataclasses import dataclass
from enum import Enum


# ============================================================
# D0 — Order Flow Imbalance
# ============================================================

@dataclass
class OfiState:
    symbol: str
    ofi: float
    raw_sum: float
    window_ns: int
    sample_count: int
    last_tick_contribution: float


class OrderFlowImbalanceEngine:
    def __init__(self, window_ns=5_000_000_000, normalization_scale=50.0):
        self.window_ns = window_ns
        self.normalization_scale = normalization_scale
        self._history = {}   # symbol -> deque of (now_ns, contribution)
        self._last_tick = {}  # symbol -> (bid, ask, bidVolume, askVolume)
        self._running_sum = {}  # symbol -> incrementally maintained sum (perf fix, see on_quote_tick kdoc)

    def on_quote_tick(self, symbol, now_ns, bid, ask, bid_volume, ask_volume):
        prev = self._last_tick.get(symbol)
        contribution = 0.0 if prev is None else self._tick_contribution(prev, bid, ask, bid_volume, ask_volume)
        self._last_tick[symbol] = (bid, ask, bid_volume, ask_volume)

        hist = self._history.setdefault(symbol, deque())
        running_sum = self._running_sum.get(symbol, 0.0)
        hist.append((now_ns, contribution))
        running_sum += contribution
        # PERFORMANCE FIX (found by this phase's own benchmark, not a
        # correctness bug): the original version recomputed sum(c for _, c
        # in hist) from scratch every tick -- O(window size in ticks) per
        # update. At a 5s window and ~1ms tick spacing that's ~5000 ticks
        # summed EVERY tick, which the proxy benchmark showed costing ~100x
        # more than every other Phase D metric (142us/update vs 1-9us for
        # the others). Fixed to an incrementally maintained running sum
        # (O(1) amortized: add the new contribution, subtract each evicted
        # one) -- same final value, same window semantics, just not
        # recomputed from scratch. Fixed here and in the Kotlin source
        # together; see the Phase D report.
        while hist and now_ns - hist[0][0] > self.window_ns:
            evicted_ns, evicted_contribution = hist.popleft()
            running_sum -= evicted_contribution
        self._running_sum[symbol] = running_sum

        normalized = max(-1.0, min(1.0, math.tanh(running_sum / self.normalization_scale)))
        return OfiState(symbol, normalized, running_sum, self.window_ns, len(hist), contribution)

    def _tick_contribution(self, prev, bid, ask, bid_volume, ask_volume):
        pbid, pask, pbidv, paskv = prev
        if bid > pbid:
            e_bid = bid_volume
        elif bid == pbid:
            e_bid = bid_volume - pbidv
        else:
            e_bid = -pbidv

        if ask < pask:
            e_ask = ask_volume
        elif ask == pask:
            e_ask = ask_volume - paskv
        else:
            e_ask = -paskv

        return e_bid - e_ask


# ============================================================
# D0.1 — Queue Imbalance
# ============================================================

@dataclass
class QueueImbalanceState:
    symbol: str
    queue_imbalance: float
    bid_volume: float
    ask_volume: float
    rapid_reversal: bool
    sample_count: int


class QueueImbalanceEngine:
    def __init__(self, reversal_window_size=5, rapid_reversal_min_magnitude=0.3):
        self.reversal_window_size = reversal_window_size
        self.rapid_reversal_min_magnitude = rapid_reversal_min_magnitude
        self._history = {}

    def on_quote_tick(self, symbol, bid_volume, ask_volume):
        total = bid_volume + ask_volume
        qi = 0.0 if total == 0.0 else (bid_volume - ask_volume) / total

        hist = self._history.setdefault(symbol, deque())
        previous_sign = math.copysign(1.0, hist[-1]) if hist and hist[-1] != 0 else (0.0 if hist else None)
        hist.append(qi)
        while len(hist) > self.reversal_window_size:
            hist.popleft()

        current_sign = math.copysign(1.0, qi) if qi != 0 else 0.0
        rapid_reversal = (previous_sign is not None and previous_sign != 0.0 and current_sign != 0.0
                           and previous_sign != current_sign and abs(qi) >= self.rapid_reversal_min_magnitude)

        return QueueImbalanceState(symbol, qi, bid_volume, ask_volume, rapid_reversal, len(hist))


# ============================================================
# D0.2 — Depth-Adjusted OFI
# ============================================================

@dataclass
class DepthAdjustedOfi:
    value: float
    ratio: float
    ofi_raw_sum: float
    available_depth: float
    low_confidence_due_to_thin_depth: bool


class DepthAdjustedOfiCalculator:
    def __init__(self, epsilon=1e-6, thin_depth_warning_threshold=1.0):
        self.epsilon = epsilon
        self.thin_depth_warning_threshold = thin_depth_warning_threshold

    def compute(self, ofi_raw_sum, available_depth):
        safe_depth = max(0.0, available_depth) + self.epsilon
        ratio = ofi_raw_sum / safe_depth
        value = max(-1.0, min(1.0, math.tanh(ratio)))
        return DepthAdjustedOfi(value, ratio, ofi_raw_sum, available_depth, available_depth < self.thin_depth_warning_threshold)


# ============================================================
# D1 — Microprice
# ============================================================

@dataclass
class MicropriceState:
    symbol: str
    microprice: float
    midpoint: float
    deviation_from_midpoint: float
    velocity: float
    acceleration: float
    spread: float
    sample_count: int


def compute_microprice(bid, ask, bid_volume, ask_volume):
    total = bid_volume + ask_volume
    if total == 0.0:
        return (bid + ask) / 2.0
    return (bid * ask_volume + ask * bid_volume) / total


class MicropriceEngine:
    def __init__(self, history_size=5):
        self.history_size = history_size
        self._history = {}  # symbol -> deque of (now_ns, microprice, velocity)

    def on_quote_tick(self, symbol, now_ns, bid, ask, bid_volume, ask_volume):
        midpoint = (bid + ask) / 2.0
        microprice = compute_microprice(bid, ask, bid_volume, ask_volume)
        deviation = microprice - midpoint

        hist = self._history.setdefault(symbol, deque())
        prev = hist[-1] if hist else None

        velocity = 0.0 if prev is None else self._safe_derivative(microprice - prev[1], now_ns - prev[0])
        acceleration = 0.0 if prev is None else self._safe_derivative(velocity - prev[2], now_ns - prev[0])

        hist.append((now_ns, microprice, velocity))
        while len(hist) > self.history_size:
            hist.popleft()

        return MicropriceState(symbol, microprice, midpoint, deviation, velocity, acceleration, ask - bid, len(hist))

    def _safe_derivative(self, delta_value, delta_ns):
        if delta_ns <= 0:
            return 0.0
        return delta_value / (delta_ns / 1_000_000_000.0)


# ============================================================
# D2 — Flow (extended)
# ============================================================

class TickDirection(Enum):
    UP = "UP"
    DOWN = "DOWN"
    FLAT = "FLAT"


@dataclass
class FlowState:
    symbol: str
    direction: TickDirection
    net_pressure: float
    consecutive_up_ticks: int
    consecutive_down_ticks: int
    burst_detected: bool
    sample_count: int
    persistence_score: float
    pressure_acceleration: float
    decay_from_peak: float
    reversal_detected: bool
    pressure_duration_ns: int


class _SymbolFlowState:
    def __init__(self):
        self.history = deque()
        self.consecutive_up = 0
        self.consecutive_down = 0
        self.direction_start_ns = None
        self.peak_abs_net_pressure_since_direction_start = 0.0
        self.previous_net_pressure = 0.0
        self.previous_now_ns = None


class FlowEngine:
    BURST_TICK_COUNT = 4
    REVERSAL_MIN_PRIOR_STRENGTH = 0.5

    def __init__(self, window_size=20):
        self.window_size = window_size
        self._state = {}  # symbol -> _SymbolFlowState (per-symbol -- Phase D0 bug fix)

    def on_quote_tick(self, symbol, now_ns, microprice):
        state = self._state.setdefault(symbol, _SymbolFlowState())
        prev_sample = state.history[-1] if state.history else None

        direction = TickDirection.FLAT
        if prev_sample is not None:
            if microprice > prev_sample[0]:
                direction = TickDirection.UP
            elif microprice < prev_sample[0]:
                direction = TickDirection.DOWN

        if direction == TickDirection.UP:
            state.consecutive_up += 1
            state.consecutive_down = 0
        elif direction == TickDirection.DOWN:
            state.consecutive_down += 1
            state.consecutive_up = 0

        state.history.append((microprice, now_ns))
        while len(state.history) > self.window_size:
            state.history.popleft()

        net_pressure = self._compute_net_pressure(state.history)
        burst_detected = state.consecutive_up >= self.BURST_TICK_COUNT or state.consecutive_down >= self.BURST_TICK_COUNT

        net_sign = math.copysign(1.0, net_pressure) if net_pressure != 0 else 0.0
        previous_sign = math.copysign(1.0, state.previous_net_pressure) if state.previous_net_pressure != 0 else 0.0
        sign_continued = net_sign != 0.0 and net_sign == previous_sign
        # Capture the PRIOR run's peak BEFORE any reset -- real bug found by
        # this test run: resetting peak_abs_net_pressure_since_direction_start
        # to the new (just-started, necessarily small) run's value BEFORE
        # checking reversal_detected meant the strength check was always
        # comparing the brand-new run's tiny peak against the threshold,
        # never the OLD run's actual strength -- so a reversal from a
        # genuinely strong prior run could never be flagged. Fixed here and
        # in the Kotlin source together.
        prior_run_peak = state.peak_abs_net_pressure_since_direction_start
        if not sign_continued:
            state.direction_start_ns = now_ns
            state.peak_abs_net_pressure_since_direction_start = abs(net_pressure)
        else:
            state.peak_abs_net_pressure_since_direction_start = max(state.peak_abs_net_pressure_since_direction_start, abs(net_pressure))

        pressure_duration_ns = (now_ns - state.direction_start_ns) if state.direction_start_ns is not None else 0
        persistence_score = self._compute_persistence(state.history, net_sign)

        pressure_acceleration = 0.0
        if state.previous_now_ns is not None:
            dt_ns = now_ns - state.previous_now_ns
            if dt_ns > 0:
                pressure_acceleration = (net_pressure - state.previous_net_pressure) / (dt_ns / 1_000_000_000.0)

        decay_from_peak = 0.0
        if state.peak_abs_net_pressure_since_direction_start > 0.0:
            decay_from_peak = max(0.0, min(1.0, 1.0 - abs(net_pressure) / state.peak_abs_net_pressure_since_direction_start))

        reversal_detected = (not sign_continued and previous_sign != 0.0 and
                              prior_run_peak >= self.REVERSAL_MIN_PRIOR_STRENGTH)

        state.previous_net_pressure = net_pressure
        state.previous_now_ns = now_ns

        return FlowState(
            symbol=symbol, direction=direction, net_pressure=net_pressure,
            consecutive_up_ticks=state.consecutive_up, consecutive_down_ticks=state.consecutive_down,
            burst_detected=burst_detected, sample_count=len(state.history),
            persistence_score=persistence_score, pressure_acceleration=pressure_acceleration,
            decay_from_peak=decay_from_peak, reversal_detected=reversal_detected,
            pressure_duration_ns=pressure_duration_ns
        )

    def _compute_net_pressure(self, history):
        if len(history) < 2:
            return 0.0
        ups = downs = 0
        vals = list(history)
        for i in range(1, len(vals)):
            if vals[i][0] > vals[i - 1][0]:
                ups += 1
            elif vals[i][0] < vals[i - 1][0]:
                downs += 1
        total = ups + downs
        return 0.0 if total == 0 else (ups - downs) / total

    def _compute_persistence(self, history, net_sign):
        if len(history) < 2 or net_sign == 0.0:
            return 0.0
        agreeing = total = 0
        vals = list(history)
        for i in range(1, len(vals)):
            tick_sign = math.copysign(1.0, vals[i][0] - vals[i - 1][0]) if vals[i][0] != vals[i - 1][0] else 0.0
            if tick_sign != 0.0:
                total += 1
                if tick_sign == net_sign:
                    agreeing += 1
        return 0.0 if total == 0 else agreeing / total
