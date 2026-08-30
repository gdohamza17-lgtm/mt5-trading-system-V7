package com.trading.engine1.auth

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Owner: Auth persistence — the ONE place allowed to read/write the refresh
 * token to disk. Uses Android's EncryptedSharedPreferences (AES256-GCM,
 * key held in the platform Keystore) rather than plain SharedPreferences,
 * since a leaked refresh token is equivalent to a leaked login session.
 *
 * Requires this Gradle dependency (add to build.gradle.kts):
 *   implementation("androidx.security:security-crypto:1.1.0-alpha06")
 *
 * FIXES a real gap from the earlier design: OAuth2TokenManager's
 * onSessionUpdated callback existed, but nothing ever actually persisted
 * the value it received — it was a TODO comment. This class is that
 * missing persistence, wired into Engine1Bootstrap below.
 */
class SecureTokenStore(context: Context) {
    private val prefs: SharedPreferences

    init {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        prefs = EncryptedSharedPreferences.create(
            context,
            PREFS_FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    /** Called both after the first-time authorization exchange AND after every refresh — same code path either way. */
    fun saveRefreshToken(refreshToken: String) {
        prefs.edit().putString(KEY_REFRESH_TOKEN, refreshToken).apply()
    }

    fun loadRefreshToken(): String? = prefs.getString(KEY_REFRESH_TOKEN, null)

    fun clear() {
        prefs.edit().remove(KEY_REFRESH_TOKEN).apply()
    }

    companion object {
        private const val PREFS_FILE_NAME = "engine1_oauth_secure_prefs"
        private const val KEY_REFRESH_TOKEN = "ctrader_refresh_token"
    }
}
