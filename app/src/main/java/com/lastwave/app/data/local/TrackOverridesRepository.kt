package com.lastwave.app.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Preferred presentation mode applied automatically when a track or album starts
 * playing (can be configured per-album or per-track).
 */
@Serializable
enum class DefaultPlayerMode(val label: String) {
    FOLLOW_GLOBAL("App default"),
    FULLSCREEN_ARTWORK("Fullscreen"),
    LYRICS("Lyrics visible"),
    VIDEO("Music video"),
    LIVE_BACKGROUND("Live background"),
    NONE("Minimal / none"),
}

/**
 * Which layer wins a field when both a song override and a playlist override
 * specify it. A playlist-only override for a single row always wins over both.
 */
@Serializable
enum class OverridePriority(val id: String, val label: String, val subtitle: String) {
    TRACK_WINS(
        "track",
        "Song wins",
        "A song's own settings beat the playlist's settings while it plays",
    ),
    PLAYLIST_WINS(
        "playlist",
        "Playlist wins",
        "The playlist's settings beat the song's settings while it plays",
    ),
    ;

    companion object {
        fun fromId(id: String?): OverridePriority =
            entries.firstOrNull { it.id == id } ?: TRACK_WINS
    }
}

/** Per-song overrides that sit outside the global defaults. */
@Serializable
data class TrackOverride(
    val id: String,
    val title: String,
    val artist: String,
    val videoDisabled: Boolean = false,
    val canvasDisabled: Boolean = false,
    val animationsDisabled: Boolean = false,
    val defaultPlayMode: DefaultPlayerMode = DefaultPlayerMode.FOLLOW_GLOBAL,
    val preferredArtworkUrl: String? = null,
    /** [LyricsProvider.id], or null to follow the global provider. */
    val lyricsProviderId: String? = null,
    /** Per-song override; null uses the playlist/global explicit setting. */
    val explicitPreference: ExplicitHandling? = null,
    /** YouTube video id of the clean upload selected for this song. */
    val cleanVideoId: String? = null,
    /** Manually chosen audio source: a YouTube video id pinned for this song. */
    val preferredAudioVideoId: String? = null,
    /** Manually chosen audio source: a direct audio URL (SoundCloud, Audius, custom). */
    val preferredAudioUrl: String? = null,
    val preferredAudioMime: String? = null,
    val preferredAudioLabel: String? = null,
    /** Manually chosen local lyrics file (`content://` or file path). */
    val customLyricsUri: String? = null,
    val customLyricsName: String? = null,
) {
    val isActive: Boolean
        get() = videoDisabled ||
            canvasDisabled ||
            animationsDisabled ||
            defaultPlayMode != DefaultPlayerMode.FOLLOW_GLOBAL ||
            !preferredArtworkUrl.isNullOrBlank() ||
            !lyricsProviderId.isNullOrBlank() ||
            explicitPreference != null ||
            !cleanVideoId.isNullOrBlank() ||
            !preferredAudioVideoId.isNullOrBlank() ||
            !preferredAudioUrl.isNullOrBlank() ||
            !customLyricsUri.isNullOrBlank()
}

/**
 * Playlist-wide defaults. Every setting that a song override can carry is also
 * available here, so "all the song-specific things" can be set once for a
 * playlist. [OverridePriority] decides whether a song's own override or this
 * playlist default wins.
 */
@Serializable
data class PlaylistOverride(
    val id: String,
    val title: String = "",
    val videoDisabled: Boolean = false,
    val canvasDisabled: Boolean = false,
    val animationsDisabled: Boolean = false,
    val defaultPlayMode: DefaultPlayerMode = DefaultPlayerMode.FOLLOW_GLOBAL,
    val lyricsProviderId: String? = null,
    val explicitPreference: ExplicitHandling? = null,
    val preferredAudioVideoId: String? = null,
    val preferredAudioUrl: String? = null,
    val preferredAudioMime: String? = null,
    val preferredAudioLabel: String? = null,
    val customLyricsUri: String? = null,
    val customLyricsName: String? = null,
) {
    val isActive: Boolean
        get() = videoDisabled ||
            canvasDisabled ||
            animationsDisabled ||
            defaultPlayMode != DefaultPlayerMode.FOLLOW_GLOBAL ||
            !lyricsProviderId.isNullOrBlank() ||
            explicitPreference != null ||
            !preferredAudioVideoId.isNullOrBlank() ||
            !preferredAudioUrl.isNullOrBlank() ||
            !customLyricsUri.isNullOrBlank()
}

