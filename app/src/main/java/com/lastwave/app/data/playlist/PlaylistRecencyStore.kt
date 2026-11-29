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
private const val MAX_ENTRIES = 500

/**
 * Tracks when any Onyx, Spotify, or YouTube Music playlist was last played or modified,
 * and remembers the currently active playlist key so Library sorts "Recent" accurately
 * across all services and highlights the exact active playlist card.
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

    fun markPlayed(key: String, title: String? = null, timestampMs: Long = System.currentTimeMillis()) {
        if (key.isBlank()) return
        synchronized(lock) {
            val next = LinkedHashMap(_lastPlayedByKey.value)
            next[key] = timestampMs
            title?.trim()?.takeIf { it.isNotBlank() }?.let { cleanTitle ->
                next[titleKey(cleanTitle)] = timestampMs
            }
            if (next.size > MAX_ENTRIES) {
                val sortedKeys = next.entries.sortedBy { it.value }.map { it.key }
                for (oldKey in sortedKeys.take(next.size - MAX_ENTRIES)) {
                    next.remove(oldKey)
                }
            }
            _lastPlayedByKey.value = next
            _activePlaylistKey.value = key
            runCatching {
                prefs.edit()
                    .putString(KEY_RECENCY_MAP, json.encodeToString(next))
                    .putString(KEY_ACTIVE_KEY, key)
                    .apply()
            }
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
