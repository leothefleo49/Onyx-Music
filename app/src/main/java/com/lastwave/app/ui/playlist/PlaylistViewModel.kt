package com.lastwave.app.ui.playlist

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lastwave.app.data.artwork.ArtworkRepository
import com.lastwave.app.data.generate.GenerateRepository
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.generate.RECOMMENDATION_TRACK_COUNT
import com.lastwave.app.data.generate.youtubeVideoIdOrNull
import com.lastwave.app.data.naming.PlaylistNamer
import com.lastwave.app.data.playlist.PlaylistRepository
import com.lastwave.app.data.playlist.PlaylistExportEvents
import com.lastwave.app.data.playlist.SavedPlaylist
import com.lastwave.app.data.playlist.LIKED_SONGS_MODE
import com.lastwave.app.data.playlist.isYouTubeOnly
import com.lastwave.app.data.repository.AuthRepository
import com.lastwave.app.util.FileExportHelper
import com.lastwave.app.util.PlaylistExportFormat
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.catch
import com.lastwave.app.data.playlist.SpotifyUserPlaylist
import com.lastwave.app.data.playlist.SpotifyPlaylistImporter
import com.lastwave.app.data.spotify.SpotifyPreferences
import com.lastwave.app.data.local.SettingsPreferences
import com.lastwave.app.playback.toPlayableTrack

enum class ExportFormat { CSV, M3U }
enum class PlaylistSortMode { DATE_DESC, DATE_ASC, NAME, TRACK_COUNT }

@Immutable
data class PlaylistUiState(
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val playlists: List<SavedPlaylist> = emptyList(),
    val spotifyPlaylists: List<SpotifyUserPlaylist> = emptyList(),
    val isSpotifySyncEnabled: Boolean = false,
    val isSpotifyLoading: Boolean = false,
    val sortMode: PlaylistSortMode = PlaylistSortMode.DATE_DESC,
    val expandedIds: Set<Long> = emptySet(),
    val newestId: Long? = null,
    val justSavedBannerVisible: Boolean = false,
    val exportSheetForPlaylistId: Long? = null,
    val deleteConfirmForPlaylistId: Long? = null,
    val regeneratingId: Long? = null,
    val toastMessage: String? = null,
    val deleteScrobbleAuthRequired: Boolean = false,
    val isGenerating: Boolean = false,
    val generatingMessage: String = "",
    val createDialogVisible: Boolean = false,
    val renamePlaylistId: Long? = null,
    val detailPlaylist: SavedPlaylist? = null,
    val detailSkipInsights: com.lastwave.app.data.repository.PlaylistSkipInsights? = null,
    val isDetailLoading: Boolean = false,
    val lastPlayedByKey: Map<String, Long> = emptyMap(),
    val activePlaylistKey: String? = null,
    val linkedServicesBySpotifyId: Map<String, List<String>> = emptyMap(),
    /** Service badges for Saved (Onyx / YouTube Music) cards, e.g. ["Onyx", "YouTube Music"]. */
    val savedServicesById: Map<Long, List<String>> = emptyMap(),
    /** Onyx local playlist id -> linked Spotify playlist id ("Sync to Spotify"). */
    val linkedSpotifyByLocalId: Map<Long, String> = emptyMap(),
    /** Onyx playlist currently shown in the "Sync to Spotify" dialog. */
    val spotifySyncTarget: SavedPlaylist? = null,
    val spotifyMirrorBusy: Boolean = false,
    val spotifyAutoMirrorEnabled: Boolean = true,
)

/**
 * Full port of playlist.js's saved-playlist screen state: list + expand/
 * collapse + the "just generated" regenerate bar (§4.2) + export (§4.6) +
 * Generate Similar (§4.7) + delete. Reads/writes through PlaylistRepository
 * (Room), so anything GenerateViewModel saves shows up here automatically
 * on next load() — this ViewModel calls load() from init and whenever the
 * screen becomes visible again (the Composable re-triggers it via a
 * lifecycle-aware LaunchedEffect key, not polling).
 */