/** A single song's override that applies only while one playlist is playing. */
@Serializable
data class PlaylistTrackOverride(
    val playlistId: String,
    val playlistTitle: String = "",
    val track: TrackOverride,
) {
    val id: String get() = playlistTrackOverrideId(playlistId, track.id)
}

/** Merged view of every active override layer for one song in one context. */
data class EffectiveTrackOverride(
    val videoDisabled: Boolean = false,
    val canvasDisabled: Boolean = false,
    val animationsDisabled: Boolean = false,
    val defaultPlayMode: DefaultPlayerMode = DefaultPlayerMode.FOLLOW_GLOBAL,
    val preferredArtworkUrl: String? = null,
    val lyricsProviderId: String? = null,
    val explicitPreference: ExplicitHandling? = null,
    val cleanVideoId: String? = null,
    val preferredAudioVideoId: String? = null,
    val preferredAudioUrl: String? = null,
    val preferredAudioMime: String? = null,
    val preferredAudioLabel: String? = null,
    val customLyricsUri: String? = null,
    val customLyricsName: String? = null,
) {
    val hasManualAudioSource: Boolean
        get() = !preferredAudioUrl.isNullOrBlank() || !preferredAudioVideoId.isNullOrBlank()

    val isActive: Boolean
        get() = videoDisabled ||
            canvasDisabled ||
            animationsDisabled ||
            defaultPlayMode != DefaultPlayerMode.FOLLOW_GLOBAL ||
            !preferredArtworkUrl.isNullOrBlank() ||
            !lyricsProviderId.isNullOrBlank() ||
            explicitPreference != null ||
            !cleanVideoId.isNullOrBlank() ||
            hasManualAudioSource ||
            !customLyricsUri.isNullOrBlank()
}

/** Whole-album overrides applied to every track belonging to the album. */
@Serializable
data class AlbumOverride(
    val id: String,
    val album: String,
    val artist: String,
    val videoDisabled: Boolean = false,
    val canvasDisabled: Boolean = false,
    val animationsDisabled: Boolean = false,
    val defaultPlayMode: DefaultPlayerMode = DefaultPlayerMode.FOLLOW_GLOBAL,
) {
    val isActive: Boolean
        get() = videoDisabled ||
            canvasDisabled ||
            animationsDisabled ||
            defaultPlayMode != DefaultPlayerMode.FOLLOW_GLOBAL
}

fun trackOverrideKey(title: String, artist: String, videoId: String? = null): String =
    videoId?.takeIf { it.isNotBlank() }
        ?: "${title.trim()}|${artist.trim()}".lowercase(Locale.ROOT)

fun albumOverrideKey(album: String, artist: String = ""): String {
    val normAlbum = album.trim().lowercase(Locale.ROOT)
    val normArtist = artist.trim().lowercase(Locale.ROOT)
    return if (normArtist.isNotBlank()) "album:$normAlbum|$normArtist" else "album:$normAlbum"
}

fun playlistTrackOverrideId(playlistId: String, trackId: String): String = "$playlistId|$trackId"

fun TrackOverride.toEffectiveOverride(): EffectiveTrackOverride = EffectiveTrackOverride(
    videoDisabled = videoDisabled,
    canvasDisabled = canvasDisabled,
    animationsDisabled = animationsDisabled,
    defaultPlayMode = defaultPlayMode,
    preferredArtworkUrl = preferredArtworkUrl?.takeIf { it.isNotBlank() },
    lyricsProviderId = lyricsProviderId?.takeIf { it.isNotBlank() },
    explicitPreference = explicitPreference,
    cleanVideoId = cleanVideoId?.takeIf { it.isNotBlank() },
    preferredAudioVideoId = preferredAudioVideoId?.takeIf { it.isNotBlank() },
    preferredAudioUrl = preferredAudioUrl?.takeIf { it.isNotBlank() },
    preferredAudioMime = preferredAudioMime?.takeIf { it.isNotBlank() },
    preferredAudioLabel = preferredAudioLabel?.takeIf { it.isNotBlank() },
    customLyricsUri = customLyricsUri?.takeIf { it.isNotBlank() },
    customLyricsName = customLyricsName?.takeIf { it.isNotBlank() },
)

