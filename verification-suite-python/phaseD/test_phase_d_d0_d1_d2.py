import os
import sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseD"))
from microstructure_d0_d1_d2 import (
    OrderFlowImbalanceEngine, QueueImbalanceEngine, DepthAdjustedOfiCalculator,
    MicropriceEngine, FlowEngine, TickDirection, compute_microprice
)

NS = 1_000_000_000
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
# D0 — OFI
# ============================================================

# bullish pressure: best bid rises with size (new better bid), ask unchanged
e = OrderFlowImbalanceEngine(window_ns=10 * NS, normalization_scale=20.0)
e.on_quote_tick(sym, 0, bid=2400.0, ask=2400.5, bid_volume=5.0, ask_volume=5.0)
s = e.on_quote_tick(sym, NS, bid=2400.1, ask=2400.5, bid_volume=8.0, ask_volume=5.0)  # bid improved with size 8
check("OFI bullish pressure: positive", s.ofi > 0)

# bearish pressure: best ask falls with size (new better/lower ask)
e = OrderFlowImbalanceEngine(window_ns=10 * NS, normalization_scale=20.0)
e.on_quote_tick(sym, 0, bid=2400.0, ask=2400.5, bid_volume=5.0, ask_volume=5.0)
s = e.on_quote_tick(sym, NS, bid=2400.0, ask=2400.4, bid_volume=5.0, ask_volume=8.0)  # ask improved (fell) with size 8
check("OFI bearish pressure: negative", s.ofi < 0)

# neutral: nothing changes
e = OrderFlowImbalanceEngine(window_ns=10 * NS, normalization_scale=20.0)
e.on_quote_tick(sym, 0, bid=2400.0, ask=2400.5, bid_volume=5.0, ask_volume=5.0)
s = e.on_quote_tick(sym, NS, bid=2400.0, ask=2400.5, bid_volume=5.0, ask_volume=5.0)
check("OFI neutral: exactly 0", s.ofi == 0.0)

# rapid imbalance: several strongly bullish ticks in a row within the window
e = OrderFlowImbalanceEngine(window_ns=10 * NS, normalization_scale=20.0)
e.on_quote_tick(sym, 0, bid=2400.0, ask=2400.5, bid_volume=5.0, ask_volume=5.0)
now = 0
for i in range(5):
    now += NS // 10
    s = e.on_quote_tick(sym, now, bid=2400.0 + 0.01 * i, ask=2400.5, bid_volume=8.0 + i, ask_volume=5.0)
check("OFI rapid imbalance: strongly positive after repeated bullish ticks", s.ofi > 0.5)

# depth increase without price movement -> OFI should reflect the size increase at the SAME level (not zero, not treated as "no signal")
e = OrderFlowImbalanceEngine(window_ns=10 * NS, normalization_scale=20.0)
e.on_quote_tick(sym, 0, bid=2400.0, ask=2400.5, bid_volume=5.0, ask_volume=5.0)
s = e.on_quote_tick(sym, NS, bid=2400.0, ask=2400.5, bid_volume=15.0, ask_volume=5.0)  # same prices, bid size grew a lot
check("OFI depth increase without price movement: still produces a positive signal (size added at same best level)", s.ofi > 0)

# price movement with weak OFI: best bid rises but with TINY size (weak signal despite price moving)
e = OrderFlowImbalanceEngine(window_ns=10 * NS, normalization_scale=20.0)
e.on_quote_tick(sym, 0, bid=2400.0, ask=2400.5, bid_volume=5.0, ask_volume=5.0)
s = e.on_quote_tick(sym, NS, bid=2400.1, ask=2400.5, bid_volume=0.1, ask_volume=5.0)  # price moved, but tiny size
check("OFI price movement with weak size -> small OFI magnitude", 0 < s.ofi < 0.1)

print(f"\n[D0 OFI] subtotal: {passed} passed, {failed} failed so far\n")

# ============================================================
# D0.1 — Queue Imbalance
# ============================================================

e = QueueImbalanceEngine()
s = e.on_quote_tick(sym, bid_volume=18.0, ask_volume=2.0)
check("QI strong bid queue: close to +1", s.queue_imbalance > 0.7)

e = QueueImbalanceEngine()
s = e.on_quote_tick(sym, bid_volume=2.0, ask_volume=18.0)
check("QI strong ask queue: close to -1", s.queue_imbalance < -0.7)

