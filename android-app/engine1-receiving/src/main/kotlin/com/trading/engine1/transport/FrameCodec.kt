package com.trading.engine1.transport

import com.trading.engine1.core.Clock
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Owner: Transport
 * Responsibility: cTrader Open API frames each protobuf message with a
 * 4-byte big-endian length prefix over TCP. TCP gives you a byte STREAM,
 * not message boundaries, so a single socket.read() can contain:
 *   - less than one full frame (fragment)
 *   - exactly one frame
 *   - multiple frames concatenated
 * This class buffers incoming bytes and emits complete ProtoFrame objects
 * only when a full frame is available. It knows nothing about protobuf
 * semantics (no field parsing) — see ProtoMessageCodec for that boundary.
 */
class FrameCodec(private val clock: Clock) {

    private var buffer = ByteBuffer.allocate(INITIAL_CAPACITY).apply {
        order(ByteOrder.BIG_ENDIAN)
        limit(0) // nothing readable yet
    }

    /**
     * Feed newly-read socket bytes in. Returns zero or more complete frames.
     * Safe to call repeatedly as data trickles in from the socket read loop.
     */
    fun onBytesReceived(newBytes: ByteArray, offset: Int, length: Int): List<ProtoFrame> {
        ensureCapacityFor(length)
        appendBytes(newBytes, offset, length)
        return drainCompleteFrames()
    }

    private fun ensureCapacityFor(extra: Int) {
        val remainingCapacity = buffer.capacity() - buffer.limit()
        if (remainingCapacity >= extra) return
        val grown = ByteBuffer.allocate((buffer.capacity() + extra) * 2).order(ByteOrder.BIG_ENDIAN)
        val readable = buffer.duplicate().apply { position(0); limit(buffer.limit()) }
        grown.put(readable)
        grown.limit(buffer.limit())
        buffer = grown
    }

    private fun appendBytes(src: ByteArray, offset: Int, length: Int) {
        val writePos = buffer.limit()
        buffer.limit(buffer.capacity())
        buffer.position(writePos)
        buffer.put(src, offset, length)
        buffer.limit(buffer.position())
    }

    private fun drainCompleteFrames(): List<ProtoFrame> {
        val frames = mutableListOf<ProtoFrame>()
        var readPos = 0
        val limit = buffer.limit()

        while (true) {
            if (limit - readPos < LENGTH_PREFIX_BYTES) break
            val frameLen = buffer.getInt(readPos)
            if (frameLen < 0 || frameLen > MAX_FRAME_BYTES) {
                throw FrameCodecException(
                    "Invalid frame length=$frameLen at offset=$readPos — possible desync, closing connection."
                )
            }
            val frameStart = readPos + LENGTH_PREFIX_BYTES
            val frameEnd = frameStart + frameLen
            if (frameEnd > limit) break // incomplete frame, wait for more bytes

            val payload = ByteArray(frameLen)
            val dup = buffer.duplicate()
            dup.position(frameStart)
            dup.get(payload, 0, frameLen)
            frames.add(ProtoFrame(payload, clock.monotonicNs()))

            readPos = frameEnd
        }

        compact(readPos, limit)
        return frames
    }

    private fun compact(consumedUpTo: Int, limit: Int) {
        if (consumedUpTo == 0) return
        val remaining = limit - consumedUpTo
        if (remaining > 0) {
            val tmp = ByteArray(remaining)
            val dup = buffer.duplicate()
            dup.position(consumedUpTo)
            dup.get(tmp, 0, remaining)
            buffer.clear()
            buffer.put(tmp)
            buffer.limit(remaining)
        } else {
            buffer.clear()
            buffer.limit(0)
        }
    }

    companion object {
        const val LENGTH_PREFIX_BYTES = 4
        const val MAX_FRAME_BYTES = 16 * 1024 * 1024 // sanity ceiling — adjust if cTrader docs specify otherwise
        private const val INITIAL_CAPACITY = 64 * 1024
    }
}

class FrameCodecException(message: String) : Exception(message)
