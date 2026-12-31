package fr.m335.subtide.data

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Admin access for `/dj/skip`, set up once from the admin panel and stored encrypted — never in
 * plain DataStore — per CLAUDE_CODE_PROMPT.md. Either a username/password or the device token
 * obtained with an access code, never both. Distinct from [ListenerAccess]'s stream key.
 *
 * `MasterKey`/`EncryptedSharedPreferences` are flagged deprecated in security-crypto 1.1.0 with no
 * replacement library shipped yet — still the latest stable release in the `androidx.security`
 * group — so the warning is suppressed rather than hand-rolling Tink calls ourselves.
 */
@Suppress("DEPRECATION")
class AdminCredentials(context: Context) {
    private val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    private val prefs = EncryptedSharedPreferences.create(
        context,
        "subtide_admin_credentials",
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    private val username: String? get() = prefs.getString(KEY_USERNAME, null)
    private val password: String? get() = prefs.getString(KEY_PASSWORD, null)
    private val token: String? get() = prefs.getString(KEY_TOKEN, null)

    val isPaired: Boolean get() = token != null
    val hasCredentials: Boolean get() = isPaired || (username != null && password != null)

    /** The username, or the name this device was paired under. */
    val displayName: String? get() = if (isPaired) prefs.getString(KEY_DEVICE_NAME, null) else username

    /** Reactive mirror of [hasCredentials] — lets the pager add/remove the Skip tab (feature 9). */
    private val _hasCredentials = MutableStateFlow(hasCredentials)
    val hasCredentialsFlow: StateFlow<Boolean> = _hasCredentials.asStateFlow()

    /**
     * What to sign admin requests to [rootUrl] with, or null if there is nothing usable. A token
     * belongs to the server that issued it, so it is never sent to another one.
     */
    fun authProvider(rootUrl: String): AdminAuthProvider? {
        token?.let { token ->
            return if (prefs.getString(KEY_TOKEN_SERVER, null) == rootUrl) TokenAuthProvider(token) else null
        }
        return BasicAuthProvider(username ?: return null, password ?: return null)
    }

    fun save(username: String, password: String) {
        prefs.edit()
            .remove(KEY_TOKEN).remove(KEY_TOKEN_SERVER).remove(KEY_DEVICE_NAME)
            .putString(KEY_USERNAME, username).putString(KEY_PASSWORD, password)
            .apply()
        _hasCredentials.value = true
    }

    fun saveToken(token: String, rootUrl: String, deviceName: String) {
        prefs.edit()
            .remove(KEY_USERNAME).remove(KEY_PASSWORD)
            .putString(KEY_TOKEN, token).putString(KEY_TOKEN_SERVER, rootUrl).putString(KEY_DEVICE_NAME, deviceName)
            .apply()
        _hasCredentials.value = true
    }

    fun clear() {
        prefs.edit()
            .remove(KEY_USERNAME).remove(KEY_PASSWORD)
            .remove(KEY_TOKEN).remove(KEY_TOKEN_SERVER).remove(KEY_DEVICE_NAME)
            .apply()
        _hasCredentials.value = false
    }

    private companion object {
        const val KEY_USERNAME = "username"
        const val KEY_PASSWORD = "password"
        const val KEY_TOKEN = "token"
        const val KEY_TOKEN_SERVER = "token_server"
        const val KEY_DEVICE_NAME = "device_name"
    }
}
