package com.lastwave.app.ui.feed

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lastwave.app.data.feed.FeedRepository
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.generate.youtubeVideoIdOrNull
import com.lastwave.app.data.music.InnerTubeMusicApi
import com.lastwave.app.data.music.YouTubeMusicTrack
import com.lastwave.app.data.music.TextMatch
import com.lastwave.app.data.music.YouTubePlaylistResult
import com.lastwave.app.data.music.distinctPlaylistSongs
import com.lastwave.app.data.playlist.ExternalTrackRow
import com.lastwave.app.data.playlist.PlaylistImportManager
import com.lastwave.app.data.playlist.PlaylistRecencyStore
import com.lastwave.app.data.playlist.PlaylistRepository
import com.lastwave.app.data.playlist.SpotifyPlaylistImporter
import com.lastwave.app.playback.MusicPlayer
import com.lastwave.app.playback.PlayableTrack
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

sealed interface FeedPlaylistDetailUiState {
    data object Loading : FeedPlaylistDetailUiState

    @Immutable
    data class Success(
        val playlist: YouTubePlaylistResult,
        val isSaving: Boolean = false,
        val savedToLibrary: Boolean = false,
        val saveError: String? = null,
        val isLoadingMore: Boolean = false,
        val loadError: String? = null,
    ) : FeedPlaylistDetailUiState

    data class Error(val message: String) : FeedPlaylistDetailUiState
}

