package com.trading.engine1.core

/**
 * Owner: Transport / Codec (Receiving region)
 * Contract: this is the ONLY thing that crosses Bridge 1 (Transport -> Normalization).
 *
 * IMPORTANT ARCHITECTURAL RULE (per master spec section 15):
 * Analysis engines (DOM, Flow, Liquidity, Microstructure) must NEVER see this
 * type or know it exists. Only the Normalization boundary (QuoteNormalizer,
 * future Engine 2 ingress) is allowed to consume RawWireEvent and turn it
 * into a MarketEvent.
 *
 * This type deliberately does NOT know about trading semantics (no "bid",
 * "ask", "imbalance", etc). It only knows "some bytes arrived, decoded into
 * a typed payload, tagged with a wire-level payload type."
 */
sealed class RawWireEvent {

    /** Classification tag decoded from the wire — see PayloadType. */
    abstract val payloadType: Int

    /** Raw envelope metadata (timing, sequence, stream). */
    abstract val envelope: EventEnvelope<Unit>

    /**
     * A decoded protobuf message we don't yet have a typed Kotlin mapping for.
     * This is the explicit, non-silent placeholder required by the master spec:
     * "any placeholder must be explicit, we don't want silent failures."
     *
     * Once the official cTrader .proto generated classes are wired into
     * ProtoMessageCodec, this case should shrink to only truly-unknown
     * payload types, not stand in for the whole message set.
     */
    data class UnmappedProto(
        override val payloadType: Int,
        override val envelope: EventEnvelope<Unit>,
        val rawBytes: ByteArray
    ) : RawWireEvent() {
        override fun equals(other: Any?): Boolean =
            other is UnmappedProto && payloadType == other.payloadType && rawBytes.contentEquals(other.rawBytes)
        override fun hashCode(): Int = 31 * payloadType + rawBytes.contentHashCode()
    }

    /** Heartbeat / keepalive frame — no business payload. */
    data class Heartbeat(
        override val payloadType: Int,
        override val envelope: EventEnvelope<Unit>
    ) : RawWireEvent()

    /** Transport-level connection state change (connected/disconnected/reconnecting). */
    data class ConnectionSignal(
        override val payloadType: Int,
        override val envelope: EventEnvelope<Unit>,
        val state: ConnectionState
    ) : RawWireEvent()
}

enum class ConnectionState {
    CONNECTING, CONNECTED, AUTHENTICATED, DISCONNECTED, RECONNECTING, FAILED
}
