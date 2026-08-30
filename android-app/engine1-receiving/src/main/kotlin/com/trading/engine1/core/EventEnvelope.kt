package com.trading.engine1.core

/**
 * Owner: Core
 * Every event that crosses a Bridge is wrapped in this envelope so that
 * downstream engines (Normalize/Analysis/Decision) can always answer:
 * "when did this actually happen at the exchange, when did we see it,
 * and where does it belong in the stream ordering?"
 *
 * This class carries NO business data — only timing + identity metadata.
 * The payload itself is generic so this type can wrap RawWireEvent,
 * MarketEvent, or anything else that needs the same metadata shape.
 */
data class EventEnvelope<T>(
    /** Exchange-side timestamp, epoch ms, as reported by cTrader (if available). */
    val exchangeTs: Long?,

    /** Local wall-clock time we received/produced this event, epoch ms. */
    val receivedAtMs: Long,

    /** Monotonic receive timestamp (nanoseconds) — used for latency measurement only. */
    val receivedAtNs: Long,

    /** Per-stream monotonically increasing sequence id — used by SequenceTracker. */
    val sequenceId: Long,

    /** Identifies which logical stream this event belongs to (e.g. "quotes:EURUSD", "account"). */
    val streamId: String,

    val payload: T
)
