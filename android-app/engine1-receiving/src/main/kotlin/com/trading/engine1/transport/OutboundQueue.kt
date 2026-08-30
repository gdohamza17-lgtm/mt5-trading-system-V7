package com.trading.engine1.transport

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select

/**
 * Owner: Transport
 * Outbound direction only (our commands -> cTrader). Two lanes:
 *   - heartbeat: highest priority, tiny, must never be blocked by backlog
 *   - normal: everything else (subscriptions, auth messages, later:
 *     execution commands routed down from Engine 4)
 *
 * Per master spec section 16: "no silent dropping for normal commands" —
 * so the normal lane is a bounded, suspending channel (real backpressure),
 * never a lossy drop-newest/drop-oldest buffer.
 */
class OutboundQueue(normalCapacity: Int = 256) {

    private val heartbeatChannel = Channel<ByteArray>(capacity = 8)
    private val normalChannel = Channel<ByteArray>(capacity = normalCapacity)

    suspend fun sendHeartbeat(bytes: ByteArray) {
        heartbeatChannel.send(bytes)
    }

    /** Suspends if the normal lane is full — this is intentional backpressure, not a bug. */
    suspend fun sendNormal(bytes: ByteArray) {
        normalChannel.send(bytes)
    }

    /** Pulls the next frame to write, always preferring heartbeats when both are ready. */
    suspend fun next(): ByteArray = select {
        heartbeatChannel.onReceive { it }
        normalChannel.onReceive { it }
    }

    fun close() {
        heartbeatChannel.close()
        normalChannel.close()
    }
}
