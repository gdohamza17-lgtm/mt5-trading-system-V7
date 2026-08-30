package com.trading.engine1.transport

/**
 * Owner: Transport (FrameCodec produces this, ProtoMessageCodec consumes it)
 *
 * A ProtoFrame is "one complete message's worth of bytes", with framing
 * (the 4-byte length prefix) already stripped off. It knows NOTHING about
 * protobuf semantics — that boundary starts at ProtoMessageCodec.
 */
data class ProtoFrame(
    val payloadBytes: ByteArray,
    val receivedAtNs: Long
) {
    override fun equals(other: Any?): Boolean =
        other is ProtoFrame && payloadBytes.contentEquals(other.payloadBytes)
    override fun hashCode(): Int = payloadBytes.contentHashCode()
}
