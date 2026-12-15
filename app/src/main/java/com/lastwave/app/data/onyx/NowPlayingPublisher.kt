package com.lastwave.app.data.onyx

import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.lastwave.app.playback.MusicPlayer
import com.lastwave.app.playback.PlaybackBeacon
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Publishes the phone's live playback state. The fast path is the in-memory
 * Hub beacon (one tiny request every few seconds while audio is playing);
 * the DataStore copy is only a low-frequency fallback for older clients.
 * State changes (track switch, play/pause, seek) still publish immediately.
 */
@Singleton
class NowPlayingPublisher @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dataStore: DataStore<Preferences>,
    private val player: MusicPlayer,
    private val accountStore: OnyxAccountStore,
    private val api: OnyxHubApi,
    private val scope: CoroutineScope,
) {
    private val started = AtomicBoolean(false)
    private val postInFlight = AtomicBoolean(false)
    private val writeMutex = Mutex()
    @Volatile private var lastPostedPositionMs = -1L

    fun start() {
        if (!started.compareAndSet(false, true)) return

        scope.launch(Dispatchers.IO) {
            player.state
                .map { state ->
                    val track = state.current
                    listOf(
                        track?.title,
                        track?.artist,
                        track?.album,
                        track?.videoId,
                        track?.artworkUrl,
                        state.isPlaying,
                        state.durationMs,
                    )
                }
                .distinctUntilChanged()
                .collect { publish() }
        }

        // Live progress: a small beacon every four seconds while audio is
        // playing (remote UIs interpolate between beats). Paused players send
        // nothing, which keeps the radio idle in the background.
        scope.launch(Dispatchers.IO) {
            while (true) {
                delay(4_000L)
                val state = player.state.value
                if (state.isPlaying) postLive()
            }
        }

        // Low-frequency fallback for clients that only read sync documents.
        scope.launch(Dispatchers.IO) {
            while (true) {
                delay(30_000L)
                if (player.state.value.current != null) publish(includeLive = false)
            }
        }
    }

    private suspend fun publish(includeLive: Boolean = true) {
        writeMutex.withLock {
            val payload = payload()
            runCatching {
                dataStore.edit { prefs -> prefs[NOW_PLAYING_KEY] = payload }
            }
        }
        if (includeLive) postLive()
    }

    private fun postLive() {
        if (!postInFlight.compareAndSet(false, true)) return
        lastPostedPositionMs = player.progressState.value.positionMs
        scope.launch(Dispatchers.IO) {
            try {
                val state = accountStore.state.first()
                if (!state.isSignedIn || state.baseUrl.isBlank()) return@launch
                runCatching {
                    api.postNowPlaying(state.baseUrl, state.token, payload())
                }
            } finally {
                postInFlight.set(false)
            }
        }
    }

    private fun payload(): String {
        val state = player.state.value
        val track = state.current
        // Only trust the service beacon for interpolation when it is fresh
        // (the service refreshes it every second) and audio is genuinely
        // advancing. A stale beacon + isBuffering previously made paused or
        // buffering playback look like it was still moving on the other device.
        val beaconFresh = PlaybackBeacon.state?.takeIf {
            it.current != null && state.isPlaying && !state.isBuffering &&
                SystemClock.elapsedRealtime() - PlaybackBeacon.updatedAtElapsedMs < 2_500L
        }
        val position = if (beaconFresh != null) {
            PlaybackBeacon.currentPositionMs()
        } else {
            player.progressState.value.positionMs
        }
        val playing = state.isPlaying && !state.isBuffering && state.error == null
        return buildJsonObject {
            put("device", deviceName())
            put("hasTrack", track != null)
            put("title", track?.title.orEmpty())
            put("artist", track?.artist.orEmpty())
            put("album", track?.album.orEmpty())
            put("videoId", track?.videoId.orEmpty())
            put("artworkUrl", track?.artworkUrl.orEmpty())
            put("durationMs", state.durationMs.takeIf { it > 0 } ?: track?.durationMs ?: 0L)
            put("positionMs", position)
            put("isPlaying", playing)
            put("isBuffering", state.isBuffering)
            put("updatedAt", System.currentTimeMillis())
        }.toString()
    }

    private fun deviceName(): String = listOf(Build.MANUFACTURER, Build.MODEL)
        .filter { it.isNotBlank() && !it.equals("unknown", ignoreCase = true) }
        .joinToString(" ")
        .ifBlank { "Android phone" }

    private companion object {
        val NOW_PLAYING_KEY = stringPreferencesKey("lw_now_playing")
    }
}