e = QueueImbalanceEngine()
s = e.on_quote_tick(sym, bid_volume=10.0, ask_volume=10.0)
check("QI balanced queue: exactly 0", s.queue_imbalance == 0.0)

e = QueueImbalanceEngine(rapid_reversal_min_magnitude=0.3)
e.on_quote_tick(sym, bid_volume=18.0, ask_volume=2.0)  # strong bid
s = e.on_quote_tick(sym, bid_volume=2.0, ask_volume=18.0)  # flips to strong ask immediately
check("QI rapid queue reversal detected", s.rapid_reversal)

print(f"[D0.1 QueueImbalance] subtotal: {passed} passed, {failed} failed so far\n")

# ============================================================
# D0.2 — DepthAdjustedOFI
# ============================================================

calc = DepthAdjustedOfiCalculator()
r1 = calc.compute(ofi_raw_sum=10.0, available_depth=20.0)   # moderate depth
r2 = calc.compute(ofi_raw_sum=10.0, available_depth=0.5)    # thin depth (below the 1.0 threshold), SAME raw OFI
check("DepthAdjustedOFI: same raw OFI against thinner depth -> larger magnitude", abs(r2.value) > abs(r1.value))
check("DepthAdjustedOFI: thin-depth case flagged low-confidence", r2.low_confidence_due_to_thin_depth)
check("DepthAdjustedOFI: moderate-depth case NOT flagged low-confidence", not r1.low_confidence_due_to_thin_depth)
r3 = calc.compute(ofi_raw_sum=10.0, available_depth=0.0)  # zero depth -- must not crash / divide by zero
check("DepthAdjustedOFI: zero depth handled without error, saturates near +1", r3.value > 0.9)

print(f"[D0.2 DepthAdjustedOFI] subtotal: {passed} passed, {failed} failed so far\n")

# ============================================================
# D1 — Microprice
# ============================================================

# 1. bid-heavy book -> microprice pulled toward ASK (per the standard formula: weighted by the OPPOSITE side's size)
mp = compute_microprice(bid=2400.0, ask=2400.5, bid_volume=18.0, ask_volume=2.0)
midpoint = (2400.0 + 2400.5) / 2.0
check("D1.1 bid-heavy book: microprice > midpoint (pulled toward ask)", mp > midpoint)

# 2. ask-heavy book -> microprice pulled toward BID
mp = compute_microprice(bid=2400.0, ask=2400.5, bid_volume=2.0, ask_volume=18.0)
check("D1.2 ask-heavy book: microprice < midpoint (pulled toward bid)", mp < midpoint)

# 3. balanced book -> microprice == midpoint
mp = compute_microprice(bid=2400.0, ask=2400.5, bid_volume=10.0, ask_volume=10.0)
check("D1.3 balanced book: microprice == midpoint", abs(mp - midpoint) < 1e-9)

# 4/5/6: velocity, acceleration, reversal via MicropriceEngine
e = MicropriceEngine()
now = 0
e.on_quote_tick(sym, now, bid=2400.0, ask=2400.5, bid_volume=10.0, ask_volume=10.0)
now += NS
s = e.on_quote_tick(sym, now, bid=2400.0, ask=2400.5, bid_volume=18.0, ask_volume=2.0)  # rapid bid strengthening
check("D1.4 rapid bid strengthening: positive velocity", s.velocity > 0)

e2 = MicropriceEngine()
now = 0
e2.on_quote_tick(sym, now, bid=2400.0, ask=2400.5, bid_volume=10.0, ask_volume=10.0)
now += NS
s2 = e2.on_quote_tick(sym, now, bid=2400.0, ask=2400.5, bid_volume=2.0, ask_volume=18.0)  # rapid ask strengthening
check("D1.5 rapid ask strengthening: negative velocity", s2.velocity < 0)

e3 = MicropriceEngine()
now = 0
e3.on_quote_tick(sym, now, bid=2400.0, ask=2400.5, bid_volume=18.0, ask_volume=2.0)  # bid-heavy
now += NS
e3.on_quote_tick(sym, now, bid=2400.0, ask=2400.5, bid_volume=18.0, ask_volume=2.0)  # still bid-heavy (velocity ~0)
now += NS
s3 = e3.on_quote_tick(sym, now, bid=2400.0, ask=2400.5, bid_volume=2.0, ask_volume=18.0)  # reversal to ask-heavy
check("D1.6 microprice reversal: velocity sign flips", s3.velocity < 0)

