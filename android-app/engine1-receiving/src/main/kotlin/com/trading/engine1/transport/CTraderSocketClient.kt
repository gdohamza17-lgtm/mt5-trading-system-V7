package com.trading.engine1.transport

import com.trading.engine1.MarketDataLayer
import com.trading.engine1.auth.OAuth2TokenManager
import com.trading.engine1.codec.ProtoCommonPayloadTypes
import com.trading.engine1.codec.ProtoDecodeException
import com.trading.engine1.codec.ProtoMessageCodec
import com.trading.engine1.codec.ProtoOAPayloadTypes
import com.trading.engine1.core.Clock
import com.trading.engine1.core.ConnectionState
import com.trading.engine1.core.EventEnvelope
import com.trading.engine1.core.RawWireEvent
import com.trading.engine1.symbols.SymbolRegistry
import com.xtrader.protocol.openapi.v2.ProtoOAAccountAuthReq
import com.xtrader.protocol.openapi.v2.ProtoOAAccountAuthRes
import com.xtrader.protocol.openapi.v2.ProtoOAApplicationAuthReq
import com.xtrader.protocol.openapi.v2.ProtoOAGetAccountListByAccessTokenReq
import com.xtrader.protocol.openapi.v2.ProtoOAGetAccountListByAccessTokenRes
import com.xtrader.protocol.openapi.v2.ProtoOASubscribeDepthQuotesReq
import com.xtrader.protocol.openapi.v2.ProtoOASubscribeSpotsReq
import com.xtrader.protocol.openapi.v2.ProtoOASymbolsListReq
import com.xtrader.protocol.openapi.v2.ProtoOASymbolsListRes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Owner: Receiving region — top-level entry point for Engine 1.
 *
 * REAL BINDING (per audit — protoc output confirmed and verified field-by-
 * field against the official .proto source). Every request/response
 * message below uses the actual generated builder/getter API — no
 * placeholder maps, no guessed field names.
 *
 * CONNECTION SEQUENCE (unchanged from the design, now with real messages):
 *   TCP/TLS connect
 *        v
 *   ProtoOAApplicationAuthReq   (app-level auth using clientId/clientSecret)
 *        v
 *   ProtoOAGetAccountListByAccessTokenReq   (using the OAuth access token)
 *        v
 *   pick ctidTraderAccountId from the response
 *        v
 *   ProtoOAAccountAuthReq   (per-account auth)
 *        v
 *   ProtoOASymbolsListReq   (resolves symbolName <-> symbolId — SymbolRegistry)
 *        v
 *   NOW subscribe to spots/depth (by symbolId) and expect market/critical events
 */
