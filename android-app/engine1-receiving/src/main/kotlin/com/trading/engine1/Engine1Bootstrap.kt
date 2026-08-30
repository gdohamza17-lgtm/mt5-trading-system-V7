package com.trading.engine1

import android.content.Context
import com.trading.engine1.auth.OAuth2TokenManager
import com.trading.engine1.auth.SecureTokenStore
import com.trading.engine1.core.EventBus
import com.trading.engine1.core.SystemClock
import com.trading.engine1.transport.CTraderSocketClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers

/**
 * Owner: Application composition root.
 *
 * FIXED (per audit): refresh token persistence used to be a TODO comment —
 * now SecureTokenStore actually writes it to EncryptedSharedPreferences,
 * wired into BOTH the first-time authorization path AND every subsequent
 * refresh (onSessionUpdated), via the same single save call so there is
 * only one persistence code path to get right.
 */
class Engine1Bootstrap(private val appContext: Context) {

    // --- Replace with values from your cTrader app portal (Credentials tab) ---
    private val clientId = "YOUR_CLIENT_ID_FROM_CREDENTIALS_TAB"
    private val clientSecret = "YOUR_CLIENT_SECRET_FROM_CREDENTIALS_TAB"
    private val redirectUri = "YOUR_REGISTERED_REDIRECT_URI"

    // Verify host/port against cTrader's current Open API docs before going live.
    private val hostDemo = "demo.ctraderapi.com"
    private val hostLive = "live.ctraderapi.com"
    private val port = 5035

    private val tokenStore = SecureTokenStore(appContext)

    private fun buildTokenManager(clock: SystemClock = SystemClock()): OAuth2TokenManager =
        OAuth2TokenManager(
            clientId = clientId,
            clientSecret = clientSecret,
            redirectUri = redirectUri,
            clock = clock,
            onSessionUpdated = { newRefreshToken -> tokenStore.saveRefreshToken(newRefreshToken) }
        )

    /** ONE-TIME SETUP, step 1: URL to open in a browser. */
    fun getAuthorizationUrl(): String = buildTokenManager().buildAuthorizationUrl()

    /**
     * ONE-TIME SETUP, step 2: exchange the authorization code. Persistence
     * now happens AUTOMATICALLY via onSessionUpdated — no separate manual
     * save step needed, and no way to forget it, because it's the same
     * callback used on every later refresh too.
     */
    suspend fun completeFirstTimeAuthorization(authorizationCode: String): String {
        val tokenManager = buildTokenManager()
        return tokenManager.exchangeAuthorizationCode(authorizationCode)
    }

    /** True if a previously-persisted session exists — call this before deciding whether to show the auth URL. */
    fun hasStoredSession(): Boolean = tokenStore.loadRefreshToken() != null

    /**
     * NORMAL STARTUP: loads the persisted refresh token internally — the
     * caller no longer passes it in, closing the gap where a caller could
     * forget to load it correctly.
     *
     * AUDIT FIX (P0-1, EventBus split): this used to construct its own
     * private `EventBus()` internally and hand it only to [MarketDataLayer]
     * — never returning or exposing it. Any caller (CompositionRoot) that
     * had constructed a SEPARATE EventBus and subscribed to ITS `.market`
     * flow would never see anything Engine1 published, because Engine1 was
     * publishing into a different, unreachable instance. The fix is the
     * smallest possible: accept the EventBus the caller wants shared as a
     * parameter (defaulting to a fresh one only for callers who don't need
     * to share, e.g. isolated tests), and use exactly that instance here —
     * never construct a second one internally.
     */
    fun start(
        useLiveHost: Boolean,
        symbols: List<String> = listOf("XAUUSD"),
        eventBus: EventBus = EventBus()
    ): CTraderSocketClient {
        val savedRefreshToken = tokenStore.loadRefreshToken()
            ?: throw IllegalStateException(
                "No stored session — call getAuthorizationUrl() + completeFirstTimeAuthorization() first."
            )

        val clock = SystemClock()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val tokenManager = buildTokenManager(clock)
        tokenManager.restoreSession(refreshToken = savedRefreshToken)

        val marketDataLayer = MarketDataLayer(eventBus)

        val client = CTraderSocketClient(
            host = if (useLiveHost) hostLive else hostDemo,
            port = port,
            clock = clock,
            tokenManager = tokenManager,
            marketDataLayer = marketDataLayer,
            scope = scope,
            symbolsToSubscribe = symbols
        )

        client.start()
        return client
    }
}
