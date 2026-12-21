package com.lastwave.app.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lastwave.app.data.artwork.ArtworkCandidate
import com.lastwave.app.data.artwork.ArtworkRepository
import com.lastwave.app.data.download.SoundCloudApi
import com.lastwave.app.data.local.AlbumOverride
import com.lastwave.app.data.local.DefaultPlayerMode
import com.lastwave.app.data.local.OverridePriority
import com.lastwave.app.data.local.PlaylistOverride
import com.lastwave.app.data.local.PlaylistTrackOverride
import com.lastwave.app.data.local.TrackOverride
import com.lastwave.app.data.local.TrackOverridesRepository
import com.lastwave.app.data.local.trackOverrideKey
import com.lastwave.app.data.music.AudiusApi
import com.lastwave.app.data.music.InnerTubeMusicApi
import com.lastwave.app.data.music.TextMatch
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/** One selectable audio source for the manual "Audio source" picker. */
data class AudioSourceCandidate(
    val key: String,
    val kind: String,
    val label: String,
    val subtitle: String,
    val videoId: String? = null,
    val url: String? = null,
    val mime: String? = null,
)

private data class OverrideBase(
    val tracks: List<TrackOverride> = emptyList(),
    val albums: List<AlbumOverride> = emptyList(),
    val playlists: List<PlaylistOverride> = emptyList(),
    val playlistTracks: List<PlaylistTrackOverride> = emptyList(),
    val priority: OverridePriority = OverridePriority.TRACK_WINS,
)

data class TrackOverridesUiState(
    val all: List<TrackOverride> = emptyList(),
    val filtered: List<TrackOverride> = emptyList(),
    val allAlbums: List<AlbumOverride> = emptyList(),
    val filteredAlbums: List<AlbumOverride> = emptyList(),
    val allPlaylists: List<PlaylistOverride> = emptyList(),
    val filteredPlaylists: List<PlaylistOverride> = emptyList(),
    val allPlaylistTracks: List<PlaylistTrackOverride> = emptyList(),
    val filteredPlaylistTracks: List<PlaylistTrackOverride> = emptyList(),
    val priority: OverridePriority = OverridePriority.TRACK_WINS,
    val query: String = "",
)