@HiltViewModel
class PlaylistViewModel @Inject constructor(
    private val playlistRepository: PlaylistRepository,
    private val generateRepository: GenerateRepository,
    private val artworkRepository: ArtworkRepository,
    private val authRepository: AuthRepository,
    private val fileExportHelper: FileExportHelper,
    private val generationStatus: com.lastwave.app.data.generate.GenerationStatus,
    private val exportEvents: PlaylistExportEvents,
    private val ytMusicPreferences: com.lastwave.app.data.ytmusic.YtMusicPreferences,
    private val ytMusicSyncManager: com.lastwave.app.data.ytmusic.YtMusicSyncManager,
    private val ytMusicLibraryManager: com.lastwave.app.data.ytmusic.YtMusicLibraryManager,
    private val trackDownloadManager: com.lastwave.app.data.download.TrackDownloadManager,
    private val routeNavigator: com.lastwave.app.ui.navigation.AppRouteNavigator,
    private val localMusicLibrary: com.lastwave.app.data.localmusic.LocalMusicLibrary,
    private val spotifyPlaylistImporter: SpotifyPlaylistImporter,
    private val spotifyPreferences: SpotifyPreferences,
    private val spotifyLikedSongsSync: com.lastwave.app.data.spotify.SpotifyLikedSongsSync,
    private val ytLikedSongsSync: com.lastwave.app.data.ytmusic.YtLikedSongsSync,
    private val settingsPreferences: SettingsPreferences,
    private val playlistRecencyStore: com.lastwave.app.data.playlist.PlaylistRecencyStore,
    private val localOfflineRepository: com.lastwave.app.data.localmusic.LocalOfflineRepository,
    private val playlistSyncLinkStore: com.lastwave.app.data.playlist.PlaylistSyncLinkStore,
    private val trackLikeController: com.lastwave.app.data.playlist.TrackLikeController,
    private val songPlayStatsDao: com.lastwave.app.data.local.db.SongPlayStatsDao,
    private val spotifyPlaylistMirror: com.lastwave.app.data.spotify.SpotifyPlaylistMirror,
) : ViewModel() {

    private val _uiState = MutableStateFlow(PlaylistUiState())
    val uiState: StateFlow<PlaylistUiState> = _uiState.asStateFlow()

    // Authoritative unfiltered local Room list so YT/Spotify updates never lose local dedupe context.
    @Volatile private var rawLocalPlaylists: List<SavedPlaylist> = emptyList()
    /**
     * Room playlists have been read at least once. Remote collectors must not
     * publish a remote-only merge before this is true: that was the "half my
     * library for a few seconds" flash on cold start.
     */
    @Volatile private var localLibraryLoaded = false
    @Volatile private var lastLiveSyncAtMs = 0L

    /** Songs saved for offline, for Library's Downloads card (lightweight SQL COUNT, zero lyrics blob load). */
    val downloadedCount: StateFlow<Int> = trackDownloadManager.downloadedTrackDao.count()
        .catch { emit(0) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    @Volatile private var lastRemoteSyncElapsedMs = 0L
    @Volatile private var lastYtPushSyncElapsedMs = 0L
    private var recomputeJob: kotlinx.coroutines.Job? = null
    private var spotifyPlaylistsJob: kotlinx.coroutines.Job? = null

    private suspend fun readYtMappings(): Map<Long, com.lastwave.app.data.ytmusic.YtPlaylistMapping> =
        runCatching { ytMusicPreferences.mappings() }.getOrDefault(emptyMap())
    private data class UnifiedLikedCacheKey(
        val playlistId: Long,
        val localCount: Int,
        val localFirst: String?,
        val localLast: String?,
        val spotifyCount: Int,
        val spotifyFirst: String?,
        val localLikedUrlsCount: Int,
    )
    @Volatile private var unifiedLikedCache: Pair<UnifiedLikedCacheKey, SavedPlaylist>? = null

    fun openDownloads() {
        routeNavigator.navigateTo(com.lastwave.app.ui.navigation.Screen.Downloads.route)
    }

    private val trackMoveVersions = mutableMapOf<Long, Long>()
    private val pendingTrackMoves = mutableMapOf<Long, Int>()

    private fun keepDraggedOrder(id: Long, readVersions: Map<Long, Long>): Boolean =
        (pendingTrackMoves[id] ?: 0) > 0 || trackMoveVersions[id] != readVersions[id]

    val syncedPlaylistIds: StateFlow<Set<Long>?> = ytMusicPreferences.syncedPlaylistIds
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * Reactive downloaded-track identities. Playlist detail derives the "all
     * downloaded" highlight from this, so it stays lit after closing/reopening
     * the app until the playlist or its downloads change.
     */
    val downloadedIdentities: StateFlow<Set<String>> = trackDownloadManager.downloadedIdentities
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    fun toggleYtSync(playlistId: Long) {
        viewModelScope.launch {
            // A failed read must abort the toggle: an empty fallback here
            // would rewrite the sync selection from a partial list.
            val allIds = try {
                playlistRepository.getAll().map { it.id }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                android.util.Log.e("PlaylistViewModel", "Couldn't read playlists for sync toggle", e)
                _uiState.update { it.copy(toastMessage = "Couldn't read playlists. Try again.") }
                return@launch
            }
            val current = ytMusicPreferences.syncedPlaylistIds.first() ?: allIds.toSet()
            val isSynced = playlistId in current
            ytMusicPreferences.togglePlaylistSync(allIds, playlistId, !isSynced)
            if (ytMusicPreferences.syncEnabled.first()) {
                runCatching { ytMusicSyncManager.syncNow("selection_change") }
            }
            _uiState.update {
                it.copy(toastMessage = if (!isSynced) "Playlist added to YouTube Music sync" else "Playlist removed from YouTube Music sync")
            }
        }
    }

    init {
        // Re-entering Library paints the last reconciled list immediately;
        // the normal load below still refreshes it quietly.
        if (lastPublishedPlaylists.isNotEmpty()) {
            _uiState.update {
                it.copy(
                    playlists = lastPublishedPlaylists,
                    spotifyPlaylists = lastPublishedSpotifyPlaylists,
                    isLoading = false,
                )
            }
        }
        load()
        viewModelScope.launch {
            combine(
                settingsPreferences.settings.map { it.spotifyPlaylistsSyncEnabled },
                spotifyPreferences.isConnected,
            ) { enabled, connected ->
                enabled && connected
            }.distinctUntilChanged().collect { active ->
                _uiState.update { it.copy(isSpotifySyncEnabled = active) }
                if (active) {
                    loadSpotifyPlaylists()
                } else {
                    _uiState.update { it.copy(spotifyPlaylists = emptyList(), isSpotifyLoading = false) }
                }
            }
        }
        viewModelScope.launch {
            playlistSyncLinkStore.links.collect {
                recomputeLibraryOffMain()
            }
        }
        viewModelScope.launch {
            // YouTube Music mirror mappings decide whether an Onyx list is shared to
            // YouTube Music ("Onyx + YouTube Music" badge, YT Music tab), so refresh
            // the merged library whenever they change.
            ytMusicPreferences.playlistMappings.collect {
                recomputeLibraryOffMain()
            }
        }
        viewModelScope.launch {
            spotifyPlaylistMirror.messages.collect { message ->
                _uiState.update { it.copy(toastMessage = message) }
            }
        }
        viewModelScope.launch {
            settingsPreferences.settings.map { it.spotifyPlaylistAutoSync }.distinctUntilChanged().collect { enabled ->
                _uiState.update { it.copy(spotifyAutoMirrorEnabled = enabled) }
            }
        }
        viewModelScope.launch {
            combine(
                spotifyLikedSongsSync.livePlaylists,
                spotifyLikedSongsSync.likedCount,
                spotifyLikedSongsSync.likedTracks,
                localOfflineRepository.likedUrls,
            ) { livePlaylists, likedCount, _, _ ->
                livePlaylists to likedCount
            }.collect { (livePlaylists, likedCount) ->
                if (!localLibraryLoaded) return@collect
                if (_uiState.value.isSpotifySyncEnabled && (livePlaylists.isNotEmpty() || likedCount > 0)) {
                    val likedSummary = SpotifyUserPlaylist(
                        id = "liked",
                        name = "Liked Songs",
                        description = "Your Spotify likes",
                        artworkUrl = null,
                        trackCount = likedCount.takeIf { it > 0 } ?: _uiState.value.spotifyPlaylists.firstOrNull { it.id == "liked" }?.trackCount,
                    )
                    val nextSp = listOf(likedSummary) + livePlaylists
                    val cur = _uiState.value
                    val readVersions = trackMoveVersions.toMap()
                    val localSource = rawLocalPlaylists.ifEmpty { cur.playlists.filterNot { it.isYouTubeOnly } }
                    val remote = ytMusicLibraryManager.playlists.value
                    val ytMappings = readYtMappings()
                    val reconciled = runOffMainIfHeavy(
                        itemCount = localSource.size + remote.size + nextSp.size,
                        totalTracks = localSource.sumOf { it.tracks.size } + spotifyLikedSongsSync.likedTracks.value.size,
                    ) {
                        reconcileAllLibrarySources(
                            local = localSource,
                            remote = remote,
                            liveSpotify = nextSp,
                            isSpotifySyncEnabled = cur.isSpotifySyncEnabled,
                            mode = cur.sortMode,
                            recencyMap = cur.lastPlayedByKey,
                            ytMappings = ytMappings,
                        )
                    }
                    val deduped = reconciled.playlists
                    val updatedDetail = cur.detailPlaylist?.let { d ->
                        if (d.mode == LIKED_SONGS_MODE) {
                            withContext(kotlinx.coroutines.Dispatchers.Default) { enrichUnifiedLikedSongsIfNeeded(d) }
                        } else d
                    }
                    _uiState.update { stateNow ->
                        val currentById = stateNow.playlists.associateBy { it.id }
                        val protectedPlaylists = deduped.map { pl ->
                            if (keepDraggedOrder(pl.id, readVersions)) currentById[pl.id] ?: pl else pl
                        }
                        val protectedDetail = if (updatedDetail != null && keepDraggedOrder(updatedDetail.id, readVersions)) {
                            stateNow.detailPlaylist
                        } else {
                            updatedDetail ?: stateNow.detailPlaylist
                        }
                        stateNow.copy(
                            spotifyPlaylists = reconciled.spotifyPlaylists,
                            isSpotifyLoading = false,
                            playlists = protectedPlaylists,
                            linkedServicesBySpotifyId = reconciled.spotifyLinkedServices,
                            savedServicesById = reconciled.savedServices,
                            linkedSpotifyByLocalId = reconciled.linkedSpotifyByLocalId,
                            detailPlaylist = protectedDetail,
                        )
                    }
                } else {
                    recomputeLibraryOffMain()
                }
            }
        }
        viewModelScope.launch {
            combine(
                playlistRecencyStore.lastPlayedByKey,
                playlistRecencyStore.activePlaylistKey,
            ) { recencyMap, activeKey -> recencyMap to activeKey }.collect { (recencyMap, activeKey) ->
                val cur = _uiState.value
                val readVersions = trackMoveVersions.toMap()
                val sorted = runOffMainIfHeavy(cur.playlists.size) {
                    sortPlaylists(cur.playlists, cur.sortMode, recencyMap)
                }
                _uiState.update { stateNow ->
                    val currentById = stateNow.playlists.associateBy { it.id }
                    val protectedPlaylists = sorted.map { pl ->
                        if (keepDraggedOrder(pl.id, readVersions)) currentById[pl.id] ?: pl else pl
                    }
                    stateNow.copy(
                        lastPlayedByKey = recencyMap,
                        activePlaylistKey = activeKey,
                        playlists = protectedPlaylists,
                    )
                }
            }
        }
        viewModelScope.launch {
            var wasGenerating = false
            generationStatus.state.collect { progress ->
                _uiState.update { it.copy(isGenerating = progress.isGenerating, generatingMessage = progress.message) }
                if (wasGenerating && !progress.isGenerating) {
                    load()
                }
                wasGenerating = progress.isGenerating
            }
        }
        viewModelScope.launch {
            exportEvents.failures.collect { message ->
                _uiState.update { it.copy(toastMessage = message) }
            }
        }
        viewModelScope.launch {
            // Debounced: a single drag-reorder fires one change per crossed
            // row. Reloading on every one would yank the list mid-drag (full
            // re-read + YT refresh + sync pass per row) and race the
            // persists, so the order snaps back instead of sticking. The
            // optimistic detail update keeps the row under the finger; one
            // reload after the drag settles confirms the persisted order.
            playlistRepository.changes.debounce(750L).collect { load() }
        }
        viewModelScope.launch {
            ytMusicLibraryManager.playlists.collect { remote ->
                if (!localLibraryLoaded) return@collect
                val current = _uiState.value
                val readVersions = trackMoveVersions.toMap()
                val localSource = rawLocalPlaylists.ifEmpty { current.playlists.filterNot { it.isYouTubeOnly } }
                val ytMappings = readYtMappings()
                val reconciled = runOffMainIfHeavy(
                    itemCount = localSource.size + remote.size + current.spotifyPlaylists.size,
                    totalTracks = localSource.sumOf { it.tracks.size } + spotifyLikedSongsSync.likedTracks.value.size,
                ) {
                    reconcileAllLibrarySources(
                        local = localSource,
                        remote = remote,
                        liveSpotify = current.spotifyPlaylists,
                        isSpotifySyncEnabled = current.isSpotifySyncEnabled,
                        mode = current.sortMode,
                        recencyMap = current.lastPlayedByKey,
                        ytMappings = ytMappings,
                    )
                }
                _uiState.update { stateNow ->
                    val currentById = stateNow.playlists.associateBy { it.id }
                    val protectedPlaylists = reconciled.playlists.map { pl ->
                        if (keepDraggedOrder(pl.id, readVersions)) currentById[pl.id] ?: pl else pl
                    }
                    val openDetail = stateNow.detailPlaylist
                    val updatedDetail = if (openDetail != null && openDetail.isYouTubeOnly) {
                        val match = remote.firstOrNull { it.id == openDetail.id }
                        if (match != null && match.tracks.size >= openDetail.tracks.size) match else openDetail
                    } else {
                        openDetail
                    }
                    stateNow.copy(
                        playlists = protectedPlaylists,
                        spotifyPlaylists = if (reconciled.spotifyPlaylists.isNotEmpty()) reconciled.spotifyPlaylists else stateNow.spotifyPlaylists,
                        linkedServicesBySpotifyId = reconciled.spotifyLinkedServices,
                        savedServicesById = reconciled.savedServices,
                        linkedSpotifyByLocalId = reconciled.linkedSpotifyByLocalId,
                        detailPlaylist = updatedDetail,
                    )
                }
                publishLibrarySnapshot()
            }
        }
    }

    /** Records playlist playback so Library immediately bumps it to top of Recent. */
    fun markPlaylistPlayed(playlist: SavedPlaylist) {
        val key = if (playlist.remotePlaylistId != null) {
            com.lastwave.app.data.playlist.PlaylistRecencyStore.ytKey(playlist.remotePlaylistId)
        } else {
            com.lastwave.app.data.playlist.PlaylistRecencyStore.localKey(playlist.id)
        }
        playlistRecencyStore.markPlayed(key, playlist.title)
    }

    fun markSpotifyPlaylistPlayed(spotifyPlaylistId: String, title: String) {
        playlistRecencyStore.markPlayed(
            com.lastwave.app.data.playlist.PlaylistRecencyStore.spotifyKey(spotifyPlaylistId),
            title,
        )
    }

    /** Re-reads from Room. Called on first composition and again whenever
     *  the Playlist tab regains visibility (e.g. right after Generate
     *  saves a new playlist) — see PlaylistScreen's LaunchedEffect. */
    fun refreshLibrary() {
        // Coalesce repeated pulls: one bounded refresh at a time.
        if (_uiState.value.isRefreshing) return
        val spotifyOn = _uiState.value.isSpotifySyncEnabled
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshing = true) }
            try {
                com.lastwave.app.ui.feed.FeedPlaylistDetailViewModel.invalidateCache()
                spotifyPlaylistImporter.invalidateCache()
                ytLikedSongsSync.requestSync()
                // Run the two independent network refreshes in parallel under hard
                // timeouts. Spotify playlists are refreshed directly (single-flight
                // libraryV3 + Home fetch, then a bounded count-hydration pass) instead
                // of going through the full liked-songs sync: re-paginating thousands
                // of liked songs took longer than the refresh timeout, so the timeout
                // cancelled the sync before it ever reached the playlists and the
                // spinner just ran out the clock without updating anything.
                coroutineScope {
                    val ytRefresh = async(Dispatchers.IO) {
                        withTimeoutOrNull(8_000L) {
                            runCatching { ytMusicLibraryManager.refresh() }
                        }
                    }
                    val spotifyRefresh = if (spotifyOn) async(Dispatchers.IO) {
                        withTimeoutOrNull(SPOTIFY_REFRESH_BUDGET_MS) {
                            runCatching { spotifyLikedSongsSync.refreshPlaylists(force = true, hydrateCounts = true) }
                        }
                    } else null
                    ytRefresh.await()
                    spotifyRefresh?.await()
                }
                // Always repaint from Room / live flows after the bounded refreshes.
                load()
            } finally {
                _uiState.update { it.copy(isRefreshing = false) }
            }
        }
        if (spotifyOn) {
            // Liked Songs sync is heavier (head check, then a full pagination only when
            // the count / newest like changed) — let it run in the background without
            // holding the Library refresh indicator.
            viewModelScope.launch(Dispatchers.IO) {
                runCatching {
                    withTimeoutOrNull(LIKED_BACKGROUND_SYNC_BUDGET_MS) {
                        spotifyLikedSongsSync.syncNow(force = false)
                    }
                }
            }
        }
    }

    /**
     * Fast non-blocking live auto-sync (3-second cooldown) called whenever Library becomes visible.
     * Detects Spotify `snapshot_id` / track count changes (e.g., 110 -> 111) and YouTube Music
     * updates within ~2–5 seconds without showing a blocking spinner.
     */
    fun syncLiveIfStale() {
        val now = System.currentTimeMillis()
        if (now - lastLiveSyncAtMs < 3_000L) return
        lastLiveSyncAtMs = now
        if (_uiState.value.playlists.isEmpty() && !_uiState.value.isLoading) {
            load()
        }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            if (_uiState.value.isSpotifySyncEnabled) {
                runCatching { spotifyLikedSongsSync.syncNow(force = false) }
            }
            ytLikedSongsSync.requestSync()
            runCatching { ytMusicLibraryManager.refresh() }
        }
    }

    fun loadSpotifyPlaylists(forceRefresh: Boolean = false) {
        val running = spotifyPlaylistsJob
        if (running?.isActive == true && !forceRefresh) return
        if (forceRefresh) running?.cancel()
        spotifyPlaylistsJob = viewModelScope.launch {
            _uiState.update { it.copy(isSpotifyLoading = true) }
            try {
                // Single-flight fetch + bounded count hydration live in
                // SpotifyLikedSongsSync.refreshPlaylists. It returns the last good
                // list when a fetch fails or times out, so a 429/timeout no longer
                // wipes every Spotify card down to just "Liked Songs".
                val raw = try {
                    withTimeoutOrNull(SPOTIFY_PLAYLISTS_BUDGET_MS) {
                        spotifyLikedSongsSync.refreshPlaylists(force = forceRefresh, hydrateCounts = true)
                    } ?: spotifyLikedSongsSync.livePlaylists.value
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    spotifyLikedSongsSync.livePlaylists.value
                }
                val cur = _uiState.value
                val previous = cur.spotifyPlaylists
                val likedCount = spotifyLikedSongsSync.likedCount.value.takeIf { it > 0 }
                    ?: try {
                        withTimeoutOrNull(4_000L) { spotifyPlaylistImporter.fetchLikedSongsCount() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                    ?: previous.firstOrNull { it.id == "liked" }?.trackCount
                val likedSummary = SpotifyUserPlaylist(
                    id = "liked",
                    name = "Liked Songs",
                    description = "Your Spotify likes",
                    artworkUrl = null,
                    trackCount = likedCount,
                )
                val fullList = if (raw.isEmpty() && previous.any { it.id != "liked" }) {
                    // Keep the last known Spotify cards when this fetch came back empty.
                    listOf(likedSummary) + previous.filter { it.id != "liked" }
                } else {
                    listOf(likedSummary) + raw
                }
                // Do not publish a Spotify/remote-only merge before Room has
                // answered: the library flashed a partial list on cold start.
                val canMergeWithLocal = localLibraryLoaded
                val localSource = rawLocalPlaylists.ifEmpty { cur.playlists.filterNot { it.isYouTubeOnly } }
                val ytMappings = readYtMappings()
                val reconciled = withContext(kotlinx.coroutines.Dispatchers.Default) {
                    reconcileAllLibrarySources(
                        local = localSource,
                        remote = ytMusicLibraryManager.playlists.value,
                        liveSpotify = fullList,
                        isSpotifySyncEnabled = cur.isSpotifySyncEnabled,
                        mode = cur.sortMode,
                        recencyMap = cur.lastPlayedByKey,
                        ytMappings = ytMappings,
                    )
                }
                _uiState.update { stateNow ->
                    stateNow.copy(
                        spotifyPlaylists = reconciled.spotifyPlaylists,
                        playlists = if (canMergeWithLocal) reconciled.playlists else stateNow.playlists,
                        linkedServicesBySpotifyId = reconciled.spotifyLinkedServices,
                        savedServicesById = reconciled.savedServices,
                        linkedSpotifyByLocalId = reconciled.linkedSpotifyByLocalId,
                        isSpotifyLoading = false,
                        toastMessage = if (raw.isEmpty() && likedCount == null && previous.none { pl -> pl.id != "liked" }) {
                            "Couldn't load Spotify playlists. Reconnect Spotify and try again."
                        } else {
                            stateNow.toastMessage
                        },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("PlaylistViewModel", "Spotify playlists load failed", e)
            } finally {
                _uiState.update { it.copy(isSpotifyLoading = false) }
            }
        }
    }

    fun load(justGeneratedId: Long? = null) {
        if (_uiState.value.isSpotifySyncEnabled) {
            loadSpotifyPlaylists()
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = it.playlists.isEmpty()) }
            val readVersions = trackMoveVersions.toMap()
            val local = try {
                // The built-in "Local songs" playlist is always present.
                playlistRepository.getAll().let { all ->
                    if (all.any { it.mode == com.lastwave.app.data.playlist.LOCAL_SONGS_MODE }) all
                    else runCatching { playlistRepository.ensureLocalSongs() }
                        .map { playlistRepository.getAll() }
                        .getOrDefault(all)
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                android.util.Log.e("PlaylistViewModel", "Error reading local playlists", e)
                emptyList()
            }
            rawLocalPlaylists = local
            localLibraryLoaded = true
            val remote = runCatching { ytMusicLibraryManager.playlists.value }.getOrDefault(emptyList())
            val curState = _uiState.value
            val ytMappings = readYtMappings()
            val reconciled = runOffMainIfHeavy(
                itemCount = local.size + remote.size + curState.spotifyPlaylists.size,
                totalTracks = local.sumOf { it.tracks.size } + spotifyLikedSongsSync.likedTracks.value.size,
            ) {
                reconcileAllLibrarySources(
                    local = local,
                    remote = remote,
                    liveSpotify = curState.spotifyPlaylists,
                    isSpotifySyncEnabled = curState.isSpotifySyncEnabled,
                    mode = curState.sortMode,
                    recencyMap = curState.lastPlayedByKey,
                    ytMappings = ytMappings,
                )
            }
            val all = reconciled.playlists
            val newest = justGeneratedId ?: all.maxByOrNull { it.createdAtMillis }?.id
            _uiState.update { current ->
                val currentById = current.playlists.associateBy { it.id }
                val refreshed = all.map { playlist ->
                    if (keepDraggedOrder(playlist.id, readVersions)) currentById[playlist.id] ?: playlist else playlist
                }
                val currentDetailId = current.detailPlaylist?.id
                val updatedDetail = if (currentDetailId != null && currentDetailId >= 0L) {
                    if (keepDraggedOrder(currentDetailId, readVersions)) current.detailPlaylist
                    else refreshed.firstOrNull { pl -> pl.id == currentDetailId }
                } else {
                    current.detailPlaylist
                }
                current.copy(
                    isLoading = false,
                    playlists = refreshed,
                    spotifyPlaylists = if (reconciled.spotifyPlaylists.isNotEmpty()) reconciled.spotifyPlaylists else current.spotifyPlaylists,
                    linkedServicesBySpotifyId = reconciled.spotifyLinkedServices,
                    savedServicesById = reconciled.savedServices,
                    linkedSpotifyByLocalId = reconciled.linkedSpotifyByLocalId,
                    detailPlaylist = updatedDetail ?: current.detailPlaylist,
                    newestId = newest,
                    expandedIds = if (justGeneratedId != null) setOf(justGeneratedId) else current.expandedIds,
                    justSavedBannerVisible = justGeneratedId != null,
                )
            }
            publishLibrarySnapshot()
            if (justGeneratedId != null) {
                all.firstOrNull { it.id == justGeneratedId }?.let { pl ->
                    try {
                        artworkRepository.enrichBatch(pl.tracks.take(6).map { it.name to it.artist })
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (e: Exception) {
                        android.util.Log.e("PlaylistViewModel", "Error pre-warming artwork", e)
                    }
                }
            }
            val nowElapsed = android.os.SystemClock.elapsedRealtime()
            if (justGeneratedId != null || nowElapsed - lastRemoteSyncElapsedMs >= 30_000L) {
                lastRemoteSyncElapsedMs = nowElapsed
                try {
                    ytMusicLibraryManager.refresh()
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (e: Exception) {
                    android.util.Log.e("PlaylistViewModel", "Error refreshing YT library", e)
                }
            }
            if (justGeneratedId != null || nowElapsed - lastYtPushSyncElapsedMs >= 90_000L) {
                lastYtPushSyncElapsedMs = nowElapsed
                runCatching { ytMusicSyncManager.syncNow("playlist_open") }
            }
        }
    }

    private var skipInsightsJob: kotlinx.coroutines.Job? = null

    /** Recomputes the open playlist's skip insights off the main thread. */
    fun refreshDetailSkipInsights(playlist: SavedPlaylist?) {
        skipInsightsJob?.cancel()
        if (playlist == null) {
            if (_uiState.value.detailSkipInsights != null) {
                _uiState.update { it.copy(detailSkipInsights = null) }
            }
            return
        }
        skipInsightsJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            val stats = runCatching { songPlayStatsDao.getAll() }.getOrDefault(emptyList())
            val insights = runCatching {
                com.lastwave.app.data.repository.SkipInsightsCalculator.buildForPlaylist(playlist, stats)
            }.getOrNull()
            _uiState.update { current ->
                if (current.detailPlaylist?.id == playlist.id) current.copy(detailSkipInsights = insights) else current
            }
        }
    }

    /** Loads a specific playlist by ID directly from Room for the detail screen. */
    fun loadDetail(playlistId: Long) {
        viewModelScope.launch {
            // Seed immediately from already-loaded library playlists so opening a playlist shows
            // tracks on frame 1 without a loading spinner flash.
            val existingMem = _uiState.value.playlists.firstOrNull { it.id == playlistId }
            _uiState.update {
                it.copy(
                    isDetailLoading = existingMem == null || existingMem.tracks.isEmpty(),
                    detailPlaylist = existingMem ?: it.detailPlaylist?.takeIf { d -> d.id == playlistId },
                )
            }
            val readVersions = trackMoveVersions.toMap()
            val pl = if (playlistId < 0L) {
                ytMusicLibraryManager.loadDetail(playlistId) { updated ->
                    _uiState.update { current ->
                        current.copy(
                            isDetailLoading = updated.tracks.isEmpty() && current.isDetailLoading,
                            detailPlaylist = updated,
                            playlists = current.playlists.map { existing ->
                                if (existing.id == updated.id) updated else existing
                            },
                        )
                    }
                }
            } else {
                playlistRepository.getById(playlistId)?.let { loaded ->
                    if (loaded.mode == LIKED_SONGS_MODE) {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                            enrichUnifiedLikedSongsIfNeeded(loaded)
                        }
                    } else {
                        loaded
                    }
                }
            }
            _uiState.update {
                if (keepDraggedOrder(playlistId, readVersions)) return@update it.copy(isDetailLoading = false)
                it.copy(
                    isDetailLoading = false,
                    detailPlaylist = pl ?: it.detailPlaylist,
                    playlists = if (pl != null) {
                        if (it.playlists.any { existing -> existing.id == pl.id }) {
                            it.playlists.map { existing -> if (existing.id == pl.id) pl else existing }
                        } else it.playlists + pl
                    } else it.playlists,
                )
            }
            refreshDetailSkipInsights(_uiState.value.detailPlaylist?.takeIf { it.id == playlistId } ?: pl)
            if (pl != null && pl.tracks.isNotEmpty()) {
                try {
                    artworkRepository.enrichBatch(pl.tracks.take(10).map { t -> t.name to t.artist })
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (e: Exception) {
                    android.util.Log.e("PlaylistViewModel", "Error pre-warming artwork", e)
                }
            }
        }
    }

    fun setSortMode(mode: PlaylistSortMode) {
        _uiState.update { s ->
            val sorted = sortPlaylists(s.playlists, mode, s.lastPlayedByKey)
            s.copy(sortMode = mode, playlists = sorted)
        }
    }

    private fun recencyTimestampFor(playlist: SavedPlaylist, recencyMap: Map<String, Long>): Long {
        val key = if (playlist.remotePlaylistId != null) {
            com.lastwave.app.data.playlist.PlaylistRecencyStore.ytKey(playlist.remotePlaylistId)
        } else {
            com.lastwave.app.data.playlist.PlaylistRecencyStore.localKey(playlist.id)
        }
        val byKey = recencyMap[key] ?: 0L
        val byTitle = recencyMap[com.lastwave.app.data.playlist.PlaylistRecencyStore.titleKey(playlist.title)] ?: 0L
        // Only real play history counts. Falling back to createdAt made a
        // freshly-imported playlist outrank ones you actually listen to, which
        // put stale lists at the top.
        return maxOf(byKey, byTitle)
    }

    private fun sortPlaylists(
        playlists: List<SavedPlaylist>,
        mode: PlaylistSortMode,
        recencyMap: Map<String, Long> = _uiState.value.lastPlayedByKey,
    ): List<SavedPlaylist> =
        playlists.sortedWith(
            when (mode) {
                PlaylistSortMode.DATE_DESC -> compareByDescending<SavedPlaylist> { it.mode == LIKED_SONGS_MODE && it.isPinned }
                    .thenByDescending { it.isPinned }
                    .thenByDescending { recencyTimestampFor(it, recencyMap) }
                    .thenByDescending { it.createdAtMillis }
                PlaylistSortMode.DATE_ASC -> compareByDescending<SavedPlaylist> { it.mode == LIKED_SONGS_MODE && it.isPinned }
                    .thenByDescending { it.isPinned }
                    .thenBy { it.createdAtMillis }
                PlaylistSortMode.NAME -> compareByDescending<SavedPlaylist> { it.mode == LIKED_SONGS_MODE && it.isPinned }
                    .thenByDescending { it.isPinned }
                    .thenBy { it.title.lowercase() }
                PlaylistSortMode.TRACK_COUNT -> compareByDescending<SavedPlaylist> { it.mode == LIKED_SONGS_MODE && it.isPinned }
                    .thenByDescending { it.isPinned }
                    .thenByDescending { it.remoteTrackCount ?: it.tracks.size }
            },
        )

    /**
     * Merges Room/YTM Liked Songs + Spotify Liked Songs + locally hearted device tracks
     * into Onyx's unified Liked Songs playlist, deduplicated cleanly across services.
     */
    private fun enrichUnifiedLikedSongsIfNeeded(playlist: SavedPlaylist): SavedPlaylist {
        if (playlist.mode != LIKED_SONGS_MODE) return playlist
        val spotifyLiked = spotifyLikedSongsSync.likedTracks.value
        val localLikedUrls = localOfflineRepository.likedUrls.value
        val localLikedTracks = if (localLikedUrls.isNotEmpty()) {
            _uiState.value.playlists
                .firstOrNull { it.mode == com.lastwave.app.data.playlist.LOCAL_SONGS_MODE }
                ?.tracks
                ?.filter { t ->
                    val norm = t.url.trim().removePrefix("file://")
                    norm in localLikedUrls || t.url in localLikedUrls
                }
                .orEmpty()
        } else {
            emptyList()
        }
        if (spotifyLiked.isEmpty() && localLikedTracks.isEmpty()) return playlist

        val cacheKey = UnifiedLikedCacheKey(
            playlistId = playlist.id,
            localCount = playlist.tracks.size,
            localFirst = playlist.tracks.firstOrNull()?.key,
            localLast = playlist.tracks.lastOrNull()?.key,
            spotifyCount = spotifyLiked.size,
            spotifyFirst = spotifyLiked.firstOrNull()?.key,
            localLikedUrlsCount = localLikedUrls.size,
        )
        unifiedLikedCache?.let { (cachedKey, cachedPlaylist) ->
            if (cachedKey == cacheKey) return cachedPlaylist
        }

        val indexByKey = HashMap<String, Int>((playlist.tracks.size + spotifyLiked.size + localLikedTracks.size) * 2)
        val merged = ArrayList<GeneratedTrack>(playlist.tracks.size + spotifyLiked.size + localLikedTracks.size)
        fun mergeUnique(track: GeneratedTrack) {
            val norm = com.lastwave.app.data.spotify.mirror.SpotifyTrackNormalizer
                .canonicalTrackKey(track.name, track.artist)
            val dedupKey = norm.ifBlank { track.key }.ifBlank { track.url }
            if (dedupKey.isBlank()) {
                merged += track
                return
            }
            val existingIndex = indexByKey[dedupKey]
            if (existingIndex == null) {
                indexByKey[dedupKey] = merged.size
                merged += track
                return
            }
            // Keep the first row's position (stored Liked Songs order) but fill
            // metadata the other service knows: Spotify liked tracks carry
            // previewUrl/spotifyId/duration/artwork that the older bare rows lack.
            val existing = merged[existingIndex]
            val enriched = existing.copy(
                url = existing.url.ifBlank { track.url },
                artworkUrl = existing.artworkUrl?.takeIf { it.isNotBlank() } ?: track.artworkUrl,
                album = existing.album?.takeIf { it.isNotBlank() } ?: track.album,
                durationMs = existing.durationMs?.takeIf { it > 0L } ?: track.durationMs,
                trackNumber = existing.trackNumber ?: track.trackNumber,
                isrc = existing.isrc?.takeIf { it.isNotBlank() } ?: track.isrc,
                spotifyId = existing.spotifyId?.takeIf { it.isNotBlank() } ?: track.spotifyId,
                previewUrl = existing.previewUrl?.takeIf { it.isNotBlank() } ?: track.previewUrl,
                isExplicit = existing.isExplicit || track.isExplicit,
            )
            if (enriched != existing) merged[existingIndex] = enriched
        }
        playlist.tracks.forEach(::mergeUnique)
        spotifyLiked.forEach(::mergeUnique)
        localLikedTracks.forEach(::mergeUnique)
        return playlist.copy(tracks = merged, remoteTrackCount = null).also {
            unifiedLikedCache = cacheKey to it
        }
    }

    private suspend inline fun <T> runOffMainIfHeavy(
        itemCount: Int,
        totalTracks: Int = 0,
        crossinline block: () -> T,
    ): T = if (itemCount > 10 || totalTracks > 100) {
        withContext(kotlinx.coroutines.Dispatchers.Default) { block() }
    } else {
        block()
    }

    private fun recomputeLibraryOffMain() {
        if (!localLibraryLoaded) return
        recomputeJob?.cancel()
        recomputeJob = viewModelScope.launch {
            kotlinx.coroutines.delay(50L)
            val cur = _uiState.value
            val readVersions = trackMoveVersions.toMap()
            val localSource = rawLocalPlaylists.ifEmpty { cur.playlists.filterNot { it.isYouTubeOnly } }
            val remote = ytMusicLibraryManager.playlists.value
            val ytMappings = readYtMappings()
            val reconciled = runOffMainIfHeavy(
                itemCount = localSource.size + remote.size + cur.spotifyPlaylists.size,
                totalTracks = localSource.sumOf { it.tracks.size } + spotifyLikedSongsSync.likedTracks.value.size,
            ) {
                reconcileAllLibrarySources(
                    local = localSource,
                    remote = remote,
                    liveSpotify = cur.spotifyPlaylists,
                    isSpotifySyncEnabled = cur.isSpotifySyncEnabled,
                    mode = cur.sortMode,
                    recencyMap = cur.lastPlayedByKey,
                    ytMappings = ytMappings,
                )
            }
            val updatedDetail = cur.detailPlaylist?.let { d ->
                if (d.mode == LIKED_SONGS_MODE) {
                    withContext(kotlinx.coroutines.Dispatchers.Default) { enrichUnifiedLikedSongsIfNeeded(d) }
                } else d
            }
            _uiState.update { stateNow ->
                val currentById = stateNow.playlists.associateBy { it.id }
                val protectedPlaylists = reconciled.playlists.map { pl ->
                    if (keepDraggedOrder(pl.id, readVersions)) currentById[pl.id] ?: pl else pl
                }
                val protectedDetail = if (updatedDetail != null && keepDraggedOrder(updatedDetail.id, readVersions)) {
                    stateNow.detailPlaylist
                } else {
                    updatedDetail ?: stateNow.detailPlaylist
                }
                stateNow.copy(
                    playlists = protectedPlaylists,
                    spotifyPlaylists = if (reconciled.spotifyPlaylists.isNotEmpty()) reconciled.spotifyPlaylists else stateNow.spotifyPlaylists,
                    linkedServicesBySpotifyId = reconciled.spotifyLinkedServices,
                    savedServicesById = reconciled.savedServices,
                    linkedSpotifyByLocalId = reconciled.linkedSpotifyByLocalId,
                    detailPlaylist = protectedDetail,
                )
            }
            publishLibrarySnapshot()
        }
    }

    /**
     * Unified three-way cross-service merge across **Onyx Local Room + YouTube Music + Spotify**
     * (see [mergeLibrarySources]). Links come from [PlaylistSyncLinkStore] and the YouTube
     * mirror table in [YtMusicPreferences] so every card can state which services it lives on.
     */
    private fun reconcileAllLibrarySources(
        local: List<SavedPlaylist>,
        remote: List<SavedPlaylist>,
        liveSpotify: List<SpotifyUserPlaylist>,
        isSpotifySyncEnabled: Boolean,
        mode: PlaylistSortMode,
        recencyMap: Map<String, Long>,
        ytMappings: Map<Long, com.lastwave.app.data.ytmusic.YtPlaylistMapping> = emptyMap(),
    ): com.lastwave.app.data.playlist.LibraryMergeResult {
        return com.lastwave.app.data.playlist.mergeLibrarySources(
            local = local,
            remote = remote,
            liveSpotify = liveSpotify,
            isSpotifySyncEnabled = isSpotifySyncEnabled,
            links = playlistSyncLinkStore.currentLinks(),
            ytMappings = ytMappings,
            enrichLiked = ::enrichUnifiedLikedSongsIfNeeded,
            sort = { sortPlaylists(it, mode, recencyMap) },
        )
    }

    fun regenerateLatest() {
        val newest = _uiState.value.playlists.maxByOrNull { it.createdAtMillis } ?: return
        regenerate(newest.id)
    }

    fun dismissJustSavedBanner() = _uiState.update { it.copy(justSavedBannerVisible = false) }

    fun toggleExpanded(id: Long) {
        _uiState.update { s ->
            val next = s.expandedIds.toMutableSet()
            if (id in next) next.remove(id) else next.add(id)
            s.copy(expandedIds = next)
        }
    }

    fun openCreateDialog() = _uiState.update { it.copy(createDialogVisible = true) }
    fun dismissCreateDialog() = _uiState.update { it.copy(createDialogVisible = false) }

    fun createCustomPlaylist(title: String) {
        if (title.isBlank()) return
        viewModelScope.launch {
            val playlist = playlistRepository.createCustom(title)
            _uiState.update {
                it.copy(
                    createDialogVisible = false,
                    expandedIds = it.expandedIds + playlist.id,
                    toastMessage = "Created ${playlist.title}",
                )
            }
            load()
        }
    }

    fun requestRename(id: Long) = _uiState.update { it.copy(renamePlaylistId = id) }
    fun dismissRename() = _uiState.update { it.copy(renamePlaylistId = null) }

    fun renamePlaylist(title: String) {
        val id = _uiState.value.renamePlaylistId ?: return
        if (title.isBlank()) return
        viewModelScope.launch {
            playlistRepository.rename(id, title)
            _uiState.update { it.copy(renamePlaylistId = null, toastMessage = "Playlist renamed") }
            load()
        }
    }

    fun makeLocal(id: Long) {
        viewModelScope.launch {
            val saved = try {
                ytMusicLibraryManager.makeLocal(id)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                android.util.Log.e("PlaylistViewModel", "Make-local failed for $id", e)
                null
            }
            _uiState.update {
                it.copy(
                    toastMessage = if (saved != null) "${saved.title} is now available locally" else "Couldn't make playlist local",
                    detailPlaylist = saved ?: it.detailPlaylist,
                )
            }
            if (saved != null) load(justGeneratedId = saved.id)
        }
    }

    fun setCustomCover(id: Long, uri: String?) {
        viewModelScope.launch {
            playlistRepository.setCustomCover(id, uri)
            _uiState.update {
                it.copy(toastMessage = if (uri.isNullOrBlank()) "Using automatic playlist cover" else "Playlist cover updated")
            }
            load()
        }
    }

    fun togglePinned(id: Long) {
        val playlist = _uiState.value.playlists.firstOrNull { it.id == id }
            ?: _uiState.value.detailPlaylist?.takeIf { it.id == id }
            ?: return
        viewModelScope.launch {
            val willBePinned = !playlist.isPinned
            if (id < 0L) {
                ytMusicLibraryManager.togglePinned(id, willBePinned)
            } else {
                playlistRepository.setPinned(id, willBePinned)
            }
            _uiState.update { current ->
                val updatedPlaylists = current.playlists.map { if (it.id == id) it.copy(isPinned = willBePinned) else it }
                val sorted = sortPlaylists(updatedPlaylists, current.sortMode)
                current.copy(
                    playlists = sorted,
                    detailPlaylist = if (current.detailPlaylist?.id == id) current.detailPlaylist?.copy(isPinned = willBePinned) else current.detailPlaylist,
                    toastMessage = if (willBePinned) "Playlist pinned to top" else "Playlist unpinned",
                )
            }
            if (id >= 0L) load()
        }
    }

    fun removeTrack(playlistId: Long, index: Int) {
        val before = _uiState.value.detailPlaylist?.takeIf { it.id == playlistId }
        val removedTrack = before?.tracks?.getOrNull(index)
        if (before != null && before.mode == LIKED_SONGS_MODE && removedTrack != null) {
            // Removing from the unified Liked Songs playlist must unlike visually everywhere
            // (Onyx, YouTube Music, Spotify, Last.fm, and player heart icons) right away!
            val nextTracks = before.tracks.filterIndexed { trackIndex, _ -> trackIndex != index }
            _uiState.update { current ->
                current.copy(
                    detailPlaylist = before.copy(tracks = nextTracks),
                    toastMessage = "Removed from Liked Songs",
                )
            }
            refreshDetailSkipInsights(before.copy(tracks = nextTracks))
            viewModelScope.launch {
                runCatching {
                    val playable = com.lastwave.app.playback.PlayableTrack(
                        title = removedTrack.name,
                        artist = removedTrack.artist,
                        album = removedTrack.album,
                        artworkUrl = removedTrack.artworkUrl,
                        playbackUrl = removedTrack.url.takeIf { it.isNotBlank() },
                        videoId = removedTrack.youtubeVideoIdOrNull(),
                        durationMs = removedTrack.durationMs,
                        spotifyId = removedTrack.spotifyId,
                        isrc = removedTrack.isrc,
                    )
                    trackLikeController.setLiked(playable, false)
                }
                load()
            }
            return
        }
        if (playlistId < 0L && before != null && index in before.tracks.indices) {
            _uiState.update { current ->
                current.copy(
                    detailPlaylist = before.copy(
                        tracks = before.tracks.filterIndexed { trackIndex, _ -> trackIndex != index },
                        remoteTrackCount = before.remoteTrackCount?.let { maxOf(0, it - 1) },
                    ),
                )
            }
        }
        viewModelScope.launch {
            val updated = if (playlistId < 0L) {
                ytMusicLibraryManager.removeTrack(playlistId, index)
            } else {
                playlistRepository.removeTrack(playlistId, index)
            }
            _uiState.update { current ->
                val removed = before != null && updated != null && updated.tracks.size < before.tracks.size
                current.copy(
                    detailPlaylist = if (current.detailPlaylist?.id == playlistId) updated ?: before else current.detailPlaylist,
                    toastMessage = if (removed || playlistId >= 0L) "Song removed from playlist" else "Couldn't remove song",
                )
            }
            refreshDetailSkipInsights(updated ?: _uiState.value.detailPlaylist?.takeIf { it.id == playlistId })
            if (playlistId >= 0L) {
                load()
                localMusicLibrary.cleanupOrphansAsync()
            }
        }
    }

    /**
     * Permanent drag-reorder for local playlists. Updates the open detail
     * immediately (so the row stays under the finger) then persists the new
     * order to Room. YouTube-only playlists have no remote move API, so they
     * stay locked.
     */
    fun moveTrack(playlistId: Long, fromIndex: Int, toIndex: Int) {
        if (fromIndex == toIndex) return
        if (playlistId < 0L) {
            _uiState.update { it.copy(toastMessage = "Reorder works for local playlists") }
            return
        }
        val current = _uiState.value.detailPlaylist?.takeIf { it.id == playlistId } ?: return
        if (fromIndex !in current.tracks.indices || toIndex !in current.tracks.indices) return
        val reordered = current.tracks.toMutableList().apply {
            add(toIndex, removeAt(fromIndex))
        }
        trackMoveVersions[playlistId] = (trackMoveVersions[playlistId] ?: 0L) + 1L
        pendingTrackMoves[playlistId] = (pendingTrackMoves[playlistId] ?: 0) + 1
        rawLocalPlaylists = rawLocalPlaylists.map { pl ->
            if (pl.id == playlistId) pl.copy(tracks = reordered) else pl
        }
        _uiState.update { state ->
            state.copy(
                detailPlaylist = current.copy(tracks = reordered),
                playlists = state.playlists.map { playlist ->
                    if (playlist.id == playlistId) playlist.copy(tracks = reordered) else playlist
                },
            )
        }
        viewModelScope.launch {
            withContext(NonCancellable) {
                var failed = false
                try {
                    val persisted = playlistRepository.moveTrack(playlistId, fromIndex, toIndex) ?: return@withContext
                    _uiState.update { state ->
                        state.copy(
                            // Earlier crossed-row writes must not roll back a newer drag position.
                            detailPlaylist = if (state.detailPlaylist?.id == playlistId && state.detailPlaylist.tracks == reordered) {
                                persisted
                            } else state.detailPlaylist,
                            playlists = state.playlists.map { playlist ->
                                if (playlist.id == playlistId && playlist.tracks == reordered) persisted else playlist
                            },
                        )
                    }
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    failed = true
                    _uiState.update { it.copy(toastMessage = "Couldn't save new order") }
                } finally {
                    val pending = (pendingTrackMoves[playlistId] ?: 1) - 1
                    if (pending == 0) pendingTrackMoves.remove(playlistId) else pendingTrackMoves[playlistId] = pending
                    if (failed && pending == 0) loadDetail(playlistId)
                }
            }
        }
    }

    fun requestDelete(id: Long) = _uiState.update { it.copy(deleteConfirmForPlaylistId = id) }
    fun dismissDeleteConfirm() = _uiState.update { it.copy(deleteConfirmForPlaylistId = null) }

    fun confirmDelete() {
        val id = _uiState.value.deleteConfirmForPlaylistId ?: return
        viewModelScope.launch {
            val deleted = withContext(NonCancellable) { deletePlaylist(id) }
            if (id >= 0L) localMusicLibrary.cleanupOrphansAsync()

            if (deleted) {
                _uiState.update { state ->
                    state.copy(
                        deleteConfirmForPlaylistId = null,
                        playlists = state.playlists.filterNot { it.id == id },
                        detailPlaylist = state.detailPlaylist?.takeUnless { it.id == id },
                        toastMessage = "Playlist deleted",
                    )
                }
                if (id >= 0L) load()
            } else {
                _uiState.update {
                    it.copy(
                        deleteConfirmForPlaylistId = null,
                        toastMessage = "Couldn't delete playlist. Try again.",
                    )
                }
            }
        }
    }

    /**
     * Local playlists are deleted from Room (their YouTube mirror follows via
     * the sync's orphan sweep); connected-account playlists (negative ids) via
     * the library manager. Returns whether it is gone.
     *
     * Callers run this under NonCancellable: the detail screen calls
     * confirmDelete() and pops itself at once, clearing this ViewModel, while
     * the delete still waits on the repository's startup sync and the network.
     */
    private suspend fun deletePlaylist(id: Long): Boolean = try {
        if (id < 0L) ytMusicLibraryManager.deleteLibraryPlaylist(id) else playlistRepository.delete(id).let { true }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (error: Exception) {
        android.util.Log.e("PlaylistViewModel", "Couldn't delete playlist $id", error)
        false
    }

    fun deleteMultiple(ids: Set<Long>) {
        viewModelScope.launch {
            val deletedIds = withContext(NonCancellable) { ids.filterTo(mutableSetOf()) { deletePlaylist(it) } }
            val failed = ids.size - deletedIds.size
            localMusicLibrary.cleanupOrphansAsync()
            _uiState.update { state ->
                state.copy(
                    playlists = state.playlists.filterNot { it.id in deletedIds },
                    detailPlaylist = state.detailPlaylist?.takeUnless { it.id in deletedIds },
                    toastMessage = when {
                        failed > 0 -> "Couldn't delete $failed playlist${if (failed == 1) "" else "s"}. Try again."
                        deletedIds.isNotEmpty() -> "Deleted ${deletedIds.size} playlist${if (deletedIds.size == 1) "" else "s"}"
                        else -> state.toastMessage
                    },
                )
            }
            load()
        }
    }

    fun openExportSheet(id: Long) = _uiState.update { it.copy(exportSheetForPlaylistId = id) }
    fun dismissExportSheet() = _uiState.update { it.copy(exportSheetForPlaylistId = null) }

    fun exportSave(id: Long, format: ExportFormat) {
        val playlist = _uiState.value.playlists.firstOrNull { it.id == id } ?: return
        // Build + write off the main thread: a large playlist used to freeze
        // the whole UI (and made "back" unresponsive) while CSV/M3U was built.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val filename = exportFilename(playlist, format)
            val content = exportContent(playlist, format)
            runCatching { fileExportHelper.saveToDocuments(filename, content) }
                .onSuccess {
                    _uiState.update { it.copy(exportSheetForPlaylistId = null, toastMessage = "Saved $filename") }
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(exportSheetForPlaylistId = null, toastMessage = "Export failed: ${error.message}")
                    }
                }
        }
    }

    fun exportShare(id: Long, format: ExportFormat) {
        val playlist = _uiState.value.playlists.firstOrNull { it.id == id } ?: return
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val filename = exportFilename(playlist, format)
            val content = exportContent(playlist, format)
            val mime = if (format == ExportFormat.CSV) "text/csv" else "audio/x-mpegurl"
            runCatching { fileExportHelper.shareFile(filename, content, mime) }
                .onSuccess { _uiState.update { it.copy(exportSheetForPlaylistId = null) } }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(exportSheetForPlaylistId = null, toastMessage = "Export failed: ${error.message}")
                    }
                }
        }
    }

    private fun exportFilename(playlist: SavedPlaylist, format: ExportFormat): String {
        val safeTitle = fileExportHelper.sanitizeFilename(playlist.title)
        return when (format) {
            ExportFormat.CSV -> "$safeTitle.csv"
            ExportFormat.M3U -> "$safeTitle(${PlaylistExportFormat.templateLabelFor(playlist.mode)}).m3u"
        }
    }

    private fun exportContent(playlist: SavedPlaylist, format: ExportFormat): String = when (format) {
        ExportFormat.CSV -> PlaylistExportFormat.toCsv(playlist.tracks)
        ExportFormat.M3U -> PlaylistExportFormat.toM3u(playlist.title, playlist.tracks)
    }

    fun dismissToast() = _uiState.update { it.copy(toastMessage = null) }

    /** Queues a download for every playlist track that is not already on
     *  disk in Music/LastWave. Already-downloaded (or already-queued)
     *  tracks are skipped so tapping this twice never duplicates files. */
    fun downloadPlaylist(playlistId: Long) {
        viewModelScope.launch {
            var playlist = _uiState.value.playlists.firstOrNull { it.id == playlistId }
                ?: _uiState.value.detailPlaylist?.takeIf { it.id == playlistId }
                ?: runCatching { playlistRepository.getById(playlistId) }.getOrNull()
            if (playlist == null && playlistId < 0L) {
                playlist = runCatching { ytMusicLibraryManager.loadDetail(playlistId) }.getOrNull()
            }
            if (playlist == null) {
                _uiState.update { it.copy(toastMessage = "Playlist could not be loaded") }
                return@launch
            }
            var tracks = playlist.tracks
            if (tracks.isEmpty() && playlist.isYouTubeOnly) {
                val refreshed = runCatching { ytMusicLibraryManager.loadDetail(playlistId) }.getOrNull()
                if (refreshed != null && refreshed.tracks.isNotEmpty()) {
                    tracks = refreshed.tracks
                    _uiState.update { current ->
                        current.copy(
                            detailPlaylist = if (current.detailPlaylist?.id == playlistId) refreshed else current.detailPlaylist,
                            playlists = current.playlists.map { existing ->
                                if (existing.id == refreshed.id) refreshed else existing
                            },
                        )
                    }
                }
            }
            if (tracks.isEmpty()) {
                _uiState.update { it.copy(toastMessage = "No songs to download in this playlist") }
                return@launch
            }
            var queued = 0
            var skipped = 0
            for (track in tracks) {
                // Imported files are already on the device.
                if (track.name.isBlank() || com.lastwave.app.data.generate.isLocalAudioPath(track.url)) {
                    skipped++
                    continue
                }
                if (trackDownloadManager.isDownloading(track.name, track.artist)) {
                    skipped++
                    continue
                }
                val alreadyDownloaded = runCatching {
                    trackDownloadManager.isTrackDownloaded(
                        title = track.name,
                        artist = track.artist,
                        expectedDurationMs = track.durationMs,
                        externalCatalog = !track.spotifyId.isNullOrBlank() ||
                            !track.isrc.isNullOrBlank() ||
                            !track.previewUrl.isNullOrBlank(),
                    )
                }.getOrDefault(false)
                if (alreadyDownloaded) {
                    skipped++
                    continue
                }
                trackDownloadManager.downloadTrack(
                    title = track.name,
                    artist = track.artist,
                    album = track.album,
                    artworkUrl = track.artworkUrl,
                    // Keep the identity the playlist already knows. Bulk
                    // downloads used to search by title alone, so a song whose
                    // YouTube result was ambiguous silently failed.
                    videoId = track.youtubeVideoIdOrNull(),
                    durationMs = track.durationMs,
                )
                queued++
            }
            _uiState.update {
                it.copy(
                    toastMessage = when {
                        queued > 0 && skipped > 0 -> "Downloading $queued songs ($skipped already saved)"
                        queued > 0 -> if (queued == 1) "Downloading 1 song" else "Downloading $queued songs"
                        else -> "All songs already downloaded"
                    },
                )
            }
            if (queued > 0) {
                routeNavigator.navigateTo(com.lastwave.app.ui.navigation.Screen.Downloads.route)
            }
        }
    }

    /**
     * One-click "Like all songs": adds every not-yet-liked song in the playlist
     * to Liked Songs (built-in list, YouTube Music like queue, synced devices).
     */
    fun likeAllSongs(playlistId: Long) {
        viewModelScope.launch {
            var playlist = _uiState.value.playlists.firstOrNull { it.id == playlistId }
                ?: _uiState.value.detailPlaylist?.takeIf { it.id == playlistId }
                ?: runCatching { playlistRepository.getById(playlistId) }.getOrNull()
            if (playlist == null && playlistId < 0L) {
                playlist = runCatching { ytMusicLibraryManager.loadDetail(playlistId) }.getOrNull()
            }
            val tracks = playlist?.tracks.orEmpty()
            if (tracks.isEmpty()) {
                _uiState.update { it.copy(toastMessage = "No songs to like in this playlist") }
                return@launch
            }
            val result = runCatching {
                trackLikeController.likeAll(
                    tracks.map(com.lastwave.app.data.generate.GeneratedTrack::toPlayableTrack),
                )
            }
            _uiState.update { current ->
                val message = result.fold(
                    onSuccess = { added ->
                        when {
                            added > 0 -> if (added == 1) "Liked 1 song" else "Liked $added songs"
                            else -> "All songs in this playlist are already liked"
                        }
                    },
                    onFailure = { "Couldn't like all songs. Try again." },
                )
                current.copy(toastMessage = message)
            }
        }
    }

    fun cancelPlaylistDownloads(playlistId: Long) {
        viewModelScope.launch {
            val playlist = _uiState.value.playlists.firstOrNull { it.id == playlistId }
                ?: _uiState.value.detailPlaylist?.takeIf { it.id == playlistId }
                ?: runCatching { playlistRepository.getById(playlistId) }.getOrNull()
            val tracks = playlist?.tracks.orEmpty()
            var cancelled = 0
            for (track in tracks) {
                if (trackDownloadManager.isDownloading(track.name, track.artist)) {
                    trackDownloadManager.cancelDownload(track.name, track.artist)
                    cancelled++
                }
            }
            _uiState.update {
                it.copy(
                    toastMessage = if (cancelled > 0) "Cancelled $cancelled downloads" else "No active downloads in playlist",
                )
            }
        }
    }

    /** Toggles the playlist Download action off: cancel in-flight work and remove saved copies. */
    fun removePlaylistDownloads(playlistId: Long) {
        viewModelScope.launch {
            val playlist = _uiState.value.playlists.firstOrNull { it.id == playlistId }
                ?: _uiState.value.detailPlaylist?.takeIf { it.id == playlistId }
                ?: runCatching { playlistRepository.getById(playlistId) }.getOrNull()
            val tracks = playlist?.tracks.orEmpty()
            if (tracks.isEmpty()) {
                _uiState.update { it.copy(toastMessage = "No songs to remove") }
                return@launch
            }
            var removed = 0
            for (track in tracks) {
                currentCoroutineContext().ensureActive()
                if (trackDownloadManager.isDownloading(track.name, track.artist)) {
                    trackDownloadManager.cancelDownload(track.name, track.artist)
                    removed++
                } else if (runCatching {
                        trackDownloadManager.removeDownloadedTrack(track.name, track.artist)
                    }.getOrDefault(false)
                ) {
                    removed++
                }
            }
            _uiState.update {
                it.copy(
                    toastMessage = if (removed > 0) "Removed $removed downloads" else "No downloads in this playlist",
                )
            }
        }
    }

    /** Port of §4.2's "Generate Fresh" — re-runs the same mode with the
     *  same inputs and saves a brand-new playlist inspired from the original. */
    fun regenerate(id: Long, onRegenerated: ((Long) -> Unit)? = null) {
        if (_uiState.value.regeneratingId != null) return
        _uiState.update {
            it.copy(regeneratingId = id, toastMessage = "Regenerating inspired mix\u2026")
        }
        viewModelScope.launch {
            val playlist = _uiState.value.playlists.firstOrNull { it.id == id }
                ?: _uiState.value.detailPlaylist?.takeIf { it.id == id }
                ?: try { playlistRepository.getById(id) } catch (_: Exception) { null }
            if (playlist == null) {
                _uiState.update {
                    it.copy(regeneratingId = null, toastMessage = "Playlist could not be loaded")
                }
                return@launch
            }

            try {
                val targetCount = (30..35).random()
                val candidateCount = (targetCount + 15).coerceAtMost(50)
                val candidates = if (playlist.tracks.isNotEmpty()) {
                    // fetchTasteMixForPlaylist already dedupes, filters and
                    // caps artists itself (relaxing the cap to protect the
                    // 20+ floor) — re-prechecking here would re-shrink the
                    // result, so the mix is taken as-is.
                    generateRepository.fetchTasteMixForPlaylist(playlist.tracks, candidateCount)
                } else {
                    val raw = when (playlist.mode) {
                        "top", "library" -> generateRepository.fetchTopTracks(candidateCount, "overall")
                        "recent" -> generateRepository.fetchRecentTracks(candidateCount)
                        "recommendations" -> generateRepository.fetchRecommendations(targetCount)
                        else -> generateRepository.fetchMix(candidateCount)
                    }
                    generateRepository.precheck(raw).ifEmpty {
                        generateRepository.deduplicate(raw)
                    }
                }
                val finalTracks = generateRepository.preferPlaylistFreshness(
                    tracks = candidates,
                    limit = targetCount,
                    savedKeys = generateRepository.savedPlaylistTrackKeys(),
                )

                if (finalTracks.isEmpty()) {
                    throw IllegalStateException("No tracks found to mix for this playlist.")
                }

                val existingTitles = playlistRepository.titles().toSet()
                val baseTitle = if (playlist.title.endsWith(" Mix", ignoreCase = true) || playlist.title.contains("Inspired", ignoreCase = true)) {
                    playlist.title
                } else {
                    "${playlist.title} Mix"
                }
                var title = baseTitle
                var counter = 2
                while (title in existingTitles) {
                    title = "$baseTitle $counter"
                    counter++
                }

                val subtitle = "Inspired by ${playlist.title}"
                val saved = playlistRepository.save(title, subtitle, playlist.mode, finalTracks)
                _uiState.update { it.copy(toastMessage = "Created \"$title\" (${finalTracks.size} tracks)") }
                load(justGeneratedId = saved.id)
                onRegenerated?.invoke(saved.id)
            } catch (error: CancellationException) {
                throw error
            } catch (e: Exception) {
                _uiState.update { it.copy(toastMessage = e.message ?: "Couldn't regenerate playlist") }
            } finally {
                _uiState.update { current ->
                    if (current.regeneratingId == id) current.copy(regeneratingId = null) else current
                }
            }
        }
    }

    fun deleteScrobble(trackName: String, artistName: String) {
        viewModelScope.launch {
            when (val result = authRepository.deleteScrobble(trackName, artistName, timestampMillis = null)) {
                is AuthRepository.DeleteScrobbleResult.Success -> {
                    _uiState.update { it.copy(toastMessage = "Scrobble deleted") }
                }
                is AuthRepository.DeleteScrobbleResult.AuthorizationRequired -> {
                    _uiState.update { it.copy(deleteScrobbleAuthRequired = true) }
                }
                is AuthRepository.DeleteScrobbleResult.NoTimestamp -> {
                    _uiState.update { it.copy(toastMessage = "Cannot delete \u2014 scrobble has no timestamp") }
                }
                is AuthRepository.DeleteScrobbleResult.Failed -> {
                    _uiState.update { it.copy(toastMessage = result.message) }
                }
            }
        }
    }

    fun dismissDeleteScrobbleAuthRequired() = _uiState.update { it.copy(deleteScrobbleAuthRequired = false) }

    // ---------------------------------------------------------------------------------
    // "Sync to Spotify": mirror an Onyx playlist into one of the user's Spotify playlists.
    // ---------------------------------------------------------------------------------

    fun openSpotifySyncDialog(playlistId: Long) {
        val state = _uiState.value
        if (!state.isSpotifySyncEnabled) {
            _uiState.update { it.copy(toastMessage = "Connect Spotify in Settings to sync playlists to Spotify") }
            return
        }
        val known = state.playlists.firstOrNull { it.id == playlistId }
            ?: state.detailPlaylist?.takeIf { it.id == playlistId }
        if (known != null) {
            loadSpotifyPlaylists()
            _uiState.update { it.copy(spotifySyncTarget = known) }
            return
        }
        // A linked playlist is folded into its Spotify card and no longer listed as a
        // Saved item — load it straight from Room so the dialog still opens from there.
        viewModelScope.launch {
            val loaded = runCatching { playlistRepository.getById(playlistId) }.getOrNull() ?: return@launch
            loadSpotifyPlaylists()
            _uiState.update { it.copy(spotifySyncTarget = loaded) }
        }
    }

    fun dismissSpotifySyncDialog() = _uiState.update { it.copy(spotifySyncTarget = null, spotifyMirrorBusy = false) }

    fun linkSpotifyPlaylist(playlistId: Long, spotifyPlaylistId: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(spotifyMirrorBusy = true) }
            val result = runCatching { spotifyPlaylistMirror.linkAndSync(playlistId, spotifyPlaylistId) }.getOrNull()
            _uiState.update {
                it.copy(
                    spotifyMirrorBusy = false,
                    toastMessage = result?.message?.takeIf { msg -> msg.isNotBlank() } ?: it.toastMessage,
                )
            }
        }
    }

    fun syncSpotifyPlaylistNow(playlistId: Long) {
        viewModelScope.launch {
            _uiState.update { it.copy(spotifyMirrorBusy = true) }
            val result = runCatching { spotifyPlaylistMirror.syncNow(playlistId) }.getOrNull()
            _uiState.update {
                it.copy(
                    spotifyMirrorBusy = false,
                    toastMessage = result?.message?.takeIf { msg -> msg.isNotBlank() } ?: it.toastMessage,
                )
            }
        }
    }

    fun unlinkSpotifyPlaylist(playlistId: Long) {
        spotifyPlaylistMirror.unlink(playlistId)
        _uiState.update { it.copy(toastMessage = "Stopped syncing with Spotify", spotifySyncTarget = null) }
    }

    fun setSpotifyPlaylistAutoSync(enabled: Boolean) {
        viewModelScope.launch {
            settingsPreferences.setSpotifyPlaylistAutoSync(enabled)
        }
    }

    fun refreshArtwork(name: String, artist: String) {
        viewModelScope.launch {
            artworkRepository.forceRefresh(name, artist)
            load()
        }
    }

    private fun publishLibrarySnapshot() {
        val snapshot = _uiState.value
        if (localLibraryLoaded && snapshot.playlists.isNotEmpty()) {
            lastPublishedPlaylists = snapshot.playlists
            lastPublishedSpotifyPlaylists = snapshot.spotifyPlaylists
        }
    }

    private companion object {
        /** Hard cap for the Spotify playlist pass of Library refresh (parallel with YT's 8 s). */
        const val SPOTIFY_REFRESH_BUDGET_MS = 15_000L
        /** Hard cap for the full Spotify playlist load (fetch + bounded count hydration). */
        const val SPOTIFY_PLAYLISTS_BUDGET_MS = 20_000L
        /** Background Liked Songs sync after a manual refresh; never holds the spinner. */
        const val LIKED_BACKGROUND_SYNC_BUDGET_MS = 45_000L

        @Volatile private var lastPublishedPlaylists: List<SavedPlaylist> = emptyList()
        @Volatile private var lastPublishedSpotifyPlaylists: List<SpotifyUserPlaylist> = emptyList()
    }
}