@HiltViewModel
class FeedPlaylistDetailViewModel @Inject constructor(
    private val innerTube: InnerTubeMusicApi,
    private val musicPlayer: MusicPlayer,
    private val importManager: PlaylistImportManager,
    private val playlistRepository: PlaylistRepository,
    private val feedRepository: FeedRepository,
    private val spotifyPlaylistImporter: SpotifyPlaylistImporter,
    private val spotifyLikedSongsSync: com.lastwave.app.data.spotify.SpotifyLikedSongsSync,
    private val multiSourceSearch: com.lastwave.app.data.search.MultiSourceCatalogSearch,
    private val downloadManager: com.lastwave.app.data.download.TrackDownloadManager,
    private val playlistRecencyStore: PlaylistRecencyStore,
    private val songPlayStatsDao: com.lastwave.app.data.local.db.SongPlayStatsDao,
) : ViewModel() {
    private val _uiState = MutableStateFlow<FeedPlaylistDetailUiState>(FeedPlaylistDetailUiState.Loading)
    val uiState: StateFlow<FeedPlaylistDetailUiState> = _uiState.asStateFlow()

    /** Downloaded-track identities for the persistent "all downloaded" highlight. */
    val downloadedIdentities: StateFlow<Set<String>> = downloadManager.downloadedIdentities
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    private val _skipInsights = MutableStateFlow<com.lastwave.app.data.repository.PlaylistSkipInsights?>(null)
    val skipInsights: StateFlow<com.lastwave.app.data.repository.PlaylistSkipInsights?> = _skipInsights.asStateFlow()
    private var skipInsightsJob: Job? = null

    private fun refreshSkipInsights(playlist: YouTubePlaylistResult?) {
        skipInsightsJob?.cancel()
        if (playlist == null) {
            _skipInsights.value = null
            return
        }
        val id = runCatching { playlist.id.hashCode().toLong() }.getOrDefault(0L)
        val tracksSnapshot = playlist.tracks
        val title = playlist.title
        skipInsightsJob = viewModelScope.launch(Dispatchers.Default) {
            val stats = runCatching { songPlayStatsDao.getAll() }.getOrDefault(emptyList())
            val refs = tracksSnapshot.mapIndexed { i, track ->
                com.lastwave.app.data.repository.SkipTrackRef(
                    title = track.title,
                    artist = track.artist,
                    artworkUrl = track.artworkUrl,
                    videoId = track.videoId.takeIf(String::isNotBlank),
                    index = i,
                )
            }
            val insights = runCatching {
                com.lastwave.app.data.repository.SkipInsightsCalculator.buildForRefs(id, title, refs, stats)
            }.getOrNull()
            _skipInsights.value = insights
        }
    }

    init {
        // Progressive pages re-emit Success; only warm opening tracks with resolved videoIds
        // (avoids warming blank-videoId Spotify rows right before firstWave resolves them!).
        viewModelScope.launch {
            _uiState
                .map { state ->
                    (state as? FeedPlaylistDetailUiState.Success)?.playlist?.tracks
                        ?.take(WARM_CANDIDATES)
                        ?.filter { it.videoId.isNotBlank() }
                        .orEmpty()
                }
                .distinctUntilChanged { a, b -> a.map { it.videoId to it.title } == b.map { it.videoId to it.title } }
                .collect { opening ->
                    if (opening.isNotEmpty()) musicPlayer.warmLikelyPlays(opening.map { it.toPlayableTrack() })
                }
        }
        // Recompute per-playlist skip insights whenever the track list changes
        // (initial load, progressive Spotify pages, videoId first-wave).
        viewModelScope.launch {
            _uiState
                .map { state -> (state as? FeedPlaylistDetailUiState.Success)?.playlist }
                .map { pl -> pl?.let { Triple(it.id, it.title, it.tracks.size) } to pl }
                .distinctUntilChanged { a, b -> a.first == b.first }
                .collect { (_, playlist) -> refreshSkipInsights(playlist) }
        }
    }

    private var currentPlaylistId: String? = null
    private var loadJob: Job? = null

    fun load(playlistId: String, force: Boolean = false) {
        if (playlistId.isBlank()) {
            _uiState.value = FeedPlaylistDetailUiState.Error("This playlist is unavailable.")
            return
        }
        if (!force && playlistId == currentPlaylistId && _uiState.value !is FeedPlaylistDetailUiState.Error) return
        loadJob?.cancel()
        val previous = if (playlistId == currentPlaylistId) _uiState.value as? FeedPlaylistDetailUiState.Success else null
        currentPlaylistId = playlistId
        val cachedResolved = if (!force) {
            resolvedPlaylistCache[playlistId]?.takeIf { System.currentTimeMillis() - it.first < RESOLVED_CACHE_TTL_MS }?.second
        } else null
        if (cachedResolved != null && cachedResolved.tracks.isNotEmpty()) {
            _uiState.value = FeedPlaylistDetailUiState.Success(
                playlist = cachedResolved,
                isLoadingMore = false,
                loadError = null,
            )
            viewModelScope.launch {
                val savedLocally = hasLocalCopy(cachedResolved)
                _uiState.update { state ->
                    if (currentPlaylistId == playlistId) {
                        (state as? FeedPlaylistDetailUiState.Success)?.copy(savedToLibrary = savedLocally) ?: state
                    } else {
                        state
                    }
                }
            }
            return
        }
        _uiState.value = previous?.copy(isLoadingMore = true, loadError = null) ?: FeedPlaylistDetailUiState.Loading
        loadJob = viewModelScope.launch {
            val isSpotify = playlistId.startsWith("sp_") || playlistId.startsWith("spotify:")
            val isDeezer = playlistId.startsWith("dz_") || playlistId.startsWith("deezer:")
            val isSpotifyLiked = playlistId == "sp_liked" || playlistId == "spotify:liked"
            val liked = playlistId == "yt_liked"
            val recent = playlistId == "yt_recent"
            val hint = metadataHints[playlistId]
            var resolvedTitle = hint?.title?.takeIf(String::isNotBlank) ?: when {
                isSpotifyLiked -> "Liked Songs"
                liked -> "Liked on YouTube"
                recent -> "Recently played"
                else -> "Playlist"
            }
            var resolvedAuthor = hint?.author?.takeIf(String::isNotBlank) ?: when {
                isSpotify -> "Spotify"
                isDeezer -> "Deezer"
                liked -> "Your favorites"
                else -> "YouTube Music"
            }
            var resolvedArt: String? = hint?.artworkUrl
            fun showTracks(
                tracks: List<YouTubeMusicTrack>,
                displayTitle: String = resolvedTitle,
                displayAuthor: String = resolvedAuthor,
                displayArtwork: String? = resolvedArt,
                allowShrink: Boolean = false,
                stillLoading: Boolean = true,
            ) {
                coroutineContext.ensureActive()
                if (tracks.isEmpty()) return
                val state = _uiState.value as? FeedPlaylistDetailUiState.Success
                if (!allowShrink && state != null && state.playlist.tracks.size > tracks.size) return
                val distinct = tracks.distinctBy { t ->
                    t.videoId.takeIf { it.isNotBlank() } ?: "${t.title.lowercase(Locale.US)}|${t.artist.lowercase(Locale.US)}"
                }
                _uiState.value = FeedPlaylistDetailUiState.Success(
                    YouTubePlaylistResult(
                        id = playlistId,
                        title = displayTitle.ifBlank { resolvedTitle },
                        author = displayAuthor.ifBlank { resolvedAuthor },
                        artworkUrl = displayArtwork ?: resolvedArt ?: distinct.firstOrNull()?.artworkUrl,
                        trackCount = distinct.size,
                        tracks = distinct,
                    ),
                    isLoadingMore = stillLoading,
                )
            }
            if (liked) {
                val cached = feedRepository.getCachedFeed()?.ytLikedSongs.orEmpty()
                if (cached.isNotEmpty()) {
                    showTracks(cached)
                } else {
                    val localLiked = playlistRepository.getLikedSongs()?.tracks.orEmpty()
                    if (localLiked.isNotEmpty()) {
                        val ytTracks = localLiked.map { it.toYouTubeMusicTrack() }
                        showTracks(ytTracks)
                    }
                }
            }
            if (recent) showTracks(feedRepository.getCachedFeed()?.ytRecentSongs.orEmpty())
            try {
                val result = if (isDeezer) {
                    val dz = multiSourceSearch.fetchDeezerPlaylist(playlistId)
                    var resolvedDzTracks = dz?.tracks.orEmpty()
                    if (dz != null && dz.tracks.isNotEmpty()) {
                        resolvedTitle = dz.title.ifBlank { resolvedTitle }
                        resolvedAuthor = dz.author?.takeIf(String::isNotBlank) ?: resolvedAuthor
                        resolvedArt = dz.artworkUrl ?: resolvedArt
                        // Carry over exact YouTube identities from a saved local copy of
                        // this playlist (if any) before falling back to lazy search.
                        val savedLookup = loadSavedVideoIdLookup()
                        resolvedDzTracks = dz.tracks.map { track ->
                            if (track.videoId.isNotBlank()) track
                            else track.copy(
                                videoId = savedVideoIdFor(track.title, track.artist, null, savedLookup).orEmpty(),
                            )
                        }
                        // Show ALL Deezer tracks immediately (~200ms!); MusicPlayer resolves audio on tap!
                        showTracks(
                            tracks = resolvedDzTracks,
                            displayTitle = resolvedTitle,
                            displayAuthor = resolvedAuthor,
                            displayArtwork = resolvedArt,
                            allowShrink = true,
                            stillLoading = false,
                        )
                    }
                    dz?.copy(tracks = resolvedDzTracks)
                } else if (isSpotify) {
                    // Frame-1 instant display for Spotify Liked Songs using already-cached likes!
                    if (isSpotifyLiked) {
                        val instantLiked = spotifyLikedSongsSync.likedTracks.value
                        if (instantLiked.isNotEmpty()) {
                            val quickTracks = instantLiked.map { gt ->
                                YouTubeMusicTrack(
                                    videoId = "",
                                    title = gt.name,
                                    artist = gt.artist,
                                    album = gt.album,
                                    artworkUrl = gt.artworkUrl,
                                    durationSeconds = gt.durationMs?.div(1_000L)?.toInt()?.takeIf { it > 0 },
                                )
                            }
                            showTracks(
                                tracks = quickTracks,
                                displayTitle = "Liked Songs",
                                displayAuthor = "Spotify",
                                displayArtwork = quickTracks.firstNotNullOfOrNull { it.artworkUrl },
                                allowShrink = false,
                                stillLoading = force,
                            )
                        }
                    }
                    val spResult = if (isSpotifyLiked) {
                        spotifyPlaylistImporter.fetchLikedSongs(forceRefresh = force)
                    } else {
                        val cleanId = playlistId.removePrefix("sp_").removePrefix("spotify:playlist:")
                        spotifyPlaylistImporter.fetchPlaylist(
                            urlOrId = cleanId,
                            forceRefresh = force,
                            onPageLoaded = { pageResult ->
                                val pageTracks = pageResult.rows.map { row ->
                                    spotifyMetaByKey[metaKey(row.title, row.artist)] = row
                                    YouTubeMusicTrack(
                                        videoId = "",
                                        title = row.title,
                                        artist = row.artist,
                                        album = row.album,
                                        artworkUrl = row.artworkUrl ?: pageResult.artworkUrl ?: resolvedArt,
                                        durationSeconds = row.durationMs?.div(1_000L)?.toInt()?.takeIf { it > 0 },
                                    )
                                }
                                if (pageTracks.isNotEmpty()) {
                                    resolvedTitle = pageResult.title.ifBlank { resolvedTitle }
                                    resolvedAuthor = pageResult.author?.takeIf(String::isNotBlank) ?: resolvedAuthor
                                    resolvedArt = pageResult.artworkUrl ?: resolvedArt
                                    showTracks(
                                        tracks = pageTracks,
                                        displayTitle = resolvedTitle,
                                        displayAuthor = resolvedAuthor,
                                        displayArtwork = resolvedArt,
                                        allowShrink = false,
                                        stillLoading = true,
                                    )
                                }
                            },
                        )
                    }
                    val spTitle = spResult.title.ifBlank { resolvedTitle }
                    val spAuthor = spResult.author?.takeIf(String::isNotBlank) ?: resolvedAuthor
                    val spArt = spResult.artworkUrl ?: resolvedArt

                    // Preserve EVERY row immediately with authoritative Spotify metadata so no
                    // song is ever silently dropped and playback works for all 70+ tracks immediately.
                    val totalRows = spResult.rows
                    totalRows.forEach { row ->
                        spotifyMetaByKey[metaKey(row.title, row.artist)] = row
                    }
                    // Reuse the exact YouTube videoIds already pinned in a saved
                    // local copy of this playlist. Search-only resolution used to
                    // pick slowed covers / re-uploads for underground funk tracks
                    // whose official upload is buried below derivative results.
                    val savedLookup = loadSavedVideoIdLookup()
                    val workingTracks = totalRows.map { row ->
                        YouTubeMusicTrack(
                            videoId = savedVideoIdFor(row.title, row.artist, row.spotifyId, savedLookup).orEmpty(),
                            title = row.title,
                            artist = row.artist,
                            album = row.album,
                            artworkUrl = row.artworkUrl ?: spArt,
                            durationSeconds = row.durationMs?.div(1_000L)?.toInt()?.takeIf { it > 0 },
                        )
                    }.toMutableList()
                    if (workingTracks.isNotEmpty()) {
                        showTracks(
                            tracks = workingTracks.toList(),
                            displayTitle = spTitle,
                            displayAuthor = spAuthor,
                            displayArtwork = spArt,
                            allowShrink = force,
                            stillLoading = false,
                        )
                    }

                    // Only pre-resolve the opening 6 tracks in background (so pressing Play is instant),
                    // instead of holding the playlist in a 15-second loading state for 100+ tracks;
                    // MusicPlayer resolves any track lazily on tap with beat verification!
                    val limiter = Semaphore(6)
                    val firstWave = totalRows.indices.take(6).filter { workingTracks[it].videoId.isBlank() }
                    if (firstWave.isNotEmpty()) {
                        val updates = coroutineScope {
                            firstWave.map { idx ->
                                val row = totalRows[idx]
                                async {
                                    limiter.withPermit {
                                        val match = runCatching {
                                            innerTube.findBestMatchOrNull(
                                                title = row.title,
                                                artist = row.artist,
                                                prefetchStreams = false,
                                                expectedDurationMs = row.durationMs,
                                            )
                                        }.getOrNull()
                                        idx to match
                                    }
                                }
                            }.awaitAll()
                        }
                        for ((idx, match) in updates) {
                            if (match != null && match.videoId.isNotBlank()) {
                                val row = totalRows[idx]
                                workingTracks[idx] = YouTubeMusicTrack(
                                    videoId = match.videoId,
                                    title = row.title,
                                    artist = row.artist,
                                    album = row.album ?: match.album,
                                    artworkUrl = row.artworkUrl ?: match.artworkUrl ?: spArt,
                                    durationSeconds = row.durationMs?.div(1_000L)?.toInt()?.takeIf { it > 0 }
                                        ?: match.durationSeconds,
                                )
                            }
                        }
                    }

                    val finalTracks = workingTracks.distinctBy { t ->
                        "${t.title.lowercase(Locale.US)}|${t.artist.lowercase(Locale.US)}|${t.videoId}"
                    }
                    YouTubePlaylistResult(
                        id = playlistId,
                        title = spTitle,
                        author = spAuthor,
                        artworkUrl = spArt ?: finalTracks.firstOrNull()?.artworkUrl,
                        trackCount = finalTracks.size,
                        tracks = finalTracks,
                    )
                } else if (recent) {
                    val taste = innerTube.fetchTasteSignals(recentLimit = 50, likedLimit = 0, feedLimit = 0)
                    taste.recentTracks.takeIf { it.isNotEmpty() }?.let { tracks ->
                        val distinct = tracks.distinctPlaylistSongs()
                        YouTubePlaylistResult(
                            id = playlistId,
                            title = resolvedTitle,
                            author = resolvedAuthor,
                            artworkUrl = distinct.firstOrNull()?.artworkUrl,
                            trackCount = distinct.size,
                            tracks = distinct,
                        )
                    }
                } else {
                    val fetched = innerTube.fetchPlaylist(
                        if (liked) "LM" else playlistId,
                        progressive = true,
                        onHeaderResolved = { hdrTitle, hdrAuthor, hdrArt ->
                            if (!hdrTitle.isNullOrBlank()) resolvedTitle = hdrTitle
                            if (!hdrAuthor.isNullOrBlank()) resolvedAuthor = hdrAuthor
                            if (!hdrArt.isNullOrBlank()) resolvedArt = hdrArt
                        },
                        onPageLoaded = { pageTracks ->
                            showTracks(
                                tracks = pageTracks,
                                displayTitle = resolvedTitle,
                                displayAuthor = resolvedAuthor,
                                displayArtwork = resolvedArt,
                                stillLoading = true,
                            )
                        },
                    )
                    if (fetched == null && liked) {
                        val localLiked = playlistRepository.getLikedSongs()?.tracks.orEmpty()
                        if (localLiked.isNotEmpty()) {
                            val ytTracks = localLiked.map { it.toYouTubeMusicTrack() }.distinctPlaylistSongs()
                            YouTubePlaylistResult(
                                id = playlistId,
                                title = resolvedTitle,
                                author = resolvedAuthor,
                                artworkUrl = ytTracks.firstOrNull()?.artworkUrl,
                                trackCount = ytTracks.size,
                                tracks = ytTracks,
                            )
                        } else null
                    } else fetched
                }
                coroutineContext.ensureActive()
                val current = _uiState.value as? FeedPlaylistDetailUiState.Success
                if (result == null && current == null) {
                    throw java.io.IOException("Couldn't finish loading this playlist. Tap Retry.")
                }
                if (result != null) {
                    val distinctTracks = if (isSpotify || isDeezer) result.tracks else result.tracks.distinctPlaylistSongs()
                    val finalPlaylist = result.copy(
                        id = playlistId,
                        title = if (liked || recent) resolvedTitle else result.title.ifBlank { resolvedTitle },
                        author = result.author?.takeIf(String::isNotBlank) ?: resolvedAuthor,
                        tracks = distinctTracks,
                        trackCount = distinctTracks.size,
                    )
                    if (distinctTracks.isNotEmpty()) {
                        resolvedPlaylistCache[playlistId] = System.currentTimeMillis() to finalPlaylist
                    }
                    _uiState.value = FeedPlaylistDetailUiState.Success(
                        finalPlaylist,
                        savedToLibrary = hasLocalCopy(finalPlaylist),
                        isLoadingMore = false,
                        loadError = if (result.isComplete) null else "Some tracks couldn't load. Retry.",
                    )
                } else {
                    _uiState.value = current?.copy(
                        isLoadingMore = false,
                        loadError = "Couldn't refresh playlist. Tap Retry.",
                    ) ?: FeedPlaylistDetailUiState.Error("Couldn't finish loading this playlist. Tap Retry.")
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val state = _uiState.value as? FeedPlaylistDetailUiState.Success
                val message = error.message ?: "Couldn't finish loading. Tap Retry."
                _uiState.value = state?.copy(isLoadingMore = false, loadError = message)
                    ?: FeedPlaylistDetailUiState.Error(message)
            }
        }
    }

    private suspend fun hasLocalCopy(playlist: YouTubePlaylistResult): Boolean =
        withContext(Dispatchers.IO) {
            val wantedIds = playlist.tracks.mapNotNull { it.videoId.takeIf(String::isNotBlank) }.toSet()
            playlistRepository.getAll().any { local ->
                local.title.equals(playlist.title, ignoreCase = true) &&
                    (
                        (wantedIds.isNotEmpty() &&
                            local.tracks.mapNotNull { it.youtubeVideoIdOrNull() }.any { it in wantedIds }) ||
                            local.tracks.size == playlist.tracks.size
                        )
            }
        }

    fun saveToLibrary() {
        val current = _uiState.value as? FeedPlaylistDetailUiState.Success ?: return
        if (current.isSaving || current.savedToLibrary) return
        if (current.isLoadingMore || current.loadError != null) {
            _uiState.value = current.copy(saveError = "Finish loading the playlist before saving it.")
            return
        }
        val playlistId = currentPlaylistId
        _uiState.value = current.copy(isSaving = true, saveError = null)
        viewModelScope.launch {
            try {
                val saved = importManager.importYouTubePlaylist(
                    current.playlist.copy(title = current.playlist.title.ifBlank { "YouTube playlist" }),
                )
                val persisted = runCatching { playlistRepository.getById(saved.id) }.getOrNull()
                if (currentPlaylistId == playlistId) {
                    _uiState.value = if (persisted != null) current.copy(savedToLibrary = true)
                    else current.copy(saveError = "Couldn't save playlist. Try again.")
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (currentPlaylistId == playlistId) {
                    _uiState.value = current.copy(saveError = "Couldn't save playlist. Try again.")
                }
            }
        }
    }

    fun playTracks(
        tracks: List<YouTubeMusicTrack>,
        startIndex: Int = 0,
        startShuffled: Boolean = false,
        preserveStartIndex: Boolean = true,
    ) {
        val playlist = (_uiState.value as? FeedPlaylistDetailUiState.Success)?.playlist ?: return
        if (tracks.isEmpty()) return
        markPlaylistPlayed(playlist)
        val selected = tracks.getOrNull(startIndex.coerceIn(0, tracks.lastIndex))
        // Tapping a row in the playlist that is ALREADY playing must not rebuild
        // the queue (which reset the order, manual edits and shuffle position).
        // Jump to that row inside the live queue instead.
        if (selected != null && musicPlayer.jumpToTrackInActiveQueue(
                sourceLabel = playlist.title.ifBlank { "Feed mix" },
                sourcePlaylistId = playlist.id,
                track = selected.toPlayableTrack(),
            )
        ) {
            return
        }
        musicPlayer.playQueue(
            tracks = tracks.map { it.toPlayableTrack() },
            startIndex = startIndex.coerceIn(0, tracks.lastIndex),
            sourceLabel = playlist.title.ifBlank { "Feed mix" },
            startShuffled = startShuffled,
            preserveStartIndex = preserveStartIndex,
            sourcePlaylistId = playlist.id,
        )
    }

    /** Turns the library bookmark off; the shared confirm dialog owns the warning. */
    fun unsaveFromLibrary() {
        val current = _uiState.value as? FeedPlaylistDetailUiState.Success ?: return
        if (!current.savedToLibrary || current.isSaving) return
        val playlistId = currentPlaylistId
        _uiState.value = current.copy(isSaving = true, saveError = null)
        viewModelScope.launch {
            try {
                val local = playlistRepository.getAll().firstOrNull { local ->
                    local.title.equals(current.playlist.title, ignoreCase = true) &&
                        local.tracks.mapNotNull { it.youtubeVideoIdOrNull() }.toSet() ==
                        current.playlist.tracks.mapNotNull { it.videoId.takeIf(String::isNotBlank) }.toSet()
                } ?: playlistRepository.getAll().firstOrNull {
                    it.title.equals(current.playlist.title, ignoreCase = true)
                }
                val removed = local != null && runCatching { playlistRepository.delete(local.id) }.isSuccess
                if (currentPlaylistId == playlistId) {
                    _uiState.value = current.copy(
                        isSaving = false,
                        savedToLibrary = !removed,
                        saveError = if (removed) null else "Couldn't remove playlist. Try again.",
                    )
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                if (currentPlaylistId == playlistId) {
                    _uiState.value = current.copy(isSaving = false, saveError = "Couldn't remove playlist. Try again.")
                }
            }
        }
    }

    /** Deletes the downloaded copy of every track in this playlist. */
    fun removeDownloads(tracks: List<YouTubeMusicTrack>): Int {
        if (tracks.isEmpty()) return 0
        viewModelScope.launch(Dispatchers.IO) {
            tracks.forEach { track ->
                runCatching { downloadManager.removeDownloadedTrack(track.title, track.artist) }
            }
        }
        return tracks.size
    }

    fun shuffleTracks(tracks: List<YouTubeMusicTrack>) {
        val playlist = (_uiState.value as? FeedPlaylistDetailUiState.Success)?.playlist ?: return
        if (tracks.isEmpty()) return
        markPlaylistPlayed(playlist)
        val playable = tracks.map { it.toPlayableTrack() }
        musicPlayer.playQueue(
            tracks = playable,
            startIndex = playable.indices.random(),
            sourceLabel = playlist.title.ifBlank { "Feed mix" },
            startShuffled = true,
            sourcePlaylistId = playlist.id,
        )
    }

    fun playFrom(index: Int) {
        val playlist = (_uiState.value as? FeedPlaylistDetailUiState.Success)?.playlist ?: return
        playTracks(playlist.tracks, index)
    }

    fun shuffle() {
        val playlist = (_uiState.value as? FeedPlaylistDetailUiState.Success)?.playlist ?: return
        shuffleTracks(playlist.tracks)
    }

    private fun markPlaylistPlayed(playlist: YouTubePlaylistResult) {
        val id = currentPlaylistId ?: playlist.id
        val key = when {
            id.startsWith("sp_") || id.startsWith("spotify:") -> PlaylistRecencyStore.spotifyKey(id)
            else -> PlaylistRecencyStore.ytKey(id)
        }
        playlistRecencyStore.markPlayed(key, playlist.title)
    }

    fun downloadAll(tracks: List<YouTubeMusicTrack>): Int {
        val playlist = (_uiState.value as? FeedPlaylistDetailUiState.Success)?.playlist
        var count = 0
        tracks.forEach { t ->
            val meta = spotifyMetaByKey[metaKey(t.title, t.artist)]
            downloadManager.downloadTrack(
                title = t.title,
                artist = t.artist,
                album = t.album ?: meta?.album ?: playlist?.title,
                artworkUrl = t.artworkUrl ?: meta?.artworkUrl,
                // Tracks shown here already carry exact videoIds when a saved
                // local copy exists; unknown rows fall back to the download
                // manager's strict multi-source (YouTube/Audius/SoundCloud) chain.
                videoId = t.videoId.takeIf { it.isNotBlank() },
                durationMs = meta?.durationMs ?: t.durationSeconds?.takeIf { it > 0 }?.times(1_000L),
            )
            count++
        }
        return count
    }

    private suspend fun loadSavedVideoIdLookup(): SavedVideoIdLookup = withContext(Dispatchers.IO) {
        val bySpotifyId = HashMap<String, String>()
        val byKey = HashMap<String, String>()
        val playlists = runCatching { playlistRepository.getAll() }.getOrDefault(emptyList())
        for (playlist in playlists) {
            for (track in playlist.tracks) {
                val videoId = track.youtubeVideoIdOrNull() ?: continue
                track.spotifyId?.trim()?.takeIf { it.isNotBlank() }?.let { spotifyId ->
                    bySpotifyId.putIfAbsent(spotifyId.lowercase(Locale.ROOT), videoId)
                }
                byKey.putIfAbsent(savedTrackKey(track.name, track.artist), videoId)
            }
        }
        SavedVideoIdLookup(bySpotifyId, byKey)
    }

    private data class SavedVideoIdLookup(
        val bySpotifyId: Map<String, String>,
        val byKey: Map<String, String>,
    )

    private fun savedTrackKey(title: String, artist: String): String =
        "${TextMatch.normalize(title)}|${TextMatch.normalize(artist)}"

    private fun savedVideoIdFor(
        title: String,
        artist: String,
        spotifyId: String?,
        lookup: SavedVideoIdLookup,
    ): String? {
        spotifyId?.trim()?.takeIf { it.isNotBlank() }?.let { id ->
            lookup.bySpotifyId[id.lowercase(Locale.ROOT)]?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return lookup.byKey[savedTrackKey(title, artist)]?.takeIf { it.isNotBlank() }
    }

    private fun metaKey(title: String, artist: String): String =
        "${title.trim().lowercase(Locale.US)}|${artist.trim().lowercase(Locale.US)}"

    private fun GeneratedTrack.toYouTubeMusicTrack(): YouTubeMusicTrack = YouTubeMusicTrack(
        videoId = youtubeVideoIdOrNull().orEmpty(),
        title = name,
        artist = artist,
        album = album,
        artworkUrl = artworkUrl,
    )

    private fun YouTubeMusicTrack.toPlayableTrack(): PlayableTrack {
        val meta = spotifyMetaByKey[metaKey(title, artist)]
        return PlayableTrack(
            title = title,
            artist = artist,
            album = album ?: meta?.album,
            artworkUrl = artworkUrl ?: meta?.artworkUrl,
            videoId = videoId.takeIf { it.isNotBlank() },
            durationMs = meta?.durationMs ?: durationSeconds?.takeIf { it > 0 }?.times(1_000L),
            isrc = meta?.isrc,
            spotifyId = meta?.spotifyId,
            previewUrl = meta?.previewUrl,
        )
    }

    companion object {
        private const val WARM_CANDIDATES = 6
        private const val RESOLVED_CACHE_TTL_MS = 5L * 60L * 1000L
        private val resolvedPlaylistCache = ConcurrentHashMap<String, Pair<Long, YouTubePlaylistResult>>()
        /**
         * Shared across ViewModel instances so reopening a cached Spotify playlist retains
         * authoritative spotifyId, isrc, previewUrl, and durationMs.
         */
        private val spotifyMetaByKey = ConcurrentHashMap<String, ExternalTrackRow>()

        private data class PlaylistMetadataHint(
            val title: String,
            val author: String?,
            val artworkUrl: String?,
        )
        private val metadataHints = ConcurrentHashMap<String, PlaylistMetadataHint>()

        fun primeMetadataHint(
            playlistId: String,
            title: String,
            author: String? = null,
            artworkUrl: String? = null,
        ) {
            if (playlistId.isBlank() || title.isBlank()) return
            if (metadataHints.size > 200) metadataHints.clear()
            metadataHints[playlistId] = PlaylistMetadataHint(title, author, artworkUrl)
        }

        fun invalidateCache(playlistId: String? = null) {
            if (playlistId.isNullOrBlank()) {
                resolvedPlaylistCache.clear()
            } else {
                resolvedPlaylistCache.remove(playlistId)
                val clean = playlistId.removePrefix("sp_").removePrefix("sp:").removePrefix("spotify:playlist:")
                resolvedPlaylistCache.remove("sp_$clean")
                resolvedPlaylistCache.remove(clean)
            }
        }
    }
}
