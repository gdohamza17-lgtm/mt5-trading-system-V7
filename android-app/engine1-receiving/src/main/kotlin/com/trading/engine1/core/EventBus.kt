package com.trading.engine1.core

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * Owner: Core (per master spec section 13)
 * Two deliberately different paths:
 *
 * MARKET path (quotes, depth): non-blocking, tryEmit-based, suitable for the
 * HOT PATH. Under extreme pressure it drops the OLDEST buffered value and
 * keeps the newest — per section 37, "we prefer keeping the latest valid
 * market state over accumulating a huge backlog", which is safe here
 * because losing one stale quote mid-burst does not corrupt correctness.
 *
 * CRITICAL path (account, position, order, execution): real suspend +
 * backpressure. NEVER dropped silently — per section 37 "critical events
 * must not be silently dropped." A slow consumer here should apply
 * backpressure to the producer, not lose data.
 */
class EventBus(
    marketReplay: Int = 1,
    marketExtraBuffer: Int = 64,
    criticalBuffer: Int = 256
) {
    private val marketFlow = MutableSharedFlow<RawWireEvent>(
        replay = marketReplay,
        extraBufferCapacity = marketExtraBuffer,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    private val criticalFlow = MutableSharedFlow<RawWireEvent>(
        replay = 0,
        extraBufferCapacity = criticalBuffer,
        onBufferOverflow = BufferOverflow.SUSPEND
    )

    val market: SharedFlow<RawWireEvent> get() = marketFlow
    val critical: SharedFlow<RawWireEvent> get() = criticalFlow

    /** Non-blocking. Returns false if even the overflow buffer is momentarily full (rare). */
    fun publishMarket(event: RawWireEvent): Boolean = marketFlow.tryEmit(event)

    /** Suspends under backpressure rather than dropping — this is intentional for critical events. */
    suspend fun publishCritical(event: RawWireEvent) = criticalFlow.emit(event)
}
