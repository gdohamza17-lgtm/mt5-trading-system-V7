package com.trading.engine1.codec

import com.google.protobuf.ByteString
import com.trading.engine1.transport.ProtoFrame
import com.xtrader.protocol.proto.commons.ProtoMessage

/**
 * Owner: Codec
 * REAL BINDING (per audit — user ran protoc, confirmed generated classes
 * under com.xtrader.protocol.*, verified against the official .proto
 * source field-by-field before writing this). No placeholder, no
 * hand-rolled protobuf parsing — ProtoMessage.parseFrom() is the real
 * generated GeneratedMessageLite parser.
 *
 * Boundary #1 (bytes -> ProtoFrame) is FrameCodec. Boundary #2
 * (ProtoFrame -> outer ProtoMessage envelope) is HERE. Specific inner
 * message parsing (ProtoOASpotEvent, ProtoOAApplicationAuthRes, etc.)
 * deliberately does NOT happen here — per the established architecture,
 * that's CTraderSocketClient's job for handshake-only types (which never
 * cross Bridge 1) and QuoteNormalizer's job for market types (SpotEvent/
 * DepthEvent), each importing only the specific generated classes it needs.
 */
class ProtoMessageCodec {

    data class DecodedEnvelope(
        val payloadType: Int,
        val innerBytes: ByteArray,
        val clientMsgId: String?
    ) {
        override fun equals(other: Any?): Boolean =
            other is DecodedEnvelope && payloadType == other.payloadType && innerBytes.contentEquals(other.innerBytes)
        override fun hashCode(): Int = 31 * payloadType + innerBytes.contentHashCode()
    }

    /** Unwraps the outer ProtoMessage envelope. Throws on genuinely malformed bytes — never fails silently. */
    fun decodeEnvelope(frame: ProtoFrame): DecodedEnvelope {
        val outer = try {
            ProtoMessage.parseFrom(frame.payloadBytes)
        } catch (e: Exception) {
            throw ProtoDecodeException("Failed to parse outer ProtoMessage envelope (${frame.payloadBytes.size} bytes): ${e.message}", e)
        }
        return DecodedEnvelope(
            payloadType = outer.payloadType,
            innerBytes = if (outer.hasPayload()) outer.payload.toByteArray() else ByteArray(0),
            clientMsgId = if (outer.hasClientMsgId()) outer.clientMsgId else null
        )
    }

    /** Wraps an already-serialized inner message's bytes into the outer ProtoMessage envelope for sending. */
    fun encode(payloadType: Int, innerMessageBytes: ByteArray, clientMsgId: String? = null): ByteArray {
        val builder = ProtoMessage.newBuilder()
            .setPayloadType(payloadType)
            .setPayload(ByteString.copyFrom(innerMessageBytes))
        if (clientMsgId != null) builder.setClientMsgId(clientMsgId)
        return builder.build().toByteArray()
    }
}

class ProtoDecodeException(message: String, cause: Throwable? = null) : Exception(message, cause)
