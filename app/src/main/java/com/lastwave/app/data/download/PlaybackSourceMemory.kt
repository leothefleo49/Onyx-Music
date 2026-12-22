package com.lastwave.app.data.download

import com.lastwave.app.data.music.TextMatch

/** A stream that actually played (or was resolved for current playback) recently. */
data class PlayedSource(
    val url: String,
    val mimeType: String,
    val bitrateKbps: Int?,
    val audioCodec: String?,
    /** Set when playback resolved through YouTube. */
    val youtubeVideoId: String? = null,
    /** LosslessMusicApi quality tier (27/7/6/...) when playback used a lossless provider. */
    val losslessFormatId: Int? = null,
    val isHls: Boolean = false,
    val requestHeaders: Map<String, String> = emptyMap(),
    val recordedAtMs: Long = System.currentTimeMillis(),
    val expiresAtEpochMs: Long? = null,
)

/**
 * "If I can play it, I can download it."
 *
 * Every stream MusicPlayer actually resolves is remembered here for a short
 * while, keyed by normalized title|artist:
 *  - YouTube results contribute their video id (a trusted download candidate).
 *  - Direct providers (Audius, SoundCloud progressive/HLS, Jamendo, Internet
 *    Archive, lossless add-ons, manual URLs) contribute the exact stream URL,
 *    MIME type, bitrate and headers that just worked for playback.
 *
 * TrackDownloadManager consults this memory before running any search, so a
 * song that just played — including one started from a Spotify Connect mirror,
 * a link import, radio or any other "play" path — downloads immediately from
 * the same source instead of failing a strict catalog search.
 */
object PlaybackSourceMemory {
    private const val MAX_ENTRIES = 256
    /** Direct provider URLs are short-lived; YouTube ids are kept via innerTube's own memory. */
    private const val TTL_MS = 45 * 60_000L
    private const val MAX_STALE_MS = 2 * 60 * 60_000L

    private val lock = Any()
    private val entries = object : LinkedHashMap<String, PlayedSource>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PlayedSource>?): Boolean =
            size > MAX_ENTRIES
    }

    internal fun key(title: String, artist: String): String =
        "${TextMatch.normalize(title)}|${TextMatch.normalize(artist)}"

    fun record(
        title: String,
        artist: String,
        url: String,
        mimeType: String,
        bitrateKbps: Int?,
        audioCodec: String?,
        youtubeVideoId: String? = null,
        losslessFormatId: Int? = null,
        isHls: Boolean = false,
        requestHeaders: Map<String, String> = emptyMap(),
        expiresAtEpochMs: Long? = null,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (title.isBlank() || url.isBlank()) return
        // Local files / offline cache copies are not remote sources to download.
        if (url.startsWith("file://") || url.startsWith("content://") || url.startsWith("/")) return
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true) &&
            youtubeVideoId.isNullOrBlank()
        ) return
        val source = PlayedSource(
            url = url,
            mimeType = mimeType,
            bitrateKbps = bitrateKbps,
            audioCodec = audioCodec,
            youtubeVideoId = youtubeVideoId?.takeIf { it.isNotBlank() },
            losslessFormatId = losslessFormatId,
            isHls = isHls,
            requestHeaders = requestHeaders,
            recordedAtMs = nowMs,
            expiresAtEpochMs = expiresAtEpochMs,
        )
        synchronized(lock) { entries[key(title, artist)] = source }
    }

    fun recent(
        title: String,
        artist: String,
        nowMs: Long = System.currentTimeMillis(),
    ): PlayedSource? {
        if (title.isBlank()) return null
        val k = key(title, artist)
        val source = synchronized(lock) { entries[k] } ?: return null
        val age = nowMs - source.recordedAtMs
        if (age > if (source.youtubeVideoId != null) MAX_STALE_MS else TTL_MS) {
            synchronized(lock) { entries.remove(k) }
            return null
        }
        val expiry = source.expiresAtEpochMs
        if (expiry != null && expiry > 0L && expiry - nowMs < 60_000L) {
            // The URL is about to expire; only its identity (video id) stays useful.
            if (source.youtubeVideoId == null) {
                synchronized(lock) { entries.remove(k) }
                return null
            }
            return source.copy(url = "")
        }
        return source
    }

    fun forget(title: String, artist: String) {
        synchronized(lock) { entries.remove(key(title, artist)) }
    }

    fun clear() {
        synchronized(lock) { entries.clear() }
    }
}
