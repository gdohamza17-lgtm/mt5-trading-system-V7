package com.trading.engine3.risk

/**
 * Owner: Decision / Risk Budget Control (Phase F1 + F13)
 *
 * THE SINGLE AUTHORITY *for every path actually wired to it* (explicit
 * instruction: "Risk allocation يجب أن يكون centralized في RiskEngine").
 * [LayerDecisionEngine] enforces this structurally — its [reserve] call
 * cannot be skipped by any caller of that class. The 90% ceiling is
 * enforced structurally there: [reserve] physically cannot return success
 * for an amount that would push utilization past
 * [RiskBudget.HARD_CAP_FRACTION], no matter what any caller's own signal
 * strength says.
 *
 * AUDIT NOTE (do not remove without re-verifying against source): this
 * controller does NOT, by itself, stop every path in the codebase from
 * committing risk. `GridEngine` (via `RiskEngine.checkGate()` /
 * `computeLot()`) is a second, fully independent decision/sizing authority
 * with its own separate criteria and no reference to this controller or to
 * [RiskBudget.HARD_CAP_FRACTION] at all. As of this audit, `GridEngine` is
 * reachable only through `DecisionEngine`, which nothing in the
 * composition root, tests, or bridge currently instantiates — i.e. today
 * it is dead code, not a live bypass — but nothing in the type system
 * prevents a future change from wiring `DecisionEngine`/`GridEngine` into
 * the live pipeline as an apparent shortcut, which WOULD bypass the 90%
 * cap enforced here. Resolve which of the two risk authorities is the
 * intended one before deleting or wiring in `GridEngine` — that is a
 * strategy-impacting decision, not a documentation fix.
 *
 * BOUNDED / DETERMINISTIC: state is a plain in-memory map keyed by basket
 * id, no I/O, no hidden global mutable state beyond this instance's own
 * fields (same discipline as every tracker since Phase A).
 */
data class RiskReservation(val basketId: String, val amount: Double, val reservedAtNs: Long)

sealed class ReservationResult {
    data class Reserved(val budget: RiskBudget) : ReservationResult()
    data class Rejected(val reason: String, val budget: RiskBudget) : ReservationResult()
}

class RiskBudgetController(private val configuredMaxRiskBudget: Double) {

    private val reservationsByBasket = mutableMapOf<String, MutableList<RiskReservation>>()
    // PERFORMANCE FIX (found by this phase's own benchmark, not a
    // correctness bug — same class of issue as Phase D's OFI running-sum
    // fix): totalAllocated() originally recomputed a full nested sum over
    // EVERY reservation across EVERY basket on every single call, and
    // reserve() calls it internally on every reservation — O(n) per call,
    // O(n^2) overall as reservations accumulate. A benchmark of just 5000
    // reservations across ~1000 baskets took over 3 seconds (Python proxy);
    // a planned 100k-iteration benchmark timed out entirely. Fixed to an
    // incrementally maintained running total (add on reserve, subtract on
    // release/releasePartial) — identical final value, O(1) amortized per
    // call. Fixed here and in the Python port together; see the Phase F
    // report.
    private var totalAllocatedRunning: Double = 0.0

    fun reserve(basketId: String, amount: Double, accountEquity: Double, currentExposure: Double, availableMargin: Double, nowNs: Long): ReservationResult {
        if (amount <= 0.0) {
            return ReservationResult.Rejected("reserve amount must be positive (was $amount)", snapshot(accountEquity, currentExposure, availableMargin, basketId))
        }

        val currentAllocated = totalAllocatedRunning
        val hardCap = configuredMaxRiskBudget * RiskBudget.HARD_CAP_FRACTION
        val wouldBeAllocated = currentAllocated + amount

        if (wouldBeAllocated > hardCap) {
            return ReservationResult.Rejected(
                "reserving $amount would bring allocated risk to $wouldBeAllocated, exceeding the ${RiskBudget.HARD_CAP_FRACTION * 100}% hard cap ($hardCap)",
                snapshot(accountEquity, currentExposure, availableMargin, basketId)
            )
        }

        reservationsByBasket.getOrPut(basketId) { mutableListOf() }.add(RiskReservation(basketId, amount, nowNs))
        totalAllocatedRunning += amount
        return ReservationResult.Reserved(snapshot(accountEquity, currentExposure, availableMargin, basketId))
    }

    /** Releases ALL risk currently reserved for [basketId] (e.g. on full basket close) — see [releasePartial] for partial reduction. */
    fun release(basketId: String) {
        val removed = reservationsByBasket.remove(basketId)
        if (removed != null) totalAllocatedRunning -= removed.sumOf { it.amount }
    }

    /** Releases a specific [amount] from [basketId]'s reservations (e.g. a partial close) — never releases more than what's actually reserved. */
    fun releasePartial(basketId: String, amount: Double) {
        val list = reservationsByBasket[basketId] ?: return
        var remaining = amount
        var released = 0.0
        val iterator = list.listIterator(list.size)
        while (iterator.hasPrevious() && remaining > 0.0) {
            val r = iterator.previous()
            if (r.amount <= remaining) {
                remaining -= r.amount
                released += r.amount
                iterator.remove()
            } else {
                iterator.set(r.copy(amount = r.amount - remaining))
                released += remaining
                remaining = 0.0
            }
        }
        totalAllocatedRunning -= released
        if (list.isEmpty()) reservationsByBasket.remove(basketId)
    }

    fun totalAllocated(): Double = totalAllocatedRunning

    fun allocatedFor(basketId: String): Double = reservationsByBasket[basketId]?.sumOf { it.amount } ?: 0.0

    fun snapshot(accountEquity: Double, currentExposure: Double, availableMargin: Double, basketId: String? = null): RiskBudget {
        val allocated = totalAllocated()
        val hardCap = configuredMaxRiskBudget * RiskBudget.HARD_CAP_FRACTION
        val remaining = (hardCap - allocated).coerceAtLeast(0.0)
        val utilization = if (hardCap > 0.0) (allocated / hardCap).coerceIn(0.0, 1.0) else 0.0
        return RiskBudget(
            accountEquity = accountEquity, configuredMaxRiskBudget = configuredMaxRiskBudget,
            allocatedRisk = allocated, remainingRisk = remaining,
            currentExposure = currentExposure, availableMargin = availableMargin,
            basketRisk = basketId?.let { allocatedFor(it) } ?: 0.0,
            utilization = utilization
        )
    }

    fun activeBasketCount(): Int = reservationsByBasket.size
}
