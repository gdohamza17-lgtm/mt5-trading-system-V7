package com.trading.engine2.normalize

/**
 * Owner: Normalization boundary (Engine 2 ingress)
 * Detects sequence gaps and out-of-order delivery per stream. A gap doesn't
 * necessarily mean "drop the event" — it means "flag this so downstream
 * Analysis knows its picture of the book may be incomplete", which feeds
 * into MarketState.dataFreshness/confidence rather than being silently ignored.
 */
class SequenceTracker {
    private val lastSequenceByStream = mutableMapOf<String, Long>()

    /** Returns the tracking result for this event's sequence id on its stream. */
    fun onEvent(streamId: String, sequenceId: Long): SequenceResult {
        val last = lastSequenceByStream[streamId]
        lastSequenceByStream[streamId] = sequenceId

        return when {
            last == null -> SequenceResult.FIRST
            sequenceId == last + 1 -> SequenceResult.IN_ORDER
            sequenceId > last + 1 -> SequenceResult.GAP_DETECTED
            else -> SequenceResult.OUT_OF_ORDER // sequenceId <= last: duplicate or reordered
        }
    }
}

enum class SequenceResult { FIRST, IN_ORDER, GAP_DETECTED, OUT_OF_ORDER }
