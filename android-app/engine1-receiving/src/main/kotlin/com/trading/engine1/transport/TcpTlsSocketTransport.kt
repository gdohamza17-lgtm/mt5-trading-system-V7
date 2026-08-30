package com.trading.engine1.transport

import kotlinx.coroutines.*
import java.io.IOException
import java.net.InetSocketAddress
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Owner: Transport
 * The ONLY class in the whole system allowed to touch a raw socket / TLS
 * directly (per master spec section 16). Everything above this — framing,
 * protobuf decoding, reconnect policy — must go through this class's
 * narrow interface and never reach into java.net/javax.net itself.
 *
 * cTrader Open API endpoints (verify current host/port against cTrader's
 * official docs before going live — these change between demo/live):
 *   Demo: demo.ctraderapi.com : 5035 (TLS)
 *   Live: live.ctraderapi.com : 5035 (TLS)
 */
class TcpTlsSocketTransport(
    private val host: String,
    private val port: Int,
    private val connectTimeoutMs: Int = 10_000,
    private val readBufferSize: Int = 64 * 1024
) {
    private var socket: SSLSocket? = null
    private var readJob: Job? = null

    val isConnected: Boolean
        get() = socket?.isConnected == true && socket?.isClosed == false

    /**
     * Opens the TLS connection. Suspends until the handshake completes or fails.
     * Throws IOException on failure — caller (ConnectionSupervisor) is
     * responsible for backoff + retry, this class does not retry itself.
     */
    suspend fun connect() = withContext(Dispatchers.IO) {
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val raw = factory.createSocket() as SSLSocket
        raw.connect(InetSocketAddress(host, port), connectTimeoutMs)
        raw.soTimeout = 0 // read loop blocks indefinitely; heartbeats keep it alive
        raw.startHandshake()
        socket = raw
    }

    /**
     * Starts the blocking read loop on Dispatchers.IO and forwards raw bytes
     * to [onBytes] as they arrive. This function suspends for the lifetime
     * of the connection; cancel the returned Job (or the parent scope) to stop it.
     */
    fun startReadLoop(scope: CoroutineScope, onBytes: (ByteArray, Int, Int) -> Unit, onClosed: (Throwable?) -> Unit): Job {
        val job = scope.launch(Dispatchers.IO) {
            val input = socket?.inputStream ?: run {
                onClosed(IllegalStateException("startReadLoop called before connect()"))
                return@launch
            }
            val buf = ByteArray(readBufferSize)
            try {
                while (isActive) {
                    val n = input.read(buf)
                    if (n == -1) {
                        onClosed(null) // clean EOF from remote
                        break
                    }
                    if (n > 0) onBytes(buf, 0, n)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                onClosed(e)
            }
        }
        readJob = job
        return job
    }

    /** Writes raw bytes (already framed by FrameCodec-equivalent on the outbound side). */
    suspend fun write(bytes: ByteArray) = withContext(Dispatchers.IO) {
        val s = socket ?: throw IllegalStateException("write() called before connect()")
        s.outputStream.write(bytes)
        s.outputStream.flush()
    }

    suspend fun close() = withContext(Dispatchers.IO) {
        readJob?.cancel()
        try {
            socket?.close()
        } catch (_: IOException) {
            // already closed / closing — not an error for our purposes
        }
        socket = null
    }
}