@HiltViewModel
class TrackOverridesViewModel @Inject constructor(
    private val repository: TrackOverridesRepository,
    private val artworkRepository: ArtworkRepository,
    private val innerTube: InnerTubeMusicApi,
    private val audiusApi: AudiusApi,
    private val soundCloudApi: SoundCloudApi,
) : ViewModel() {

    private val query = MutableStateFlow("")
    private val _toast = MutableStateFlow<String?>(null)
    val toast: StateFlow<String?> = _toast.asStateFlow()
    private val _artworkCandidates = MutableStateFlow<List<ArtworkCandidate>>(emptyList())
    val artworkCandidates: StateFlow<List<ArtworkCandidate>> = _artworkCandidates.asStateFlow()
    private val _audioCandidates = MutableStateFlow<List<AudioSourceCandidate>>(emptyList())
    val audioCandidates: StateFlow<List<AudioSourceCandidate>> = _audioCandidates.asStateFlow()
    private val _audioCandidatesLoading = MutableStateFlow(false)
    val audioCandidatesLoading: StateFlow<Boolean> = _audioCandidatesLoading.asStateFlow()

    private val baseState = combine(
        repository.overrides,
        repository.albumOverrides,
        repository.playlistOverrides,
        repository.playlistTrackOverrides,
        repository.overridePriority,
    ) { trackMap, albumMap, playlistMap, rowMap, priority ->
        OverrideBase(
            tracks = trackMap.values.sortedBy { it.title.lowercase() },
            albums = albumMap.values.sortedBy { it.album.lowercase() },
            playlists = playlistMap.values.sortedBy { it.title.lowercase() },
            playlistTracks = rowMap.values.sortedWith(
                compareBy({ it.playlistTitle.lowercase() }, { it.track.title.lowercase() }),
            ),
            priority = priority,
        )
    }

    val state: StateFlow<TrackOverridesUiState> = combine(baseState, query) { base, q ->
        fun matches(vararg fields: String): Boolean =
            q.isBlank() || fields.any { it.contains(q, ignoreCase = true) }
        TrackOverridesUiState(
            all = base.tracks,
            filtered = base.tracks.filter { matches(it.title, it.artist, settingLabel(it)) },
            allAlbums = base.albums,
            filteredAlbums = base.albums.filter { matches(it.album, it.artist, albumSettingLabel(it)) },
            allPlaylists = base.playlists,
            filteredPlaylists = base.playlists.filter { matches(it.title, playlistSettingLabel(it)) },
            allPlaylistTracks = base.playlistTracks,
            filteredPlaylistTracks = base.playlistTracks.filter {
                matches(it.playlistTitle, it.track.title, it.track.artist, settingLabel(it.track))
            },
            priority = base.priority,
            query = q,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TrackOverridesUiState())

    fun setQuery(value: String) {
        query.value = value
    }

    fun setPriority(priority: OverridePriority) {
        viewModelScope.launch {
            repository.setOverridePriority(priority)
            _toast.value = if (priority == OverridePriority.PLAYLIST_WINS) {
                "Playlist settings now win over song settings"
            } else {
                "Song settings now win over playlist settings"
            }
        }
    }

    fun save(override: TrackOverride) {
        viewModelScope.launch {
            val previous = state.value.all.firstOrNull { it.id == override.id }
            repository.setOverride(override)
            if (!override.preferredArtworkUrl.isNullOrBlank()) {
                artworkRepository.setPreferred(override.title, override.artist, override.preferredArtworkUrl)
            } else if (!previous?.preferredArtworkUrl.isNullOrBlank()) {
                artworkRepository.setPreferred(override.title, override.artist, null)
            }
            _toast.value = if (override.isActive) "Saved for \"${override.title}\"" else "Reset to defaults"
        }
    }

    /** Saves a song override that only applies while one playlist is playing. */
    fun savePlaylistTrack(playlistId: String, playlistTitle: String, override: TrackOverride) {
        viewModelScope.launch {
            repository.setPlaylistTrackOverride(
                PlaylistTrackOverride(
                    playlistId = playlistId,
                    playlistTitle = playlistTitle,
                    track = override,
                ),
            )
            if (!override.preferredArtworkUrl.isNullOrBlank()) {
                artworkRepository.setPreferred(override.title, override.artist, override.preferredArtworkUrl)
            }
            _toast.value = if (override.isActive) {
                "Saved for \"${override.title}\" in ${playlistTitle.ifBlank { "this playlist" }}"
            } else {
                "Playlist-only settings cleared"
            }
        }
    }

    fun savePlaylist(override: PlaylistOverride) {
        viewModelScope.launch {
            repository.setPlaylistOverride(override)
            _toast.value = if (override.isActive) {
                "Saved playlist settings for \"${override.title}\""
            } else {
                "Playlist settings reset to defaults"
            }
        }
    }

    fun removePlaylistOverride(id: String) {
        viewModelScope.launch {
            repository.removePlaylistOverride(id)
            _toast.value = "Playlist override removed"
        }
    }

    fun removePlaylistTrackOverride(id: String) {
        viewModelScope.launch {
            repository.removePlaylistTrackOverride(id)
            _toast.value = "Playlist-only song override removed"
        }
    }

    fun loadArtworkCandidates(title: String, artist: String) {
        if (title.isBlank() || artist.isBlank()) return
        viewModelScope.launch {
            _artworkCandidates.value = artworkRepository.artworkCandidates(title, artist)
        }
    }

    fun clearArtworkCandidates() {
        _artworkCandidates.value = emptyList()
    }

    /**
     * Collects real, playable audio sources for one song so the user can pin the
     * exact upload they want: YouTube Music catalog matches, YouTube videos,
     * Audius and SoundCloud. Network failures just yield a shorter list; the
     * picker always also accepts a manual video id or direct URL.
     */
    fun loadAudioCandidates(title: String, artist: String, durationMs: Long?) {
        if (title.isBlank()) return
        viewModelScope.launch {
            _audioCandidatesLoading.value = true
            _audioCandidates.value = emptyList()
            val collected = withContext(Dispatchers.IO) {
                coroutineScope {
                    val catalogDeferred = async {
                        runCatching {
                            innerTube.findDownloadCandidates(
                                title = title,
                                artist = artist,
                                limit = 5,
                                expectedDurationMs = durationMs,
                            )
                        }.getOrDefault(emptyList())
                    }
                    val videosDeferred = async {
                        runCatching {
                            innerTube.searchVideos(listOf(title, artist).filter { it.isNotBlank() }.joinToString(" "), limit = 10)
                        }.getOrDefault(emptyList())
                    }
                    val audiusDeferred = async {
                        runCatching {
                            withTimeoutOrNull(4_500L) { audiusApi.findBest(title, artist, durationMs) }
                        }.getOrNull()
                    }
                    val soundCloudDeferred = async {
                        runCatching {
                            withTimeoutOrNull(6_000L) { soundCloudApi.findBest(title, artist, durationMs) }
                        }.getOrNull()
                    }
                    val out = ArrayList<AudioSourceCandidate>()
                    val seenVideoIds = HashSet<String>()
                    for (track in catalogDeferred.await()) {
                        if (track.videoId.isBlank() || !seenVideoIds.add(track.videoId)) continue
                        out += AudioSourceCandidate(
                            key = "yt:${track.videoId}",
                            kind = "youtube_music",
                            label = "${track.title} — ${track.artist}",
                            subtitle = buildString {
                                append("YouTube Music")
                                track.album?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
                                track.durationSeconds?.takeIf { it > 0 }?.let { append(" · ").append(formatDuration(it.toLong())) }
                            },
                            videoId = track.videoId,
                        )
                    }
                    for (video in videosDeferred.await()) {
                        if (video.videoId.isBlank() || !seenVideoIds.add(video.videoId)) continue
                        val artistOk = artist.isBlank() ||
                            TextMatch.isVerifiedArtistMatch(video.artist, artist, video.title) ||
                            video.title.contains(artist, ignoreCase = true)
                        val titleOk = TextMatch.similarity(video.title, title) >= 45 ||
                            TextMatch.isSafeTitleMatch(video.title, title, artist) ||
                            video.title.contains(title, ignoreCase = true)
                        if (!titleOk || !artistOk) continue
                        out += AudioSourceCandidate(
                            key = "yt:${video.videoId}",
                            kind = "youtube",
                            label = "${video.title} — ${video.artist}",
                            subtitle = "YouTube" + (video.durationSeconds?.takeIf { it > 0 }?.let { " · ${formatDuration(it.toLong())}" } ?: ""),
                            videoId = video.videoId,
                        )
                        if (out.count { it.videoId != null } >= 10) break
                    }
                    audiusDeferred.await()?.takeIf { it.streamUrl.isNotBlank() }?.let { track ->
                        out += AudioSourceCandidate(
                            key = "audius:${track.id}",
                            kind = "audius",
                            label = "${track.title} — ${track.artist}",
                            subtitle = "Audius · 320 kbps MP3",
                            url = track.streamUrl,
                            mime = "audio/mpeg",
                        )
                    }
                    soundCloudDeferred.await()?.takeIf { it.streamUrl.isNotBlank() }?.let { track ->
                        val mime = if (track.isHls) "application/x-mpegURL" else track.mimeType.ifBlank { "audio/mpeg" }
                        out += AudioSourceCandidate(
                            key = "soundcloud:${track.id}",
                            kind = "soundcloud",
                            label = "${track.title} — ${track.uploader}",
                            subtitle = "SoundCloud · ${track.bitrateKbps.takeIf { it > 0 } ?: 160} kbps" +
                                (if (track.isHls) " HLS" else ""),
                            url = track.streamUrl,
                            mime = mime,
                        )
                    }
                    out
                }
            }
            _audioCandidates.value = collected
            _audioCandidatesLoading.value = false
        }
    }

    fun clearAudioCandidates() {
        _audioCandidates.value = emptyList()
        _audioCandidatesLoading.value = false
    }

    fun remove(id: String) {
        viewModelScope.launch {
            val existing = state.value.all.firstOrNull { it.id == id }
            repository.removeOverride(id)
            if (existing != null && !existing.preferredArtworkUrl.isNullOrBlank()) {
                artworkRepository.setPreferred(existing.title, existing.artist, null)
            }
            _toast.value = "Override removed"
        }
    }

    fun saveAlbum(override: AlbumOverride) {
        viewModelScope.launch {
            repository.setAlbumOverride(override)
            _toast.value = if (override.isActive) "Saved for album \"${override.album}\"" else "Album reset to defaults"
        }
    }

    fun removeAlbum(id: String) {
        viewModelScope.launch {
            repository.removeAlbumOverride(id)
            _toast.value = "Album override removed"
        }
    }

    fun dismissToast() {
        _toast.value = null
    }

    companion object {
        private fun formatDuration(totalSeconds: Long): String {
            val minutes = totalSeconds / 60
            val seconds = totalSeconds % 60
            return "$minutes:${seconds.toString().padStart(2, '0')}"
        }

        fun overrideKeyFor(title: String, artist: String, videoId: String?): String =
            trackOverrideKey(title, artist, videoId)

        fun settingLabel(override: TrackOverride): String = buildList {
            if (override.defaultPlayMode != DefaultPlayerMode.FOLLOW_GLOBAL) add(override.defaultPlayMode.label.lowercase())
            if (override.videoDisabled) add("video off")
            if (override.canvasDisabled) add("canvas off")
            if (override.animationsDisabled) add("reduced motion")
            if (!override.preferredArtworkUrl.isNullOrBlank()) add("custom cover")
            override.lyricsProviderId
                ?.let { com.lastwave.app.data.local.LyricsProvider.fromId(it) }
                ?.takeIf { it != com.lastwave.app.data.local.LyricsProvider.AUTO }
                ?.let { add("lyrics: ${it.title}") }
            if (!override.customLyricsUri.isNullOrBlank()) add("lyrics file")
            override.explicitPreference?.let { add("explicit: ${it.title.lowercase()}") }
            if (!override.cleanVideoId.isNullOrBlank()) add("clean pick")
            if (!override.preferredAudioUrl.isNullOrBlank() || !override.preferredAudioVideoId.isNullOrBlank()) {
                add("audio source: ${override.preferredAudioLabel?.takeIf { it.isNotBlank() } ?: "manual"}")
            }
        }.joinToString(", ").ifBlank { "defaults" }

        fun playlistSettingLabel(override: PlaylistOverride): String = buildList {
            if (override.defaultPlayMode != DefaultPlayerMode.FOLLOW_GLOBAL) add(override.defaultPlayMode.label.lowercase())
            if (override.videoDisabled) add("video off")
            if (override.canvasDisabled) add("canvas off")
            if (override.animationsDisabled) add("reduced motion")
            override.lyricsProviderId
                ?.let { com.lastwave.app.data.local.LyricsProvider.fromId(it) }
                ?.takeIf { it != com.lastwave.app.data.local.LyricsProvider.AUTO }
                ?.let { add("lyrics: ${it.title}") }
            if (!override.customLyricsUri.isNullOrBlank()) add("lyrics file")
            override.explicitPreference?.let { add("explicit: ${it.title.lowercase()}") }
            if (!override.preferredAudioUrl.isNullOrBlank() || !override.preferredAudioVideoId.isNullOrBlank()) {
                add("audio source")
            }
        }.joinToString(", ").ifBlank { "defaults" }

        fun albumSettingLabel(override: AlbumOverride): String = buildList {
            if (override.defaultPlayMode != DefaultPlayerMode.FOLLOW_GLOBAL) add(override.defaultPlayMode.label.lowercase())
            if (override.videoDisabled) add("video off")
            if (override.canvasDisabled) add("canvas off")
            if (override.animationsDisabled) add("reduced motion")
        }.joinToString(", ").ifBlank { "defaults" }
    }
}