fun PlaylistOverride.toEffectiveOverride(): EffectiveTrackOverride = EffectiveTrackOverride(
    videoDisabled = videoDisabled,
    canvasDisabled = canvasDisabled,
    animationsDisabled = animationsDisabled,
    defaultPlayMode = defaultPlayMode,
    lyricsProviderId = lyricsProviderId?.takeIf { it.isNotBlank() },
    explicitPreference = explicitPreference,
    preferredAudioVideoId = preferredAudioVideoId?.takeIf { it.isNotBlank() },
    preferredAudioUrl = preferredAudioUrl?.takeIf { it.isNotBlank() },
    preferredAudioMime = preferredAudioMime?.takeIf { it.isNotBlank() },
    preferredAudioLabel = preferredAudioLabel?.takeIf { it.isNotBlank() },
    customLyricsUri = customLyricsUri?.takeIf { it.isNotBlank() },
    customLyricsName = customLyricsName?.takeIf { it.isNotBlank() },
)

/**
 * Layers [high] on top of [low]. Disable flags accumulate; enums and scalar
 * picks fall through from high to low only when high did not choose one.
 */
internal fun mergeEffectiveOverrides(
    high: EffectiveTrackOverride?,
    low: EffectiveTrackOverride?,
): EffectiveTrackOverride {
    if (high == null) return low ?: EffectiveTrackOverride()
    if (low == null) return high
    val highExplicit = high.explicitPreference
    val explicit = highExplicit ?: low.explicitPreference
    // Explicitly choosing "Play explicit" at the winning layer must drop a
    // clean pick inherited from the losing layer.
    val cleanId = when {
        highExplicit == ExplicitHandling.PLAY_EXPLICIT -> null
        !high.cleanVideoId.isNullOrBlank() -> high.cleanVideoId
        else -> low.cleanVideoId
    }
    val manualAudioFromHigh = high.hasManualAudioSource
    val customLyricsFromHigh = !high.customLyricsUri.isNullOrBlank()
    return EffectiveTrackOverride(
        videoDisabled = high.videoDisabled || low.videoDisabled,
        canvasDisabled = high.canvasDisabled || low.canvasDisabled,
        animationsDisabled = high.animationsDisabled || low.animationsDisabled,
        defaultPlayMode = high.defaultPlayMode
            .takeIf { it != DefaultPlayerMode.FOLLOW_GLOBAL } ?: low.defaultPlayMode,
        preferredArtworkUrl = high.preferredArtworkUrl?.takeIf { it.isNotBlank() } ?: low.preferredArtworkUrl,
        lyricsProviderId = high.lyricsProviderId?.takeIf { it.isNotBlank() } ?: low.lyricsProviderId,
        explicitPreference = explicit,
        cleanVideoId = cleanId,
        preferredAudioVideoId = if (manualAudioFromHigh) high.preferredAudioVideoId else low.preferredAudioVideoId,
        preferredAudioUrl = if (manualAudioFromHigh) high.preferredAudioUrl else low.preferredAudioUrl,
        preferredAudioMime = if (manualAudioFromHigh) high.preferredAudioMime else low.preferredAudioMime,
        preferredAudioLabel = if (manualAudioFromHigh) high.preferredAudioLabel else low.preferredAudioLabel,
        customLyricsUri = if (customLyricsFromHigh) high.customLyricsUri else low.customLyricsUri,
        customLyricsName = if (customLyricsFromHigh) high.customLyricsName else low.customLyricsName,
    )
}

/**
 * Resolves the effective override for [track] while [playlist] is playing.
 *
 * 1. Base = song override vs playlist override, ordered by [priority].
 * 2. A playlist-only override for this exact row always wins over the base.
 */