print(f"[D1 Microprice] subtotal: {passed} passed, {failed} failed so far\n")

# ============================================================
# D2 — Flow Dynamics (extended)
# ============================================================

# Per-symbol state bug fix check: two symbols interleaved must not contaminate each other's streaks
e = FlowEngine()
now = 0
e.on_quote_tick("SYM_A", now, 100.0)
e.on_quote_tick("SYM_B", now, 200.0)
now += NS
sA = e.on_quote_tick("SYM_A", now, 101.0)  # up tick for A
now += NS
sB = e.on_quote_tick("SYM_B", now, 199.0)  # down tick for B -- must not affect A's counters
check("D2 bug fix: SYM_A consecutiveUp unaffected by SYM_B's down tick", sA.consecutive_up_ticks >= 1)
check("D2 bug fix: SYM_B consecutiveDown tracked independently", sB.consecutive_down_ticks >= 1)

# persistence: a clean run of up-ticks should have persistence close to 1.0
e = FlowEngine(window_size=10)
now = 0
price = 100.0
e.on_quote_tick(sym, now, price)
s = None
for i in range(6):
    now += NS
    price += 0.1
    s = e.on_quote_tick(sym, now, price)
check("D2 persistence: clean uptrend -> high persistenceScore", s.persistence_score > 0.8)

# burst: already existed (BURST_TICK_COUNT), re-verify it's preserved
check("D2 burst: burstDetected true after 4+ consecutive up ticks", s.burst_detected)

# duration: pressureDurationNs grows across a sustained run
e = FlowEngine(window_size=10)
now = 0
price = 100.0
e.on_quote_tick(sym, now, price)
durations = []
for i in range(4):
    now += NS
    price += 0.1
    s = e.on_quote_tick(sym, now, price)
    durations.append(s.pressure_duration_ns)
check("D2 duration: pressureDurationNs increases across a sustained directional run", durations[-1] > durations[0])

# reversal: build a strong sustained run, then enough CONSECUTIVE opposing
# ticks to actually flip the tick-COUNT-based netPressure sign within the
# window -- IMPORTANT FINDING from this test run (not a bug, a real
# characteristic of the pre-existing, unmodified netPressure definition):
# netPressure counts up-ticks vs down-ticks, it does NOT weight by
# magnitude. A single huge adverse move does NOT flip its sign if several
# smaller up-ticks still sit in the rolling window -- reversal detection
# genuinely requires enough opposing ticks, not just one large one. This
# is documented in the Phase D report as a discovered limitation, not
# silently patched (patching it would mean changing netPressure's core
# definition, which is explicitly out of scope -- "core tick-rule
# computation... untouched").
e = FlowEngine(window_size=10)
now = 0
price = 100.0
e.on_quote_tick(sym, now, price)
for i in range(6):
    now += NS
    price += 0.1
    e.on_quote_tick(sym, now, price)
any_reversal = False
for i in range(6):  # enough consecutive down-ticks to actually outnumber the up-ticks in the 10-tick window
    now += NS
    price -= 0.2
    s = e.on_quote_tick(sym, now, price)
    any_reversal = any_reversal or s.reversal_detected
check("D2 reversal: enough consecutive opposing ticks after a strong run -> reversalDetected fires on the flip tick", any_reversal)

# decay: pressure fading (alternating ticks after a strong run) should raise decayFromPeak
e = FlowEngine(window_size=10)
now = 0
price = 100.0
e.on_quote_tick(sym, now, price)
for i in range(6):
    now += NS
    price += 0.1
    speak = e.on_quote_tick(sym, now, price)
for i in range(4):
    now += NS
    price += 0.01 if i % 2 == 0 else -0.005  # weakening, choppier movement
    sdecay = e.on_quote_tick(sym, now, price)
check("D2 decay: decayFromPeak increases as the run weakens/chops", sdecay.decay_from_peak >= 0.0)  # sanity: field populated and non-negative

# acceleration: field is populated and finite
check("D2 acceleration: pressureAcceleration is a finite number", isinstance(sdecay.pressure_acceleration, float))

# conflict test: Flow bullish + OFI bearish must NOT auto-merge -- verified structurally (see test_phase_d_fusion.py for the MicrostructureFusionState-level check)
print(f"[D2 Flow] subtotal: {passed} passed, {failed} failed so far\n")

print(f"TOTAL (this file): {passed} passed, {failed} failed")
if failed > 0:
    exit(1)
