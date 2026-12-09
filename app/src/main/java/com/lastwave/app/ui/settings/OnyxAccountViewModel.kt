package com.lastwave.app.ui.settings

import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lastwave.app.data.onyx.OnyxAccountState
import com.lastwave.app.data.onyx.OnyxAccountStore
import com.lastwave.app.data.onyx.OnyxHubApi
import com.lastwave.app.data.onyx.OnyxPairCodeResponse
import com.lastwave.app.data.onyx.OnyxSyncManager
import com.lastwave.app.data.onyx.OnyxSyncStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class OnyxAccountUiState(
    val busy: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
)

@HiltViewModel
class OnyxAccountViewModel @Inject constructor(
    private val api: OnyxHubApi,
    private val store: OnyxAccountStore,
    private val syncManager: OnyxSyncManager,
) : ViewModel() {
    val account: StateFlow<OnyxAccountState> = store.state.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = OnyxAccountState(),
    )
    val syncStatus: StateFlow<OnyxSyncStatus> = syncManager.status
    private val _ui = MutableStateFlow(OnyxAccountUiState())
    val ui: StateFlow<OnyxAccountUiState> = _ui.asStateFlow()
    private val _pairInfo = MutableStateFlow<OnyxPairCodeResponse?>(null)
    val pairInfo: StateFlow<OnyxPairCodeResponse?> = _pairInfo.asStateFlow()

    fun signIn(
        rawUrl: String,
        username: String,
        password: String,
        createAccount: Boolean,
        displayName: String,
    ) {
        if (_ui.value.busy) return
        val baseUrl = api.normalizeBaseUrl(rawUrl)
        val user = username.trim()
        if (baseUrl.isBlank()) {
            _ui.update { it.copy(error = "Enter your PC's Onyx Hub address") }
            return
        }
        if (user.isBlank() || password.length < 8) {
            _ui.update { it.copy(error = "Enter a username and a password of at least 8 characters") }
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(busy = true, error = null, notice = null) }
            runCatching {
                if (createAccount) {
                    api.register(
                        baseUrl = baseUrl,
                        username = user,
                        password = password,
                        displayName = displayName.trim().ifBlank { user },
                        deviceName = deviceName(),
                    )
                } else {
                    api.login(
                        baseUrl = baseUrl,
                        username = user,
                        password = password,
                        deviceName = deviceName(),
                    )
                }
            }.onSuccess { session ->
                store.saveSession(baseUrl, session, session.server?.urls.orEmpty())
                syncManager.restart()
                _ui.update {
                    it.copy(
                        busy = false,
                        notice = if (createAccount) "Onyx account created" else "Signed in",
                    )
                }
            }.onFailure { error ->
                _ui.update {
                    it.copy(
                        busy = false,
                        error = friendly(error),
                    )
                }
            }
        }
    }

    fun quickPair() {
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.update { it.copy(busy = true, error = null, notice = "Looking for Onyx Hub on this Wi-Fi…") }
            val hub = runCatching { api.discoverNearby() }.getOrNull()
            if (hub == null) {
                _ui.update {
                    it.copy(
                        busy = false,
                        notice = null,
                        error = "No nearby Onyx Hub. Keep the PC and phone on the same Wi-Fi, or use the address and code.",
                    )
                }
                return@launch
            }
            if (!hub.pair || hub.code.isBlank()) {
                _ui.update {
                    it.copy(
                        busy = false,
                        notice = null,
                        error = "Onyx Hub is nearby, but it has no account yet. Create your account in Onyx Desktop → Settings → Integrations → Onyx Account & Sync.",
                    )
                }
                return@launch
            }
            val urls = hub.urls
            val baseUrl = urls.firstOrNull { serverUrlPriority(it) <= 2 }
                ?: urls.firstOrNull { serverUrlPriority(it) < 9 }
                ?: urls.firstOrNull()
            if (baseUrl == null) {
                _ui.update { it.copy(busy = false, error = "Onyx Hub replied without an address") }
                return@launch
            }
            runCatching {
                api.claimPair(baseUrl, hub.code, deviceName())
            }.onSuccess { session ->
                store.saveSession(baseUrl, session, urls)
                syncManager.restart()
                _ui.update {
                    it.copy(
                        busy = false,
                        notice = "Quick-paired with ${hub.accountName.ifBlank { "Onyx Hub" }}",
                    )
                }
            }.onFailure { error ->
                _ui.update { it.copy(busy = false, error = friendly(error)) }
            }
        }
    }

    private fun serverUrlPriority(url: String): Int {
        val host = url.substringAfter("://", url).substringBefore('/').substringBefore(':')
        return when {
            host.startsWith("192.168.") -> 0
            host.startsWith("10.") -> 1
            host.startsWith("100.") -> 3
            host.matches(Regex("172\\.(1[6-9]|2[0-9]|3[01])\\..*")) -> 4
            else -> 9
        }
    }

    fun pair(rawUrl: String, code: String) {
        if (_ui.value.busy) return
        val baseUrl = api.normalizeBaseUrl(rawUrl)
        val cleanCode = code.filter(Char::isDigit)
        if (baseUrl.isBlank() || cleanCode.length != 8) {
            _ui.update { it.copy(error = "Enter the Hub address and the 8-digit code from Onyx Desktop") }
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(busy = true, error = null, notice = null) }
            runCatching {
                api.claimPair(baseUrl, cleanCode, deviceName())
            }.onSuccess { session ->
                store.saveSession(baseUrl, session)
                syncManager.restart()
                _ui.update { it.copy(busy = false, notice = "This phone is paired with Onyx Hub") }
            }.onFailure { error ->
                _ui.update { it.copy(busy = false, error = friendly(error)) }
            }
        }
    }

    private fun deviceName(): String = listOf(Build.MANUFACTURER, Build.MODEL)
        .filter { it.isNotBlank() && !it.equals("unknown", true) }
        .joinToString(" ")
        .ifBlank { "Android phone" }

    fun signOut() {
        viewModelScope.launch {
            _pairInfo.value = null
            store.clearSession()
            syncManager.restart()
            _ui.update { it.copy(error = null, notice = "Signed out") }
        }
    }

    fun createPairCode() {
        if (_ui.value.busy) return
        viewModelScope.launch {
            val state = store.state.first()
            if (!state.isSignedIn) return@launch
            _ui.update { it.copy(busy = true, error = null, notice = null) }
            runCatching { api.startPairing(state.baseUrl, state.token) }
                .onSuccess { info ->
                    _pairInfo.value = info
                    _ui.update { it.copy(busy = false, notice = "Pairing code ready") }
                }
                .onFailure { error ->
                    _ui.update { it.copy(busy = false, error = friendly(error)) }
                }
        }
    }

    fun clearPairCode() {
        _pairInfo.value = null
    }

    fun syncNow() = syncManager.syncNow()

    fun uploadMusicNow() = syncManager.uploadMusicNow()

    fun setSyncMusic(enabled: Boolean) {
        viewModelScope.launch {
            store.setSyncMusic(enabled)
            syncManager.restart()
        }
    }

    fun setWifiOnly(enabled: Boolean) {
        viewModelScope.launch { store.setWifiOnly(enabled) }
    }

    fun setSyncEnabled(enabled: Boolean) {
        viewModelScope.launch {
            store.setEnabled(enabled)
            syncManager.restart()
        }
    }

    fun clearMessage() {
        _ui.update { it.copy(error = null, notice = null) }
    }

    private fun friendly(error: Throwable): String {
        val message = error.message.orEmpty()
        return when {
            message.contains("not signed in", true) -> "This device was signed out on Onyx Hub"
            message.contains("wrong username", true) -> "Wrong username or password"
            message.contains("already taken", true) -> "That username is already taken"
            message.contains("Failed to connect", true) ||
                message.contains("timeout", true) ||
                message.contains("unreachable", true) -> "Can't reach Onyx Hub. Make sure the PC is on and on the same Wi-Fi."
            message.isBlank() -> "Onyx Hub request failed"
            else -> message.take(220)
        }
    }
}