fun resolveEffectiveOverride(
    track: TrackOverride?,
    playlist: PlaylistOverride?,
    playlistTrack: TrackOverride?,
    priority: OverridePriority,
): EffectiveTrackOverride {
    val trackLayer = track?.toEffectiveOverride()
    val playlistLayer = playlist?.toEffectiveOverride()
    val base = if (priority == OverridePriority.PLAYLIST_WINS) {
        mergeEffectiveOverrides(playlistLayer, trackLayer)
    } else {
        mergeEffectiveOverrides(trackLayer, playlistLayer)
    }
    return mergeEffectiveOverrides(playlistTrack?.toEffectiveOverride(), base)
}

@Singleton
class TrackOverridesRepository @Inject constructor(
    private val dataStore: DataStore<Preferences>,
) {
    private object Keys {
        val OVERRIDES = stringPreferencesKey("lw_track_overrides")
        val ALBUM_OVERRIDES = stringPreferencesKey("lw_album_overrides")
        val PLAYLIST_OVERRIDES = stringPreferencesKey("lw_playlist_overrides")
        val PLAYLIST_TRACK_OVERRIDES = stringPreferencesKey("lw_playlist_track_overrides")
        val OVERRIDE_PRIORITY = stringPreferencesKey("lw_override_priority")
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    val overrides: Flow<Map<String, TrackOverride>> = dataStore.data
        .recoverPreferences("TrackOverridesRepository")
        .map { prefs ->
            val raw = prefs.readSafely(Keys.OVERRIDES) ?: return@map emptyMap()
            runCatching {
                json.decodeFromString<List<TrackOverride>>(raw)
                    .associateBy { it.id }
            }.getOrDefault(emptyMap())
        }

    val albumOverrides: Flow<Map<String, AlbumOverride>> = dataStore.data
        .recoverPreferences("TrackOverridesRepository")
        .map { prefs ->
            val raw = prefs.readSafely(Keys.ALBUM_OVERRIDES) ?: return@map emptyMap()
            runCatching {
                json.decodeFromString<List<AlbumOverride>>(raw)
                    .associateBy { it.id }
            }.getOrDefault(emptyMap())
        }

    val playlistOverrides: Flow<Map<String, PlaylistOverride>> = dataStore.data
        .recoverPreferences("TrackOverridesRepository")
        .map { prefs ->
            val raw = prefs.readSafely(Keys.PLAYLIST_OVERRIDES) ?: return@map emptyMap()
            runCatching {
                json.decodeFromString<List<PlaylistOverride>>(raw)
                    .associateBy { it.id }
            }.getOrDefault(emptyMap())
        }

    val playlistTrackOverrides: Flow<Map<String, PlaylistTrackOverride>> = dataStore.data
        .recoverPreferences("TrackOverridesRepository")
        .map { prefs ->
            val raw = prefs.readSafely(Keys.PLAYLIST_TRACK_OVERRIDES) ?: return@map emptyMap()
            runCatching {
                json.decodeFromString<List<PlaylistTrackOverride>>(raw)
                    .associateBy { it.id }
            }.getOrDefault(emptyMap())
        }

    val overridePriority: Flow<OverridePriority> = dataStore.data
        .recoverPreferences("TrackOverridesRepository")
        .map { prefs -> OverridePriority.fromId(prefs.readSafely(Keys.OVERRIDE_PRIORITY)) }

    suspend fun setOverridePriority(priority: OverridePriority) {
        dataStore.edit { prefs -> prefs[Keys.OVERRIDE_PRIORITY] = priority.id }
    }

    suspend fun setOverride(override: TrackOverride) {
        dataStore.edit { prefs ->
            val current = decodeTracks(prefs.readSafely(Keys.OVERRIDES)).toMutableList()
            current.removeAll { it.id == override.id }
            if (override.isActive) current.add(0, override)
            prefs[Keys.OVERRIDES] = json.encodeToString(current)
        }
    }

    suspend fun removeOverride(id: String) {
        dataStore.edit { prefs ->
            val current = decodeTracks(prefs.readSafely(Keys.OVERRIDES)).filterNot { it.id == id }
            prefs[Keys.OVERRIDES] = json.encodeToString(current)
        }
    }

    suspend fun setAlbumOverride(override: AlbumOverride) {
        dataStore.edit { prefs ->
            val current = decodeAlbums(prefs.readSafely(Keys.ALBUM_OVERRIDES)).toMutableList()
            current.removeAll { it.id == override.id }
            if (override.isActive) current.add(0, override)
            prefs[Keys.ALBUM_OVERRIDES] = json.encodeToString(current)
        }
    }

    suspend fun removeAlbumOverride(id: String) {
        dataStore.edit { prefs ->
            val current = decodeAlbums(prefs.readSafely(Keys.ALBUM_OVERRIDES)).filterNot { it.id == id }
            prefs[Keys.ALBUM_OVERRIDES] = json.encodeToString(current)
        }
    }

    suspend fun setPlaylistOverride(override: PlaylistOverride) {
        dataStore.edit { prefs ->
            val current = decodePlaylists(prefs.readSafely(Keys.PLAYLIST_OVERRIDES)).toMutableList()
            current.removeAll { it.id == override.id }
            if (override.isActive) current.add(0, override)
            prefs[Keys.PLAYLIST_OVERRIDES] = json.encodeToString(current)
        }
    }

    suspend fun removePlaylistOverride(id: String) {
        dataStore.edit { prefs ->
            val current = decodePlaylists(prefs.readSafely(Keys.PLAYLIST_OVERRIDES)).filterNot { it.id == id }
            prefs[Keys.PLAYLIST_OVERRIDES] = json.encodeToString(current)
        }
    }

    suspend fun setPlaylistTrackOverride(override: PlaylistTrackOverride) {
        dataStore.edit { prefs ->
            val current = decodePlaylistTracks(prefs.readSafely(Keys.PLAYLIST_TRACK_OVERRIDES)).toMutableList()
            current.removeAll { it.id == override.id }
            if (override.track.isActive) current.add(0, override)
            prefs[Keys.PLAYLIST_TRACK_OVERRIDES] = json.encodeToString(current)
        }
    }

    suspend fun removePlaylistTrackOverride(id: String) {
        dataStore.edit { prefs ->
            val current = decodePlaylistTracks(prefs.readSafely(Keys.PLAYLIST_TRACK_OVERRIDES))
                .filterNot { it.id == id }
            prefs[Keys.PLAYLIST_TRACK_OVERRIDES] = json.encodeToString(current)
        }
    }

    /** Removes every per-playlist layer attached to a deleted playlist. */
    suspend fun removeOverridesForPlaylist(playlistId: String) {
        dataStore.edit { prefs ->
            val playlists = decodePlaylists(prefs.readSafely(Keys.PLAYLIST_OVERRIDES))
                .filterNot { it.id == playlistId }
            val rows = decodePlaylistTracks(prefs.readSafely(Keys.PLAYLIST_TRACK_OVERRIDES))
                .filterNot { it.playlistId == playlistId }
            prefs[Keys.PLAYLIST_OVERRIDES] = json.encodeToString(playlists)
            prefs[Keys.PLAYLIST_TRACK_OVERRIDES] = json.encodeToString(rows)
        }
    }

    private fun decodeTracks(raw: String?): List<TrackOverride> =
        raw?.let { runCatching { json.decodeFromString<List<TrackOverride>>(it) }.getOrNull() }
            .orEmpty()

    private fun decodeAlbums(raw: String?): List<AlbumOverride> =
        raw?.let { runCatching { json.decodeFromString<List<AlbumOverride>>(it) }.getOrNull() }
            .orEmpty()

    private fun decodePlaylists(raw: String?): List<PlaylistOverride> =
        raw?.let { runCatching { json.decodeFromString<List<PlaylistOverride>>(it) }.getOrNull() }
            .orEmpty()

    private fun decodePlaylistTracks(raw: String?): List<PlaylistTrackOverride> =
        raw?.let { runCatching { json.decodeFromString<List<PlaylistTrackOverride>>(it) }.getOrNull() }
            .orEmpty()
}
