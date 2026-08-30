package com.trading.engine1.auth

import com.trading.engine1.core.Clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Owner: Auth (independent layer per master spec section 4)
 *
 * Responsible ONLY for:
 *   - authentication / authorization
 *   - access token / refresh token
 *   - token expiration tracking
 *   - session restoration on reconnect
 *
 * This class must NEVER be imported by Strategy, Risk, DOM, Grid, or
 * Execution code. Those layers only ever see a valid access token string
 * handed to them — they don't know or care how it was obtained.
 *
 * cTrader Open API OAuth2 token endpoint: https://connect.spotware.com/apps/token
 * (verify current URL against cTrader's official OAuth2 docs before going live).
 */
class OAuth2TokenManager(
    private val clientId: String,
    private val clientSecret: String,
    private val redirectUri: String,
    private val tokenEndpoint: String = "https://openapi.ctrader.com/apps/token",
    private val clock: Clock,
    /**
     * Called every time a NEW refresh token is issued (first exchange, or
     * any later refresh). Per cTrader's docs, the previous refresh token
     * becomes invalid the moment a new one is issued — the caller MUST
     * persist the new value immediately (EncryptedSharedPreferences/Keystore)
     * or a future app restart will fail to authenticate.
     */
    private val onSessionUpdated: (newRefreshToken: String) -> Unit = {}
) {
    @Volatile private var accessToken: String? = null
    @Volatile private var refreshToken: String? = null
    @Volatile private var expiresAtMs: Long = 0L

    /**
     * Returns a valid access token, refreshing it first if it's expired or
     * about to expire. Call this before every reconnect / session restore —
     * never cache the token yourself outside this class.
     */
    suspend fun getValidAccessToken(): String {
        val current = accessToken
        val refresh = refreshToken
        return if (current != null && clock.nowMs() < expiresAtMs - EXPIRY_SAFETY_MARGIN_MS) {
            current
        } else if (refresh != null) {
            refreshAccessToken(refresh)
        } else {
            throw IllegalStateException(
                "No valid or refreshable token available — run the OAuth2 " +
                "authorization-code flow first via exchangeAuthorizationCode()."
            )
        }
    }

    /**
     * Builds the URL to open in a browser/WebView for the ONE-TIME manual
     * authorization step. The user logs into cTrader there, approves the
     * app, and gets redirected to [redirectUri] with a `?code=...` query
     * param. Pass that code to [exchangeAuthorizationCode] IMMEDIATELY —
     * the code is valid for ONLY 1 MINUTE per cTrader's official docs, not
     * "a few minutes". Call exchangeAuthorizationCode() as soon as the
     * redirect callback arrives, with no intermediate delay (no waiting on
     * user confirmation screens, etc).
     *
     * Official endpoint (verified against current cTrader docs):
     * https://id.ctrader.com/my/settings/openapi/grantingaccess/
     */
    fun buildAuthorizationUrl(scope: String = "accounts"): String {
        return "https://id.ctrader.com/my/settings/openapi/grantingaccess/" +
            "?client_id=" + urlEncode(clientId) +
            "&redirect_uri=" + urlEncode(redirectUri) +
            "&scope=" + urlEncode(scope) +
            "&product=web"
    }

    /**
     * Seeds an already-obtained refresh token (e.g. saved from a previous
     * manual authorization) so the app can skip exchangeAuthorizationCode()
     * entirely on startup and go straight to refreshAccessToken() the first
     * time getValidAccessToken() is called.
     *
     * Pass a cached [accessToken] + [accessExpiresAtMs] too if you saved
     * them, to avoid an unnecessary refresh call on every cold start — but
     * it's safe to omit them; getValidAccessToken() will just refresh
     * immediately in that case.
     *
     * This does NOT contact the network — it only primes local state.
     */
    fun restoreSession(
        refreshToken: String,
        accessToken: String? = null,
        accessExpiresAtMs: Long? = null
    ) {
        this.refreshToken = refreshToken
        this.accessToken = accessToken
        this.expiresAtMs = accessExpiresAtMs ?: 0L // 0L forces an immediate refresh if accessToken is also null/stale
    }

    /** True once a refresh token is available (seeded or obtained), i.e. getValidAccessToken() can succeed. */
    fun hasSession(): Boolean = refreshToken != null

    /**
     * Exposed for ProtoOAApplicationAuthReq, which needs the raw client
     * credentials (not the OAuth access token) — this is a different auth
     * step in cTrader's sequence. Kept as narrow accessors rather than
     * making clientId/clientSecret public outright.
     */
    fun clientIdForAppAuth(): String = clientId
    fun clientSecretForAppAuth(): String = clientSecret

    /** Step 1 of OAuth2: exchange the one-time authorization code (from the redirect) for tokens. */
    suspend fun exchangeAuthorizationCode(authorizationCode: String): String = withContext(Dispatchers.IO) {
        val body = "grant_type=authorization_code" +
            "&code=" + urlEncode(authorizationCode) +
            "&redirect_uri=" + urlEncode(redirectUri) +
            "&client_id=" + urlEncode(clientId) +
            "&client_secret=" + urlEncode(clientSecret)
        postForToken(body)
    }

    private suspend fun refreshAccessToken(refreshToken: String): String = withContext(Dispatchers.IO) {
        val body = "grant_type=refresh_token" +
            "&refresh_token=" + urlEncode(refreshToken) +
            "&client_id=" + urlEncode(clientId) +
            "&client_secret=" + urlEncode(clientSecret)
        postForToken(body)
    }

    /** application/x-www-form-urlencoded requires percent-encoding for EVERY value — client secrets and
     * authorization codes routinely contain +, /, =, and other characters that break an unencoded body. */
    private fun urlEncode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun postForToken(formBody: String): String {
        val conn = URL(tokenEndpoint).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.outputStream.use { it.write(formBody.toByteArray(StandardCharsets.UTF_8)) }

            val responseCode = conn.responseCode
            val stream = if (responseCode in 200..299) conn.inputStream else conn.errorStream
            val responseText = stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }

            if (responseCode !in 200..299) {
                throw OAuth2Exception("Token endpoint returned HTTP $responseCode: $responseText")
            }

            val json = JSONObject(responseText)
            val newAccessToken = json.getString("access_token")
            val newRefreshToken = json.optString("refresh_token", refreshToken)
            val expiresInSec = json.optLong("expires_in", DEFAULT_EXPIRY_SEC)

            accessToken = newAccessToken
            this.refreshToken = newRefreshToken
            expiresAtMs = clock.nowMs() + expiresInSec * 1000

            // Critical per cTrader docs: the old refresh token is now dead.
            // Fire this synchronously, before returning, so a crash right
            // after this call can't lose the new token silently.
            onSessionUpdated(newRefreshToken)

            return newAccessToken
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val EXPIRY_SAFETY_MARGIN_MS = 60_000L // refresh 60s before actual expiry
        private const val DEFAULT_EXPIRY_SEC = 2_628_000L // ~30 days per cTrader's documented default access token lifetime — the actual "expires_in" field from the response always takes priority; this is only a fallback
    }
}

class OAuth2Exception(message: String) : Exception(message)

/*
 * NOTE (per audit — real .proto review): cTrader officially supports TWO
 * refresh paths:
 *   1. HTTP POST to openapi.ctrader.com/apps/token, grant_type=refresh_token
 *      (implemented above, kept as the PRIMARY path per project decision)
 *   2. ProtoOARefreshTokenReq/Res over the same Open API socket connection
 *      (documented in OpenApiMessages.proto, NOT implemented — left as a
 *      swappable alternative if a future need arises to keep token refresh
 *      inside the socket protocol instead of a separate HTTP call)
 * Both are officially valid; this is a deliberate choice, not an oversight.
 */
