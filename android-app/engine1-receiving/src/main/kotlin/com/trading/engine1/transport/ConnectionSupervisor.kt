package com.trading.engine1.transport

import com.trading.engine1.core.ConnectionState
import kotlinx.coroutines.*

/**
 * Owner: Transport
 * Owns the connection lifecycle: connect, detect failure, backoff, reconnect,
 * schedule heartbeats. Does NOT know about protobuf, auth tokens, or market
 * data — it only knows "connect this transport, keep it alive, tell me when
 * state changes."
 *
 * Auth (OAuth2TokenManager) is deliberately NOT called from here — per
 * master spec section 4, Auth is a separate concern. The caller (CTraderSocketClient)
 * is responsible for sending the auth message once CONNECTED fires, using a
 * token obtained independently from OAuth2TokenManager.
 */
class ConnectionSupervisor(
    private val transport: TcpTlsSocketTransport,
    private val scope: CoroutineScope,
    private val heartbeatIntervalMs: Long = 10_000,
    private val backoff: Backoff = Backoff(),
    private val onStateChange: (ConnectionState) -> Unit,
    private val onBytes: (ByteArray, Int, Int) -> Unit,
    private val sendHeartbeatFrame: suspend () -> Unit
) {
    private var supervisorJob: Job? = null
    private var heartbeatJob: Job? = null
    @Volatile private var stopRequested = false

    fun start() {
        stopRequested = false
        supervisorJob = scope.launch { runLoop() }
    }

    fun stop() {
        stopRequested = true
        heartbeatJob?.cancel()
        supervisorJob?.cancel()
        scope.launch { transport.close() }
    }

    private suspend fun runLoop() {
        while (!stopRequested) {
            onStateChange(ConnectionState.CONNECTING)
            try {
                transport.connect()
                onStateChange(ConnectionState.CONNECTED)
                backoff.reset()

                val readJob = transport.startReadLoop(
                    scope = this@ConnectionSupervisor.scope,
                    onBytes = onBytes,
                    onClosed = { cause ->
                        onStateChange(ConnectionState.DISCONNECTED)
                        heartbeatJob?.cancel()
                    }
                )
                startHeartbeat()
                readJob.join() // suspend here until the connection drops

            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onStateChange(ConnectionState.FAILED)
            }

            heartbeatJob?.cancel()
            if (stopRequested) break

            onStateChange(ConnectionState.RECONNECTING)
            delay(backoff.nextDelayMs())
        }
    }

    private fun startHeartbeat() {
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(heartbeatIntervalMs)
                try {
                    sendHeartbeatFrame()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Heartbeat send failure implies a dead connection — let the
                    // read loop's onClosed callback drive reconnect; don't duplicate
                    // that decision here.
                }
            }
        }
    }
}
