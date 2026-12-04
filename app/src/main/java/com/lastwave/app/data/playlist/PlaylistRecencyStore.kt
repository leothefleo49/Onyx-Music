package com.lastwave.app.data.playlist

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val PREFS_NAME = "onyx_playlist_recency_v1"
private const val KEY_RECENCY_MAP = "last_played_map_json"
private const val KEY_ACTIVE_KEY = "active_playlist_key"
private const val KEY_ACTIVE_TITLE = "active_playlist_title"
private const val MAX_ENTRIES = 500

/**
 * Tracks when any Onyx, Spotify, or YouTube Music playlist was last played or modified,
 * and remembers the currently active playlist key so Library sorts "Recent" accurately
 * across all services and highlights ONLY the exact active playlist card (cleared as soon
 * as playback starts from Search, Album, Artist, Home, or any non-playlist context).
 */
@Singleton
class PlaylistRecencyStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val prefs by lazy { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private val lock = Any()

    private val _lastPlayedByKey = MutableStateFlow<Map<String, Long>>(loadFromDisk())
    val lastPlayedByKey: StateFlow<Map<String, Long>> = _lastPlayedByKey.asStateFlow()

    private val _activePlaylistKey = MutableStateFlow<String?>(prefs.getString(KEY_ACTIVE_KEY, null))
    val activePlaylistKey: StateFlow<String?> = _activePlaylistKey.asStateFlow()

    @Volatile private var activePlaylistTitle: String? = prefs.getString(KEY_ACTIVE_TITLE, null)

    fun markPlayed(key: String, title: String? = null, timestampMs: Long = System.currentTimeMillis()) {
        if (key.isBlank()) return
        synchronized(lock) {
            val next = LinkedHashMap(_lastPlayedByKey.value)
            next[key] = timestampMs
            val cleanTitle = title?.trim()?.takeIf { it.isNotBlank() }
            cleanTitle?.let {
                next[titleKey(it)] = timestampMs
            }
            if (next.size > MAX_ENTRIES) {
                val sortedKeys = next.entries.sortedBy { it.value }.map { it.key }
                for (oldKey in sortedKeys.take(next.size - MAX_ENTRIES)) {
                    next.remove(oldKey)
                }
            }
            _lastPlayedByKey.value = next
            _activePlaylistKey.value = key
            activePlaylistTitle = cleanTitle
            runCatching {
                prefs.edit()
                    .putString(KEY_RECENCY_MAP, json.encodeToString(next))
                    .putString(KEY_ACTIVE_KEY, key)
                    .putString(KEY_ACTIVE_TITLE, cleanTitle)
                    .apply()
            }
        }
    }

    /** Clears the active-playing playlist badge when playback switches to Search / Album / Single track / etc. */
    fun clearActive() {
        synchronized(lock) {
            if (_activePlaylistKey.value == null && activePlaylistTitle == null) return
            _activePlaylistKey.value = null
            activePlaylistTitle = null
            runCatching {
                prefs.edit()
                    .remove(KEY_ACTIVE_KEY)
                    .remove(KEY_ACTIVE_TITLE)
                    .apply()
            }
        }
    }

    /**
     * Called by [com.lastwave.app.playback.MusicPlayer] whenever a new playback session starts.
     * Clears the active Library playlist indicator unless [sourceLabel] matches the active playlist
     * that was just started (so starting a song from Search NEVER leaves an old playlist lit up!).
     */
    fun onPlaybackContextChanged(sourceLabel: String) {
        val currentKey = _activePlaylistKey.value ?: return
        val cleanSource = sourceLabel.trim()
        val currentTitle = activePlaylistTitle?.trim()
        val isNonPlaylistSource = cleanSource.isBlank() ||
            cleanSource.equals("Search", ignoreCase = true) ||
            cleanSource.equals("Local Search", ignoreCase = true) ||
            cleanSource.equals("Screen Audio", ignoreCase = true) ||
            cleanSource.equals("Recognition", ignoreCase = true) ||
            cleanSource.equals("Home", ignoreCase = true) ||
            cleanSource.equals("Feed", ignoreCase = true) ||
            cleanSource.equals("Radio", ignoreCase = true) ||
            cleanSource.equals("Onyx", ignoreCase = true) ||
            cleanSource.equals("Discover", ignoreCase = true)
        if (isNonPlaylistSource) {
            clearActive()
            return
        }
        if (currentTitle != null && !currentTitle.equals(cleanSource, ignoreCase = true)) {
            // Started a different album/artist/playlist than the remembered active one.
            clearActive()
        }
    }

    fun markModified(key: String, title: String? = null, timestampMs: Long = System.currentTimeMillis()) {
        if (key.isBlank()) return
        synchronized(lock) {
            val next = LinkedHashMap(_lastPlayedByKey.value)
            next[key] = timestampMs
            title?.trim()?.takeIf { it.isNotBlank() }?.let { cleanTitle ->
                next[titleKey(cleanTitle)] = timestampMs
            }
            _lastPlayedByKey.value = next
            runCatching {
                prefs.edit().putString(KEY_RECENCY_MAP, json.encodeToString(next)).apply()
            }
        }
    }

    fun lastPlayedAt(key: String, title: String? = null): Long {
        val map = _lastPlayedByKey.value
        val direct = map[key] ?: 0L
        val byTitle = title?.trim()?.takeIf { it.isNotBlank() }?.let { map[titleKey(it)] } ?: 0L
        return maxOf(direct, byTitle)
    }

    private fun loadFromDisk(): Map<String, Long> = runCatching {
        val raw = prefs.getString(KEY_RECENCY_MAP, null).orEmpty()
        if (raw.isBlank()) emptyMap() else json.decodeFromString<Map<String, Long>>(raw)
    }.getOrDefault(emptyMap())

    companion object {
        fun localKey(id: Long): String = "local:$id"
        fun spotifyKey(id: String): String = "sp:${id.removePrefix("sp_").removePrefix("spotify:playlist:")}"
        fun ytKey(remoteId: String): String = "yt:${remoteId.removePrefix("VL")}"
        fun titleKey(title: String): String = "title:${title.trim().lowercase(Locale.US)}"
    }
}
