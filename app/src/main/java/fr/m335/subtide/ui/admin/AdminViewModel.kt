package fr.m335.subtide.ui.admin

import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import fr.m335.subtide.data.AdminAuthProvider
import fr.m335.subtide.data.AdminCredentials
import fr.m335.subtide.data.ApiClient
import fr.m335.subtide.data.BasicAuthProvider
import fr.m335.subtide.data.PAIR_CODE_LENGTH
import fr.m335.subtide.data.PairBody
import fr.m335.subtide.data.TokenAuthProvider
import fr.m335.subtide.data.pairDeviceName
import fr.m335.subtide.data.pairErrorMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import retrofit2.HttpException
import java.io.IOException

enum class AdminLoginMode { PASSWORD, ACCESS_CODE }

data class AdminUiState(
    val loginMode: AdminLoginMode = AdminLoginMode.PASSWORD,
    val codeInput: String = "",
    val usernameInput: String = "",
    val passwordInput: String = "",
    val hasSavedCredentials: Boolean = false,
    /** The admin username, or this device's name when it was paired with an access code. */
    val connectedAs: String? = null,
    val isVerifying: Boolean = false,
    val loginError: String? = null,
    val isSkipping: Boolean = false,
    val skipMessage: String? = null,
    val skipMessageIsError: Boolean = false,
)

/** Admin panel — save/forget credentials and skip the current track, per feature 9. */
class AdminViewModel(
    private val credentials: AdminCredentials,
    private val rootUrl: String,
) : ViewModel() {
    private val _uiState = MutableStateFlow(
        AdminUiState(hasSavedCredentials = credentials.hasCredentials, connectedAs = credentials.displayName),
    )
    val uiState: StateFlow<AdminUiState> = _uiState.asStateFlow()

    fun onUsernameChange(value: String) {
        _uiState.update { it.copy(usernameInput = value) }
    }

    fun onPasswordChange(value: String) {
        _uiState.update { it.copy(passwordInput = value) }
    }

    fun onLoginModeChange(mode: AdminLoginMode) {
        _uiState.update { it.copy(loginMode = mode, loginError = null) }
    }

    /** Digits only, so a code pasted as "123 456" still fits. */
    fun onCodeChange(value: String) {
        _uiState.update { it.copy(codeInput = value.filter { c -> c in '0'..'9' }.take(PAIR_CODE_LENGTH)) }
    }

    /** Trades the access code for this device's own token. A code works once, so a refusal means asking for another. */
    fun pairWithCode() {
        val code = uiState.value.codeInput
        if (uiState.value.isVerifying) return
        if (code.length != PAIR_CODE_LENGTH) {
            _uiState.update { it.copy(loginError = "The code is $PAIR_CODE_LENGTH digits") }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isVerifying = true, loginError = null) }
            val error = try {
                redeemCode(code)
            } catch (e: HttpException) {
                pairErrorMessage(e.code(), e.response()?.errorBody()?.string())
            } catch (e: SerializationException) {
                UNEXPECTED_ANSWER
            } catch (e: IOException) {
                "Connection failed"
            }
            _uiState.update {
                if (error != null) {
                    it.copy(isVerifying = false, loginError = error)
                } else {
                    it.copy(
                        isVerifying = false,
                        hasSavedCredentials = true,
                        connectedAs = credentials.displayName,
                        codeInput = "",
                        skipMessage = null,
                    )
                }
            }
        }
    }

    /** Returns why the pairing is unusable, or null once the token is saved. */
    private suspend fun redeemCode(code: String): String? {
        val deviceName = pairDeviceName(Build.MODEL)
        val response = ApiClient.create(rootUrl).pair(PairBody(code, deviceName))
        val token = response.token ?: return UNEXPECTED_ANSWER
        if (!response.canSkip) {
            // Useless here: give the token back rather than leave a dead device in the web admin.
            revoke(TokenAuthProvider(token))
            return "Skip needs \"air\" or \"admin\" access — make a new code with \"air\" ticked"
        }
        credentials.saveToken(token, rootUrl, response.name ?: deviceName)
        return null
    }

    /** Best-effort — if the server can't be reached, the device can still be revoked from the web admin. */
    private suspend fun revoke(token: AdminAuthProvider) {
        try {
            ApiClient.createAdmin(rootUrl, token).unpair()
        } catch (e: IOException) {
            // See above.
        }
    }

    /** Verifies the pair against the server before persisting anything — a typo used to only surface as a 401 later, at Skip time. */
    fun saveCredentials() {
        val username = uiState.value.usernameInput.trim()
        val password = uiState.value.passwordInput
        if (username.isEmpty() || password.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isVerifying = true, loginError = null) }
            try {
                ApiClient.createAdmin(rootUrl, BasicAuthProvider(username, password)).verifyAdminCredentials()
                credentials.save(username, password)
                _uiState.update {
                    it.copy(
                        isVerifying = false,
                        hasSavedCredentials = true,
                        connectedAs = username,
                        usernameInput = "",
                        passwordInput = "",
                        skipMessage = null,
                    )
                }
            } catch (e: HttpException) {
                val message = when (e.code()) {
                    401 -> "Invalid admin credentials"
                    429 -> "Too many attempts — locked out, try again later"
                    else -> "Server error (${e.code()})"
                }
                _uiState.update { it.copy(isVerifying = false, loginError = message) }
            } catch (e: IOException) {
                _uiState.update { it.copy(isVerifying = false, loginError = "Connection failed") }
            }
        }
    }

    fun forgetCredentials() {
        val token = if (credentials.isPaired) credentials.authProvider(rootUrl) else null
        credentials.clear()
        _uiState.update { it.copy(hasSavedCredentials = false, connectedAs = null, skipMessage = null) }
        if (token != null) viewModelScope.launch { revoke(token) }
    }

    fun skip() {
        val isPaired = credentials.isPaired
        val authProvider = credentials.authProvider(rootUrl)
        if (authProvider == null) {
            if (isPaired) {
                _uiState.update {
                    it.copy(skipMessage = "Paired with another server — disconnect, then pair again", skipMessageIsError = true)
                }
            }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isSkipping = true, skipMessage = null) }
            try {
                val api = ApiClient.createAdmin(rootUrl, authProvider)
                api.skip()
                _uiState.update { it.copy(isSkipping = false, skipMessage = "Skipped.", skipMessageIsError = false) }
            } catch (e: HttpException) {
                val message = when (e.code()) {
                    401 -> if (isPaired) "Access revoked — disconnect, then pair again" else "Invalid admin credentials"
                    429 -> "Too many attempts — locked out, try again later"
                    else -> "Server error (${e.code()})"
                }
                _uiState.update { it.copy(isSkipping = false, skipMessage = message, skipMessageIsError = true) }
            } catch (e: IOException) {
                _uiState.update {
                    it.copy(isSkipping = false, skipMessage = "Connection failed", skipMessageIsError = true)
                }
            }
        }
    }

    private companion object {
        const val UNEXPECTED_ANSWER = "Unexpected answer from the server"
    }
}
