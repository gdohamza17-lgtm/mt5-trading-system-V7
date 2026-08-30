package com.trading.engine4.transport

import com.trading.accountstate.AccountStateLayer
import com.trading.engine3.model.ExecutionCommand
import com.trading.engine4.mapper.BridgeEventMapper
import com.trading.engine4.mapper.ExecutionCommandMapper
import com.trading.engine4.model.*
import kotlinx.coroutines.*
import okhttp3.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Owner: Engine 4 (Execution) — top-level entry point.
 *
 * Per master spec section 27/10: this class does NOT analyze the market or
 * re-derive any decision. It receives ExecutionCommand from Engine 3,
 * translates it to wire format, sends it, and waits for confirmation —
 * nothing more. Position/account truth flowing back is forwarded to
 * AccountStateLayer.ingest(), which Engine 3 reads from independently.
 *
 * Gradle dependency needed (not yet present in earlier modules):
 *   implementation("com.squareup.okhttp3:okhttp:4.12.0")
 */
class Mt5BridgeClient(
    private val wsUrl: String,           // wss://your-vps-host:port/path
    private val bridgeApiKey: String,
    internal val accountStateLayer: AccountStateLayer, // internal (not private) so tests can observe ingest() effects directly -- same testability rationale as handleInboundMessage below
    private val scope: CoroutineScope,
    private val commandTimeoutMs: Long = 10_000,
    // P1-B fix (this round, confirmed read-only-sweep finding): optional
    // observability hook, defaulting to a safe no-op so this is fully
    // non-breaking (zero existing call sites of this constructor exist in
    // this checkout, confirmed by a fresh grep -- see the chat report).
    // Fired when a message that WAS correctly identified by messageType
    // (inboundMessageType() already handles a malformed/unrecognized
    // *type* safely -- see the UNKNOWN branch below, unchanged) fails to
    // decode because its CONTENT is malformed (a bad field, a missing
    // key, an unrecognized enum value). Never wired to any trading
    // action -- purely for logging/observability; the message itself is
    // always dropped either way, hook or no hook.
    private val onMalformedInboundMessage: (messageType: InboundMessageType, raw: String, error: Throwable) -> Unit = { _, _, _ -> }
) {
    private val httpClient = OkHttpClient.Builder()
        .pingInterval(java.time.Duration.ofSeconds(20)) // WS-level keepalive, separate from any app-level heartbeat
        .build()

    private var webSocket: WebSocket? = null
    private val backoff = Backoff()
    @Volatile private var stopRequested = false
    @Volatile var isConnected: Boolean = false
        private set

    private val pendingCommands = ConcurrentHashMap<String, CompletableDeferred<ExecutionResultMessage>>()
    private val pendingStatusQueries = ConcurrentHashMap<String, CompletableDeferred<CommandStatusResponseMessage>>()

    /** Per audit item 5: real "Decision -> ack received" latency, populated only once this runs live. */
    val latencyStats = LatencyStats()

    fun start() {
        stopRequested = false
        connectOnce()
    }

    fun stop() {
        stopRequested = true
        webSocket?.close(NORMAL_CLOSURE_CODE, "Client stopping")
        webSocket = null
        // Fail any commands still awaiting a response rather than leaving callers hanging forever.
        pendingCommands.values.forEach { it.cancel() }
        pendingCommands.clear()
        pendingStatusQueries.values.forEach { it.cancel() }
        pendingStatusQueries.clear()
    }

    private fun connectOnce() {
        val request = Request.Builder()
            .url(wsUrl)
            .addHeader("Authorization", "Bearer $bridgeApiKey")
            .build()

        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                isConnected = true
                backoff.reset()
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleInboundMessage(text)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                isConnected = false
                scheduleReconnect()
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                isConnected = false
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (stopRequested) return
        scope.launch {
            delay(backoff.nextDelayMs())
            if (!stopRequested) connectOnce()
        }
    }

    /**
     * Sends an ExecutionCommand and suspends until the matching
     * EXECUTION_RESULT arrives (matched by clientCommandId) or the timeout
     * elapses. On timeout, per the audit fix, this NO LONGER just gives up —
     * it sends ONE follow-up QUERY_COMMAND_STATUS attempt to check whether
     * the result actually arrived and was simply missed (e.g. connection
     * blip right as the ack came in). Returns null ONLY if that recovery
     * attempt also comes back PENDING/UNKNOWN — meaning the outcome is
     * genuinely unresolved, not just "we stopped waiting". Callers must
     * still treat null as "unknown", never as an implicit success or failure.
     */
    suspend fun sendCommand(command: ExecutionCommand): ExecutionResultMessage? {
        val ws = webSocket
        if (!isConnected || ws == null) {
            throw IllegalStateException("Mt5BridgeClient.sendCommand() called while disconnected — check isConnected before sending, per Safety Layer: never guess.")
        }

        val outbound = ExecutionCommandMapper.toOutbound(command, System.currentTimeMillis()) ?: return null

        val deferred = CompletableDeferred<ExecutionResultMessage>()
        pendingCommands[outbound.clientCommandId] = deferred

        val sent = ws.send(BridgeJsonCodec.encodeCommand(outbound))
        if (!sent) {
            pendingCommands.remove(outbound.clientCommandId)
            throw IllegalStateException("WebSocket send() returned false (send buffer full or socket closing)")
        }

        val directResult = try {
            withTimeoutOrNull(commandTimeoutMs) { deferred.await() }
        } finally {
            pendingCommands.remove(outbound.clientCommandId)
        }
        if (directResult != null) {
            recordDecisionToAckLatency(command.decidedAtNs)
            return directResult
        }

        // Timed out — try ONE status query before giving up. Per the design
        // decision, this is a single follow-up attempt, not a retry loop.
        return try {
            val queried = queryCommandStatus(outbound.clientCommandId)?.result
            if (queried != null) recordDecisionToAckLatency(command.decidedAtNs)
            queried
        } catch (e: Exception) {
            null // status query itself failed (e.g. disconnected by now) — genuinely unknown
        }
    }

    /**
     * Records "Engine 3 decided -> Engine 4 received the ack" latency, per
     * testing-plan.md Phase 4. Uses System.nanoTime() deltas, valid because
     * both timestamps come from the same JVM process (Android app) — NOT
     * valid for comparing against EA/Bridge Service timestamps directly,
     * which are on different clocks entirely (see mt5-ea/README.md's
     * BridgeNowMs() caveat for that half of the pipeline).
     */
    private fun recordDecisionToAckLatency(decidedAtNs: Long) {
        val elapsedMs = (System.nanoTime() - decidedAtNs) / 1_000_000.0
        latencyStats.record("decision_to_ack", elapsedMs)
    }

    /**
     * Explicit status check for a previously-sent command. Used internally
     * by sendCommand()'s timeout-recovery path, and can also be called
     * directly (e.g. on reconnect, to resolve any command left dangling
     * from before a disconnect).
     */
    suspend fun queryCommandStatus(clientCommandId: String, timeoutMs: Long = 5_000): CommandStatusResponseMessage? {
        val ws = webSocket
        if (!isConnected || ws == null) return null

        val deferred = CompletableDeferred<CommandStatusResponseMessage>()
        pendingStatusQueries[clientCommandId] = deferred

        val sent = ws.send(BridgeJsonCodec.encodeStatusQuery(clientCommandId))
        if (!sent) {
            pendingStatusQueries.remove(clientCommandId)
            return null
        }

        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            pendingStatusQueries.remove(clientCommandId)
        }
    }

    /**
     * P1-B fix (this round). BEFORE this fix, a message whose messageType
     * was correctly recognized (so NOT routed to UNKNOWN below) but whose
     * CONTENT was malformed -- an unrecognized status string
     * (ExecutionStatus.valueOf() throwing), a missing required JSON key,
     * a malformed direction (TradeDirection.valueOf() throwing), etc. --
     * threw UNCAUGHT directly out of this function, called synchronously
     * from the WebSocket onMessage() callback (see connectOnce() above).
     * That is a real, confirmed asymmetry against BridgeJsonCodec.
     * inboundMessageType() just above it, which already safely catches a
     * malformed *type* and routes to UNKNOWN -- and against the Python
     * bridge_service on the other side of this exact wire protocol, which
     * wraps every analogous decode boundary in try/except with
     * log-and-continue (see bridge_service/server.py).
     *
     * Fix: each of the four typed decode+process blocks is now wrapped
     * individually. A decode/process failure in ONE block:
     *   - never escapes this function (never crashes/interrupts the
     *     WebSocket listener or any other pending command/message),
     *   - never completes a pendingCommands/pendingStatusQueries entry
     *     with a guessed or partial result (the message is dropped
     *     entirely, exactly as if it had never arrived -- the pending
     *     entry, if any, stays outstanding for sendCommand()'s own
     *     existing timeout + status-query recovery path, unchanged),
     *   - never touches accountStateLayer (a failed POSITION_EVENT/
     *     ACCOUNT_SNAPSHOT decode ingests nothing, rather than ingesting
     *     a partially-built or default-filled event),
     *   - does not alter message ROUTING: the outer `when` on
     *     inboundMessageType() is untouched: which block handles which
     *     type is exactly as before. Only what happens when a block's
     *     OWN decode throws is new.
     *   - does not affect any OTHER message: the next call to
     *     handleInboundMessage() (the next inbound message) runs exactly
     *     as if the malformed one had never happened -- see the
     *     "subsequent valid messages still processed" test.
     */
    internal fun handleInboundMessage(raw: String) {
        val type = BridgeJsonCodec.inboundMessageType(raw)
        when (type) {
            InboundMessageType.EXECUTION_RESULT -> {
                try {
                    val result = BridgeJsonCodec.decodeExecutionResult(raw)
                    pendingCommands[result.clientCommandId]?.complete(result)
                } catch (e: Exception) {
                    onMalformedInboundMessage(type, raw, e)
                }
            }
            InboundMessageType.POSITION_EVENT -> {
                try {
                    val event = BridgeJsonCodec.decodePositionEvent(raw)
                    accountStateLayer.ingest(BridgeEventMapper.toCriticalEvent(event))
                } catch (e: Exception) {
                    onMalformedInboundMessage(type, raw, e)
                }
            }
            InboundMessageType.ACCOUNT_SNAPSHOT -> {
                try {
                    val snapshot = BridgeJsonCodec.decodeAccountSnapshot(raw)
                    accountStateLayer.ingest(BridgeEventMapper.toCriticalEvent(snapshot))
                } catch (e: Exception) {
                    onMalformedInboundMessage(type, raw, e)
                }
            }
            InboundMessageType.COMMAND_STATUS_RESPONSE -> {
                try {
                    val response = BridgeJsonCodec.decodeStatusResponse(raw)
                    pendingStatusQueries[response.clientCommandId]?.complete(response)
                } catch (e: Exception) {
                    onMalformedInboundMessage(type, raw, e)
                }
            }
            InboundMessageType.UNKNOWN -> {
                // Explicit no-op with a named branch (not swallowed in an else)
                // so a future new message type is a visible gap, not silent.
                // Unchanged by this round's fix -- this case was already safe
                // (inboundMessageType() itself already catches a malformed
                // *type* and returns UNKNOWN, per its own existing try/catch).
            }
        }
    }

    companion object {
        private const val NORMAL_CLOSURE_CODE = 1000
    }
}