class CTraderSocketClient(
    host: String,
    port: Int,
    private val clock: Clock,
    private val tokenManager: OAuth2TokenManager,
    private val marketDataLayer: MarketDataLayer,
    private val scope: CoroutineScope,
    private val symbolsToSubscribe: List<String> = emptyList()
) {
    private val transport = TcpTlsSocketTransport(host, port)
    private val frameCodec = FrameCodec(clock)
    private val protoCodec = ProtoMessageCodec()
    private val outboundQueue = OutboundQueue()

    /** Exposed read-only so QuoteNormalizer (Engine 2 ingress) can resolve symbolId -> symbolName. */
    val symbolRegistry = SymbolRegistry()

    private var sequenceCounter = 0L
    @Volatile var connectionState: ConnectionState = ConnectionState.DISCONNECTED
        private set

    enum class SessionStage { NONE, APP_AUTHENTICATING, APP_AUTHENTICATED, FETCHING_ACCOUNTS, ACCOUNT_AUTHENTICATING, RESOLVING_SYMBOLS, READY }
    @Volatile var sessionStage: SessionStage = SessionStage.NONE
        private set

    @Volatile private var ctidTraderAccountId: Long? = null

    private val supervisor = ConnectionSupervisor(
        transport = transport,
        scope = scope,
        onStateChange = ::handleStateChange,
        onBytes = ::handleRawBytes,
        sendHeartbeatFrame = ::sendHeartbeat
    )

    fun start() {
        supervisor.start()
        scope.launch { writeLoop() }
    }

    fun stop() {
        supervisor.stop()
        outboundQueue.close()
        sessionStage = SessionStage.NONE
        ctidTraderAccountId = null
    }

    private fun handleStateChange(state: ConnectionState) {
        connectionState = state
        if (state == ConnectionState.CONNECTED) {
            scope.launch { sendApplicationAuth() }
        } else {
            sessionStage = SessionStage.NONE
        }
    }

    // --- Outbound: real message building ---

    private suspend fun sendApplicationAuth() {
        sessionStage = SessionStage.APP_AUTHENTICATING
        val req = ProtoOAApplicationAuthReq.newBuilder()
            .setClientId(tokenManager.clientIdForAppAuth())
            .setClientSecret(tokenManager.clientSecretForAppAuth())
            .build()
        send(ProtoOAPayloadTypes.APPLICATION_AUTH_REQ, req.toByteArray())
    }

    private suspend fun requestAccountList() {
        sessionStage = SessionStage.FETCHING_ACCOUNTS
        val accessToken = tokenManager.getValidAccessToken()
        val req = ProtoOAGetAccountListByAccessTokenReq.newBuilder()
            .setAccessToken(accessToken)
            .build()
        send(ProtoOAPayloadTypes.GET_ACCOUNTS_BY_ACCESS_TOKEN_REQ, req.toByteArray())
    }

    private suspend fun authenticateAccount(accountId: Long) {
        sessionStage = SessionStage.ACCOUNT_AUTHENTICATING
        val accessToken = tokenManager.getValidAccessToken()
        val req = ProtoOAAccountAuthReq.newBuilder()
            .setCtidTraderAccountId(accountId)
            .setAccessToken(accessToken)
            .build()
        send(ProtoOAPayloadTypes.ACCOUNT_AUTH_REQ, req.toByteArray())
    }

    private suspend fun requestSymbolsList() {
        val accountId = ctidTraderAccountId ?: run { sessionStage = SessionStage.NONE; return }
        sessionStage = SessionStage.RESOLVING_SYMBOLS
        val req = ProtoOASymbolsListReq.newBuilder()
            .setCtidTraderAccountId(accountId)
            .setIncludeArchivedSymbols(false)
            .build()
        send(ProtoOAPayloadTypes.SYMBOLS_LIST_REQ, req.toByteArray())
    }

    private suspend fun subscribeSymbols() {
        if (symbolsToSubscribe.isEmpty()) return
        val accountId = ctidTraderAccountId ?: return

        for (symbolName in symbolsToSubscribe) {
            val symbolId = symbolRegistry.idFor(symbolName)
            if (symbolId == null) {
                println("CTraderSocketClient: cannot subscribe to '$symbolName' — not found in SymbolRegistry (${symbolRegistry.knownSymbolCount()} known symbols)")
                continue
            }

            val spotsReq = ProtoOASubscribeSpotsReq.newBuilder()
                .setCtidTraderAccountId(accountId)
                .addSymbolId(symbolId)
                .build()
            send(ProtoOAPayloadTypes.SUBSCRIBE_SPOTS_REQ, spotsReq.toByteArray())

            val depthReq = ProtoOASubscribeDepthQuotesReq.newBuilder()
                .setCtidTraderAccountId(accountId)
                .addSymbolId(symbolId)
                .build()
            send(ProtoOAPayloadTypes.SUBSCRIBE_DEPTH_QUOTES_REQ, depthReq.toByteArray())
        }
    }

    private suspend fun send(payloadType: Int, innerBytes: ByteArray) {
        outboundQueue.sendNormal(protoCodec.encode(payloadType, innerBytes))
    }

    private suspend fun sendHeartbeat() {
        // Heartbeat carries no inner payload — an empty ProtoMessage with just the payloadType is valid per the .proto (payload field is optional).
        outboundQueue.sendHeartbeat(protoCodec.encode(ProtoCommonPayloadTypes.HEARTBEAT_EVENT, ByteArray(0)))
    }

    // --- Inbound: real message dispatch ---

    private fun handleRawBytes(bytes: ByteArray, offset: Int, length: Int) {
        val frames = frameCodec.onBytesReceived(bytes, offset, length)
        for (frame in frames) {
            val decoded = try {
                protoCodec.decodeEnvelope(frame)
            } catch (e: ProtoDecodeException) {
                // Explicit, visible failure — never silent. A malformed outer
                // envelope means something is seriously wrong with framing
                // or the connection; log and drop this frame rather than crash the read loop.
                println("CTraderSocketClient: ${e.message}")
                continue
            }

            when (decoded.payloadType) {
                ProtoOAPayloadTypes.APPLICATION_AUTH_RES -> scope.launch { onApplicationAuthResponse() }
                ProtoOAPayloadTypes.GET_ACCOUNTS_BY_ACCESS_TOKEN_RES -> handleAccountListResponse(decoded.innerBytes)
                ProtoOAPayloadTypes.ACCOUNT_AUTH_RES -> scope.launch { onAccountAuthResponse() }
                ProtoOAPayloadTypes.SYMBOLS_LIST_RES -> handleSymbolsListResponse(decoded.innerBytes)
                ProtoCommonPayloadTypes.HEARTBEAT_EVENT -> { /* connection alive — no action needed beyond the read itself */ }
                ProtoCommonPayloadTypes.ERROR_RES -> {
                    // Per Safety Layer: never swallow errors silently.
                    println("CTraderSocketClient: received ERROR_RES (payloadType=50), ${decoded.innerBytes.size} bytes — inspect via ProtoErrorRes.parseFrom() if needed")
                }
                else -> {
                    // Everything else (SPOT_EVENT, DEPTH_EVENT, account/position/
                    // order events if subscribed) crosses Bridge 1 as-is —
                    // QuoteNormalizer (Engine 2 ingress) does the specific parse.
                    routeAsRawWireEvent(decoded.payloadType, decoded.innerBytes)
                }
            }
        }
    }

    private fun handleAccountListResponse(innerBytes: ByteArray) {
        val res = ProtoOAGetAccountListByAccessTokenRes.parseFrom(innerBytes)
        val account = res.ctidTraderAccountList.firstOrNull()
        if (account == null) {
            println("CTraderSocketClient: GetAccountListByAccessTokenRes returned zero accounts — cannot proceed")
            sessionStage = SessionStage.NONE
            return
        }
        onAccountListResponse(account.ctidTraderAccountId)
    }

    private fun handleSymbolsListResponse(innerBytes: ByteArray) {
        val res = ProtoOASymbolsListRes.parseFrom(innerBytes)
        // NOTE: the field is `symbol` (repeated ProtoOALightSymbol), confirmed
        // literally from the .proto — NOT ProtoOASymbol, which is a separate,
        // more detailed message used elsewhere (e.g. GetSymbolByIdRes).
        val pairs = res.symbolList.map { it.symbolId to it.symbolName }
        onSymbolsListResponse(pairs)
    }

    private fun onApplicationAuthResponse() {
        sessionStage = SessionStage.APP_AUTHENTICATED
        scope.launch { requestAccountList() }
    }

    private fun onAccountListResponse(accountId: Long) {
        ctidTraderAccountId = accountId
        scope.launch { authenticateAccount(accountId) }
    }

    private fun onAccountAuthResponse() {
        sessionStage = SessionStage.RESOLVING_SYMBOLS
        connectionState = ConnectionState.AUTHENTICATED
        scope.launch { requestSymbolsList() }
    }

    private fun onSymbolsListResponse(symbols: List<Pair<Long, String>>) {
        for ((id, name) in symbols) symbolRegistry.register(id, name)
        sessionStage = SessionStage.READY
        scope.launch { subscribeSymbols() }
    }

    private fun routeAsRawWireEvent(payloadType: Int, innerBytes: ByteArray) {
        val envelope = EventEnvelope(
            exchangeTs = null, // populated at Engine 2 if the specific message carries a timestamp field (ProtoOASpotEvent does)
            receivedAtMs = clock.nowMs(),
            receivedAtNs = clock.monotonicNs(),
            sequenceId = nextSequence(),
            streamId = "ctrader-raw",
            payload = Unit
        )
        val event = RawWireEvent.UnmappedProto(payloadType, envelope, innerBytes)
        // Everything not yet critical-lane-classified routes through the
        // non-blocking market path (HOT PATH stays intact). cTrader-side
        // account/position/order events, if ever subscribed, would need
        // explicit critical-lane routing here — currently unused since
        // AccountState/GridState truth comes from the MT5 bridge (Engine 4),
        // not cTrader, per the confirmed execution-venue decision.
        marketDataLayer.onRawMarketEvent(event)
    }

    private fun nextSequence(): Long = sequenceCounter++

    private suspend fun writeLoop() {
        while (true) {
            val bytes = outboundQueue.next()
            val framed = withLengthPrefix(bytes)
            transport.write(framed)
        }
    }

    private fun withLengthPrefix(payload: ByteArray): ByteArray {
        val out = ByteArray(FrameCodec.LENGTH_PREFIX_BYTES + payload.size)
        out[0] = (payload.size ushr 24).toByte()
        out[1] = (payload.size ushr 16).toByte()
        out[2] = (payload.size ushr 8).toByte()
        out[3] = payload.size.toByte()
        System.arraycopy(payload, 0, out, FrameCodec.LENGTH_PREFIX_BYTES, payload.size)
        return out
    }
}
