package com.lastwave.app.playback

import android.content.Context

/**
 * Remembers the shuffle toggle per playlist.
 *
 * Shuffle used to live only in transient screen state for an inactive playlist:
 * the shuffle pill could show off while the player was shuffling (or show on
 * while the next Start cleared it), which read as shuffle "randomly disabling".
 * Storing one flag per playlist keeps the pill honest and makes Play / row taps
 * start that playlist in the mode the pill shows.
 */
object PlaylistShuffleMemory {
    private const val PREFS = "onyx_playlist_shuffle"

    fun isShuffled(context: Context, playlistKey: String): Boolean {
        if (playlistKey.isBlank()) return false
        return runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(playlistKey, false)
        }.getOrDefault(false)
    }

    fun setShuffled(context: Context, playlistKey: String, enabled: Boolean) {
        if (playlistKey.isBlank()) return
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(playlistKey, enabled)
                .apply()
        }
    }
}
