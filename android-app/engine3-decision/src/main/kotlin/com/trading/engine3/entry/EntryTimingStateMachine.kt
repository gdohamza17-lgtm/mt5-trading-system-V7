package com.trading.engine3.entry

/**
 * Owner: Decision / Entry Timing (Phase E7-E8)
 *
 * A zone forming is NOT a trigger. This state machine sits between
 * "opportunity detected" and "execute", and its whole purpose is to make
 * late/stale execution structurally impossible: once a zone stops being
 * valid, the machine moves to CANCELLED, never to EXECUTE, no matter how
 * good the confluence looked when the zone first formed.
 *
 * STATES:
 *   ZONE_DETECTED      -> initial state, opportunity just created
 *   WAITING_FOR_TRIGGER -> zone still valid, trigger conditions not all met yet
 *   TRIGGERED          -> all trigger conditions met THIS update -> caller should evaluate EXECUTE next (feasibility/vetoes still apply — this state machine only handles TIMING, not the final gate)
 *   EXECUTE            -> terminal; caller proceeds to ExecutionFeasibilityGate/HardVetoChecker
 *   CANCELLED           -> terminal; zone/opportunity became invalid before a trigger ever fired
 *   EXPIRED             -> terminal; ran out of validity time (E8) before triggering
 */
enum class TriggerState { ZONE_DETECTED, WAITING_FOR_TRIGGER, TRIGGERED, EXECUTE, CANCELLED, EXPIRED }

data class TriggerEvaluationInputs(
    val nowNs: Long,
    val zoneStillValid: Boolean,          // false if the source LiquidityZone was invalidated/swept/cancelled since the opportunity was created
    val priceEnteredZone: Boolean,
    val ofiConfirms: Boolean,
    val micropriceConfirms: Boolean,
    val flowConfirms: Boolean,
    val sweepOrAbsorptionConfirms: Boolean,
    val wallReliabilityStillValid: Boolean
)

data class TriggerResult(val state: TriggerState, val reasonsMet: List<String>, val reasonsPending: List<String>)

class EntryTimingStateMachine(
    /** How many of the trigger conditions must ALL be true for TRIGGERED — deliberately ALL, not a majority, per instruction's framing ("والـtrigger قد يكون مثلاً: ..." listing conditions that together confirm). Configurable so a later phase can loosen this if Replay shows it's too strict, without changing this class's structure. */
    private val requireAllTriggerConditions: Boolean = true
) {
    private data class Session(var state: TriggerState, val createdAtNs: Long, val expiresAtNs: Long, val maxTriggerAgeNs: Long)

    private val sessions = mutableMapOf<String, Session>()

    fun startSession(opportunityId: String, nowNs: Long, expiresAtNs: Long, maxTriggerAgeNs: Long) {
        sessions[opportunityId] = Session(TriggerState.ZONE_DETECTED, nowNs, expiresAtNs, maxTriggerAgeNs)
    }

    fun evaluate(opportunityId: String, inputs: TriggerEvaluationInputs): TriggerResult {
        val session = sessions[opportunityId] ?: return TriggerResult(TriggerState.CANCELLED, emptyList(), listOf("no session"))

        if (session.state == TriggerState.EXECUTE || session.state == TriggerState.CANCELLED || session.state == TriggerState.EXPIRED) {
            return TriggerResult(session.state, emptyList(), emptyList()) // terminal, no further transitions
        }

        // E8: expiry always checked first — an expired opportunity can never trigger, regardless of how good conditions look this instant.
        if (inputs.nowNs > session.expiresAtNs || (inputs.nowNs - session.createdAtNs) > session.maxTriggerAgeNs) {
            session.state = TriggerState.EXPIRED
            return TriggerResult(TriggerState.EXPIRED, emptyList(), listOf("opportunity expired"))
        }

        // E7's core rule: invalidation before a trigger -> CANCEL, never a late EXECUTE.
        if (!inputs.zoneStillValid) {
            session.state = TriggerState.CANCELLED
            return TriggerResult(TriggerState.CANCELLED, emptyList(), listOf("zone invalidated before trigger"))
        }

        val conditions = linkedMapOf(
            "price entered zone" to inputs.priceEnteredZone,
            "OFI confirms" to inputs.ofiConfirms,
            "microprice confirms" to inputs.micropriceConfirms,
            "flow confirms" to inputs.flowConfirms,
            "sweep/absorption confirms" to inputs.sweepOrAbsorptionConfirms,
            "wall reliability still valid" to inputs.wallReliabilityStillValid
        )
        val met = conditions.filterValues { it }.keys.toList()
        val pending = conditions.filterValues { !it }.keys.toList()

        val allMet = if (requireAllTriggerConditions) pending.isEmpty() else met.isNotEmpty()

        session.state = if (allMet) TriggerState.TRIGGERED else TriggerState.WAITING_FOR_TRIGGER
        return TriggerResult(session.state, met, pending)
    }

    /** Call once TRIGGERED has been confirmed and the caller's own feasibility/veto checks also passed — moves the session to its terminal EXECUTE state. */
    fun confirmExecute(opportunityId: String) {
        sessions[opportunityId]?.let { if (it.state == TriggerState.TRIGGERED) it.state = TriggerState.EXECUTE }
    }

    fun currentState(opportunityId: String): TriggerState? = sessions[opportunityId]?.state

    /** Bounded cleanup — terminal sessions older than [retireAfterNs] are dropped, same memory-bound discipline as every tracker since Phase A. */
    fun retireOldSessions(nowNs: Long, retireAfterNs: Long = 3_600_000_000_000L) {
        val toRemove = sessions.filter { (_, s) ->
            (s.state == TriggerState.EXECUTE || s.state == TriggerState.CANCELLED || s.state == TriggerState.EXPIRED) &&
                (nowNs - s.createdAtNs) > retireAfterNs
        }.keys
        toRemove.forEach { sessions.remove(it) }
    }

    fun activeSessionCount(): Int = sessions.size
}
