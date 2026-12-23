package com.lastwave.app.data.repository

import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Last.fm's account form rejects custom schemes, so the callback is a real
 * HTTPS page that immediately forwards `?token=` into the app. It is served
 * from the single Onyx Music GitHub Pages site (docs/auth-callback.html);
 * Last.fm's `cb` parameter accepts this path on the same registered domain.
 */
const val LAST_FM_AUTH_CALLBACK_URI =
    "https://leothefleo49.github.io/Onyx-Music/auth-callback.html"

/** Carries the browser redirect safely into the login ViewModel. */
@Singleton
class LastFmAuthCallbackCoordinator @Inject constructor() {
    private val _pendingToken = MutableStateFlow<String?>(null)
    val pendingToken: StateFlow<String?> = _pendingToken.asStateFlow()

    private var lastAcceptedToken: String? = null

    @Synchronized
    fun capture(intent: Intent?): Boolean {
        val uri = intent?.data ?: return false
        if ((uri.scheme != "onyxmusic" && uri.scheme != "lastwave") || uri.host != "auth-callback") return false

        val token = uri.getQueryParameter("token")?.trim().orEmpty()
        if (token.isEmpty()) return false

        if (token != lastAcceptedToken) {
            lastAcceptedToken = token
            _pendingToken.value = token
        }
        return true
    }

    @Synchronized
    fun consume(token: String) {
        if (_pendingToken.value == token) {
            _pendingToken.value = null
            lastAcceptedToken = null
        }
    }
}
