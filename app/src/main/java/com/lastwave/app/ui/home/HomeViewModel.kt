package com.lastwave.app.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lastwave.app.data.local.SessionPreferences
import com.lastwave.app.data.local.awaitLoadedSession
import com.lastwave.app.data.model.FriendEntry
import com.lastwave.app.data.repository.HomeInitialData
import com.lastwave.app.data.repository.HomeRepository
import com.lastwave.app.data.repository.HomeSortMode
import com.lastwave.app.data.repository.HomeStats
import com.lastwave.app.data.model.RecentTrack
import com.lastwave.app.data.repository.HomeTrack
import com.lastwave.app.data.repository.HomeAlbum
import com.lastwave.app.data.repository.HomeArtistItem
import com.lastwave.app.data.repository.ThemeRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar
import javax.inject.Inject

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.Dispatchers

@Immutable
data class HomeUiState(
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val username: String = "",
    /** The account whose data is currently loaded — equal to [username]
     *  (the signed-in user) unless viewing a friend's profile via the
     *  friend-switcher (tap the username pill), in which case this is the
     *  friend's Last.fm username instead. Every list/stat on screen
     *  reflects THIS account, not necessarily the signed-in one. */
    val viewingUsername: String = "",
    val stats: HomeStats? = null,
    val nowPlaying: HomeTrack? = null,
    val sortMode: HomeSortMode = HomeSortMode.RECENT,
    val allTracks: List<HomeTrack> = emptyList(),
    val topTracksOverall: List<HomeTrack> = emptyList(),
    val topTracks7Days: List<HomeTrack> = emptyList(),
    val topTracks30Days: List<HomeTrack> = emptyList(),
    /** Top artists / albums podium + genre chips. Last.fm origin when
     *  connected, Room + taste-profile origin in local mode. Empty = hide. */
    val topArtists: List<com.lastwave.app.data.repository.HomeArtistItem> = emptyList(),
    val topAlbums: List<com.lastwave.app.data.repository.HomeAlbum> = emptyList(),
    val topTags: List<String> = emptyList(),
    val page: Int = 1,
    val totalPages: Int = 1,
    val error: String? = null,
    val friends: List<FriendEntry> = emptyList(),
    val isLoadingFriends: Boolean = false,
    val showFriendsSheet: Boolean = false,
    val pinnedFriends: Set<String> = emptySet(),
    /**
     * True when Last.fm is NOT connected or temporarily unreachable and Stats
     * runs in Local Stats Mode (aggregated from the local Room database).
     */
    val isLocalStatsMode: Boolean = false,
    /**
     * True when persisted Last.fm credentials (`username` + `apiKey`) exist.
     * Distinguishes disconnected Guest mode from a temporary offline fallback
     * while signed in, so Stats can recover without requiring a relogin.
     */
    val isLastFmConnected: Boolean = false,
    val currentStreakDays: Int = 0,
    val pendingSyncCount: Int = 0,
    val localScrobbleCount: Int = 0,
    val recentScrobbleEvents: List<com.lastwave.app.data.scrobble.ScrobbleEventEntity> = emptyList(),
) {
    val isViewingFriend: Boolean get() = viewingUsername.isNotBlank() && viewingUsername != username

    /** Pinned friends first (stable within each group — user.getfriends'
     *  own order otherwise), for the friend-switcher sheet. */
    val sortedFriends: List<FriendEntry> get() = friends.sortedByDescending { it.name in pinnedFriends }
}

@Immutable
sealed interface HomeRow {
    @Immutable
    data class DateHeader(val label: String) : HomeRow
    @Immutable
    data class Track(val track: HomeTrack, val badge: String?) : HomeRow
    @Immutable
    data class Album(val album: HomeAlbum, val badge: String?) : HomeRow
    @Immutable
    data class Artist(val artist: HomeArtistItem, val badge: String?) : HomeRow
}

private fun canonicalHomeTrackKey(track: HomeTrack): String =
    com.lastwave.app.data.scrobble.canonicalScrobbleKey(track.artist, track.name)
        .ifBlank { track.key }

private fun aggregateFallbackTopTracks(tracks: List<HomeTrack>): List<HomeTrack> {
    if (tracks.isEmpty()) return emptyList()
    val grouped = LinkedHashMap<String, MutableList<HomeTrack>>()
    for (t in tracks) {
        if (t.isNowPlaying) continue
        grouped.getOrPut(canonicalHomeTrackKey(t)) { mutableListOf() }.add(t)
    }
    return grouped.values.map { list ->
        val first = list.first()
        val bestArtwork = list.firstNotNullOfOrNull { it.artworkUrl?.takeIf(String::isNotBlank) }
        val bestAlbum = list.firstNotNullOfOrNull { it.album?.takeIf(String::isNotBlank) }
        val bestDuration = list.firstNotNullOfOrNull { it.durationMs?.takeIf { d -> d > 0L && d != 210_000L } }
        val summedCount = list.maxOf { it.playCount }.takeIf { it > list.size } ?: list.size
        first.copy(
            playCount = summedCount,
            artworkUrl = bestArtwork ?: first.artworkUrl,
            album = bestAlbum ?: first.album,
            durationMs = bestDuration ?: first.durationMs,
        )
    }.sortedByDescending { it.playCount }
}

/** Derives the display list for the current tab — instant, smooth, and accurate. */
fun HomeUiState.visibleRows(): List<HomeRow> {
    return when (sortMode) {
        HomeSortMode.RECENT -> {
            val dated = allTracks.filter { it.timestampMillis != null }.sortedByDescending { it.timestampMillis }
            val rows = mutableListOf<HomeRow>()
            val activeNp = nowPlaying
            activeNp?.let { rows += HomeRow.Track(it, badge = null) }
            val activeNpKey = activeNp?.let(::canonicalHomeTrackKey)
            val nowMs = System.currentTimeMillis()
            val todayCal = Calendar.getInstance()

            val dayGroups = dated.groupBy { dateKeyOf(it.timestampMillis ?: 0L) }
            dayGroups.forEach { (_, tracksInDay) ->
                val firstTrackInDay = tracksInDay.firstOrNull()
                val isTodayGroup = firstTrackInDay?.timestampMillis?.let {
                    isSameDay(Calendar.getInstance().apply { timeInMillis = it }, todayCal)
                } == true
                val seenKeysInDay = mutableSetOf<String>()
                val countMap = tracksInDay.groupingBy(::canonicalHomeTrackKey).eachCount()
                val dayRows = mutableListOf<HomeRow.Track>()
                tracksInDay.forEach { t ->
                    val cKey = canonicalHomeTrackKey(t)
                    if (seenKeysInDay.add(cKey)) {
                        val count = countMap[cKey] ?: 1
                        // Avoid showing the exact song currently spinning under Now Playing a
                        // second time right below it while its single live scrobble just landed.
                        val isLiveNowPlayingEcho = isTodayGroup &&
                            activeNpKey != null &&
                            cKey == activeNpKey &&
                            count == 1 &&
                            t.timestampMillis != null &&
                            kotlin.math.abs(nowMs - t.timestampMillis) <= 8 * 60_000L
                        if (!isLiveNowPlayingEcho) {
                            dayRows += HomeRow.Track(t, badge = if (count > 1) "${count}\u00d7" else null)
                        }
                    }
                }
                if (dayRows.isNotEmpty()) {
                    if (firstTrackInDay != null && firstTrackInDay.timestampMillis != null) {
                        dateLabelOf(firstTrackInDay.timestampMillis)?.let { rows += HomeRow.DateHeader(it) }
                    }
                    rows += dayRows
                }
            }
            rows
        }
        HomeSortMode.MOST_PLAYED -> {
            val candidateList = if (topTracksOverall.isNotEmpty()) {
                topTracksOverall.filter { !it.isNowPlaying }.sortedByDescending { it.playCount }
            } else {
                aggregateFallbackTopTracks(allTracks)
            }
            val rows = mutableListOf<HomeRow>()
            nowPlaying?.let { rows += HomeRow.Track(it, badge = null) }
            candidateList.forEach { t ->
                rows += HomeRow.Track(t, badge = playCountBadge(t.playCount))
            }
            rows
        }
        HomeSortMode.LAST_7_DAYS -> {
            val candidateList = if (topTracks7Days.isNotEmpty()) {
                topTracks7Days.filter { !it.isNowPlaying }.sortedByDescending { it.playCount }
            } else {
                val cutoff = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
                aggregateFallbackTopTracks(allTracks.filter { it.timestampMillis != null && it.timestampMillis >= cutoff })
            }
            val rows = mutableListOf<HomeRow>()
            nowPlaying?.let { rows += HomeRow.Track(it, badge = null) }
            candidateList.forEach { t ->
                rows += HomeRow.Track(t, badge = playCountBadge(t.playCount))
            }
            rows
        }
        HomeSortMode.LAST_30_DAYS -> {
            val candidateList = if (topTracks30Days.isNotEmpty()) {
                topTracks30Days.filter { !it.isNowPlaying }.sortedByDescending { it.playCount }
            } else {
                val cutoff = System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000
                aggregateFallbackTopTracks(allTracks.filter { it.timestampMillis != null && it.timestampMillis >= cutoff })
            }
            val rows = mutableListOf<HomeRow>()
            nowPlaying?.let { rows += HomeRow.Track(it, badge = null) }
            candidateList.forEach { t ->
                rows += HomeRow.Track(t, badge = playCountBadge(t.playCount))
            }
            rows
        }
        HomeSortMode.TOP_ALBUMS -> {
            val rows = mutableListOf<HomeRow>()
            topAlbums.forEach { a ->
                rows += HomeRow.Album(a, badge = playCountBadge(a.playCount.toInt()))
            }
            rows
        }
        HomeSortMode.TOP_ARTISTS -> {
            val rows = mutableListOf<HomeRow>()
            topArtists.forEach { a ->
                rows += HomeRow.Artist(a, badge = playCountBadge(a.playCount.toInt()))
            }
            rows
        }
    }
}

private fun playCountBadge(count: Int): String? {
    if (count <= 0) return null
    return if (count >= 1000) "%.1fk".format(count / 1000.0) else count.toString()
}

private fun dateKeyOf(millis: Long): String {
    val cal = Calendar.getInstance().apply { timeInMillis = millis }
    return "${cal.get(Calendar.YEAR)}-${cal.get(Calendar.DAY_OF_YEAR)}"
}

private fun dateLabelOf(millis: Long): String? {
    val target = Calendar.getInstance().apply { timeInMillis = millis }
    val today = Calendar.getInstance()
    val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
    return when {
        isSameDay(target, today) -> null
        isSameDay(target, yesterday) -> "Yesterday"
        else -> {
            val months = arrayOf("Jan","Feb","Mar","Apr","May","Jun","Jul","Aug","Sep","Oct","Nov","Dec")
            "${target.get(Calendar.DAY_OF_MONTH)} ${months[target.get(Calendar.MONTH)]} ${target.get(Calendar.YEAR)}"
        }
    }
}

private fun isSameDay(a: Calendar, b: Calendar): Boolean =
    a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)

private const val NOW_PLAYING_POLL_MS = 12_000L
private const val RECENT_TRACKS_POLL_MS = 30_000L
private const val LISTEN_TICK_MS = 1_000L

/** Caps how many scrobbles the "Recent" tab keeps merging in across a
 *  session. Without this, allTracks grew forever the longer Home stayed
 *  open — every 30s poll prepended newly-scrobbled tracks and kept every
 *  older one too, so both memory and the cost of re-deriving the visible
 *  rows (filter/group/sort) crept up the longer you left the app open. */
private const val HOME_TRACK_HISTORY_CAP = 500
private const val RECENT_SCROBBLE_PREVIEW_CAP = 500

/** Bundles just the fields [HomeUiState.visibleRows] actually reads, so the
 *  background row-computation below only re-runs when one of them changes —
 *  not on every unrelated uiState update (e.g. the friends sheet opening). */
private data class RowsKey(
    val allTracks: List<HomeTrack>,
    val sortMode: HomeSortMode,
    val nowPlaying: HomeTrack?,
    val topTracksOverall: List<HomeTrack>,
    val topTracks7Days: List<HomeTrack>,
    val topTracks30Days: List<HomeTrack>,
    val topArtists: List<com.lastwave.app.data.repository.HomeArtistItem>,
    val topAlbums: List<com.lastwave.app.data.repository.HomeAlbum>,
)


@HiltViewModel
class HomeViewModel @Inject constructor(
    private val homeRepository: HomeRepository,
    private val localStatsRepository: com.lastwave.app.data.repository.LocalStatsRepository,
    private val tasteProfileProvider: com.lastwave.app.data.generate.TasteProfileProvider,
    private val sessionPreferences: SessionPreferences,
    private val themeRepository: ThemeRepository,
    private val viewingProfileState: com.lastwave.app.data.repository.ViewingProfileState,
    private val settingsPreferences: com.lastwave.app.data.local.SettingsPreferences,
    private val scrobbleRepository: com.lastwave.app.data.repository.ScrobbleRepository,
    private val scrobbleEventDao: com.lastwave.app.data.scrobble.ScrobbleEventDao,
    private val scrobbleSyncEngine: com.lastwave.app.data.scrobble.ScrobbleSyncEngine,
    private val artworkRepository: com.lastwave.app.data.artwork.ArtworkRepository,
    private val musicPlayer: com.lastwave.app.playback.MusicPlayer,
) : ViewModel() {

    companion object {
        private fun isLastFmUsername(username: String): Boolean =
            username.isNotBlank() && !username.equals("Guest User", ignoreCase = true)

        /**
         * Combines remote Last.fm totals with the user's unified local multi-platform music
         * database (Spotify Extended History + YouTube Music Takeout + Onyx + Last.fm).
         * Takes the higher unified count for each metric so importing Spotify/YT Music history
         * immediately updates the Home scrobble count even when Last.fm is connected.
         */
        internal fun mergeUnifiedHomeStats(lastFm: HomeStats?, localMusic: HomeStats?): HomeStats? {
            if (lastFm == null) return localMusic?.takeIf { it.scrobbles > 0L }
            if (localMusic == null || localMusic.scrobbles <= 0L) return lastFm
            return lastFm.copy(
                scrobbles = maxOf(lastFm.scrobbles, localMusic.scrobbles),
                trackCount = maxOf(lastFm.trackCount, localMusic.trackCount),
                artistCount = maxOf(lastFm.artistCount, localMusic.artistCount),
                albumCount = maxOf(lastFm.albumCount, localMusic.albumCount),
            )
        }

        /**
         * True when the local multi-platform music database contains more plays than Last.fm
         * alone (e.g., after importing Spotify or YouTube Music archives), so Top Tracks,
         * Top Artists, Top Albums, and Recent lists reflect the full imported history.
         */
        internal fun shouldUseUnifiedLocalCharts(lastFm: HomeStats?, localMusic: HomeStats?): Boolean =
            localMusic != null &&
                localMusic.scrobbles > 0L &&
                (lastFm == null || localMusic.scrobbles > lastFm.scrobbles)

        /**
         * Merges local Room recent plays with remote Last.fm recent plays using strict 1-to-1
         * closest-pair canonical matching within a ±180s window.
         *
         * Fixes calendar-minute boundary splits (`12:00:59` vs `12:01:01`), millisecond vs
         * whole-second mismatches, 50%-mark vs start-time skew, and artist/title formatting
         * differences — while ALWAYS preserving genuine back-to-back replays of the same song!
         */
        internal fun mergeUnifiedRecentTracks(
            localRecent: List<HomeTrack>,
            remoteRecent: List<HomeTrack>,
            cap: Int = HOME_TRACK_HISTORY_CAP,
        ): List<HomeTrack> {
            if (remoteRecent.isEmpty()) {
                return localRecent.sortedByDescending { it.timestampMillis ?: 0L }.take(cap)
            }
            if (localRecent.isEmpty()) {
                return remoteRecent.sortedByDescending { it.timestampMillis ?: 0L }.take(cap)
            }

            val mergedLocal = localRecent.toMutableList()
            val localKeySets = mergedLocal.map { t ->
                com.lastwave.app.data.scrobble.canonicalScrobbleKeys(t.artist, t.name)
                    .ifEmpty { setOf(t.key) }
            }
            val localIndicesByKey = HashMap<String, MutableList<Int>>(mergedLocal.size * 2)
            localKeySets.forEachIndexed { idx, keys ->
                for (k in keys) {
                    localIndicesByKey.getOrPut(k) { mutableListOf() }.add(idx)
                }
            }
            val matchedLocal = BooleanArray(mergedLocal.size)
            val unmatchedRemote = mutableListOf<HomeTrack>()

            for (remote in remoteRecent) {
                val remoteTs = remote.timestampMillis
                val remoteKeys = com.lastwave.app.data.scrobble.canonicalScrobbleKeys(remote.artist, remote.name)
                    .ifEmpty { setOf(remote.key) }

                var bestIdx = -1
                var bestDelta = Long.MAX_VALUE
                if (remoteTs != null) {
                    val candidateIndices = LinkedHashSet<Int>()
                    for (k in remoteKeys) {
                        localIndicesByKey[k]?.let(candidateIndices::addAll)
                    }
                    for (idx in candidateIndices) {
                        if (matchedLocal[idx]) continue
                        val localTs = mergedLocal[idx].timestampMillis ?: continue
                        val delta = kotlin.math.abs(localTs - remoteTs)
                        if (delta <= UNIFIED_RECENT_MERGE_WINDOW_MS && delta < bestDelta) {
                            bestDelta = delta
                            bestIdx = idx
                        }
                    }
                }

                if (bestIdx >= 0) {
                    matchedLocal[bestIdx] = true
                    val local = mergedLocal[bestIdx]
                    mergedLocal[bestIdx] = local.copy(
                        playCount = maxOf(local.playCount, remote.playCount),
                        artworkUrl = local.artworkUrl?.takeIf(String::isNotBlank) ?: remote.artworkUrl,
                        album = local.album?.takeIf(String::isNotBlank) ?: remote.album,
                        durationMs = local.durationMs?.takeIf { it > 0L && it != 210_000L } ?: remote.durationMs,
                        videoId = local.videoId?.takeIf(String::isNotBlank) ?: remote.videoId,
                    )
                } else {
                    unmatchedRemote += remote
                }
            }

            return (mergedLocal + unmatchedRemote)
                .sortedByDescending { it.timestampMillis ?: 0L }
                .take(cap)
        }

        private const val UNIFIED_RECENT_MERGE_WINDOW_MS = 180_000L
    }

    private val _uiState = MutableStateFlow(HomeUiState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()
    private val _listenElapsedSeconds = MutableStateFlow(0)
    val listenElapsedSeconds: StateFlow<Int> = _listenElapsedSeconds.asStateFlow()

    private data class SessionWatchKey(
        val username: String,
        val apiKey: String,
    )

    private var cachedTopTracks: List<HomeTrack> = emptyList()
    private var latestLastFmStats: HomeStats? = null
    private var latestLocalMusicStats: com.lastwave.app.data.repository.LocalStatsRepository.LocalStats? = null
    private var latestRemoteRecentTracks: List<HomeTrack> = emptyList()
    private var profileLoadJob: Job? = null
    private var fallbackForcedMostPlayed: Boolean = false

    private val _rows = MutableStateFlow<List<HomeRow>>(emptyList())

    /** The current tab's rows, pre-computed off the main thread.
     *  [HomeUiState.visibleRows] filters/groups/sorts the full track
     *  history — with thousands of scrobbles that's real CPU work, and
     *  running it inline inside a Compose `remember` block (as this used
     *  to) ran it on the UI thread every time a new track scrobbled in,
     *  which is exactly when Last.fm polling ticks — causing a visible
     *  stutter on Home right as a track changed. Recomputing it here on
     *  Dispatchers.Default and just handing the UI a finished list keeps
     *  that work off the frame budget entirely. */
    val rows: StateFlow<List<HomeRow>> = _rows.asStateFlow()

    init {
        // Wait for DataStore's initial read (`isLoaded`) before deciding between
        // Last.fm and local stats: calling `session.first()` on an unloaded cold
        // start returns blank defaults and can trap Stats in Guest mode until a
        // relogin changes `username`. Also watch `apiKey` so key updates recover.
        viewModelScope.launch {
            sessionPreferences.session
                .filter { it.isLoaded }
                .map { SessionWatchKey(username = it.username, apiKey = it.apiKey) }
                .distinctUntilChanged()
                .collect { sess ->
                    val connected = isLastFmUsername(sess.username) && sess.apiKey.isNotBlank()
                    val isViewingFriend = _uiState.value.isViewingFriend
                    _uiState.update { state ->
                        state.copy(
                            username = sess.username,
                            viewingUsername = if (isViewingFriend) state.viewingUsername else sess.username,
                            isLastFmConnected = connected,
                        )
                    }
                    // While viewing a friend, keep own identity up to date for
                    // returnToOwnProfile() without hijacking the friend screen.
                    if (!isViewingFriend) {
                        loadForUsername(sess.username, isConnectedSession = connected)
                    }
                }
        }
        viewModelScope.launch {
            settingsPreferences.settings.collect { misc ->
                _uiState.update { it.copy(pinnedFriends = misc.pinnedFriends) }
            }
        }
        viewModelScope.launch {
            scrobbleRepository.scrobbleEvents.collect {
                // Instantly update recent tracks list and scrobble count when a track scrobbles
                delay(1200L)
                refreshSilently()
            }
        }
        viewModelScope.launch {
            scrobbleEventDao.observeAll()
                .conflate()
                .collect { events ->
                    val (musicCount, streaks, localMusic) = withContext(Dispatchers.Default) {
                        val timestamps = ArrayList<Long>(events.size)
                        for (ev in events) {
                            if (com.lastwave.app.data.scrobble.ScrobbleMediaCategory.isMusic(ev.mediaCategory)) {
                                timestamps += ev.scrobbledAtMs
                            }
                        }
                        val st = com.lastwave.app.data.scrobble.ScrobbleRulesEngine.computeStreaks(timestamps)
                        val aggregated = if (timestamps.isNotEmpty()) {
                            localStatsRepository.buildFromMusicEvents(events)
                        } else {
                            null
                        }
                        Triple(timestamps.size, st, aggregated)
                    }
                    // Keep UI state bounded so huge imported scrobble histories do not
                    // stay pinned in memory across recompositions and OOM the app.
                    val recentPreview = if (events.size > RECENT_SCROBBLE_PREVIEW_CAP) {
                        events.take(RECENT_SCROBBLE_PREVIEW_CAP)
                    } else {
                        events
                    }
                    latestLocalMusicStats = localMusic
                    _uiState.update { state ->
                        val base = state.copy(
                            localScrobbleCount = musicCount,
                            currentStreakDays = streaks.currentStreakDays,
                            recentScrobbleEvents = recentPreview,
                        )
                        if (state.isViewingFriend || localMusic == null || localMusic.stats.scrobbles <= 0L) {
                            return@update base
                        }
                        if (state.isLocalStatsMode) {
                            val hasRecent = localMusic.recentTracks.isNotEmpty()
                            cachedTopTracks = localMusic.topTracks
                            base.copy(
                                isLoading = false,
                                stats = localMusic.stats,
                                allTracks = if (hasRecent) localMusic.recentTracks else localMusic.topTracks,
                                topTracksOverall = localMusic.topTracks,
                                topTracks7Days = localMusic.topTracks7Days,
                                topTracks30Days = localMusic.topTracks30Days,
                                topArtists = localMusic.topArtists.take(10),
                                topAlbums = localMusic.topAlbums.take(10),
                            )
                        } else {
                            val remoteBase = latestLastFmStats ?: state.stats
                            val unifiedStats = mergeUnifiedHomeStats(remoteBase, localMusic.stats)
                            if (shouldUseUnifiedLocalCharts(remoteBase, localMusic.stats)) {
                                cachedTopTracks = localMusic.topTracks
                                val mergedRecent = mergeUnifiedRecentTracks(
                                    localRecent = localMusic.recentTracks,
                                    remoteRecent = latestRemoteRecentTracks,
                                    cap = HOME_TRACK_HISTORY_CAP,
                                )
                                base.copy(
                                    stats = unifiedStats,
                                    allTracks = mergedRecent.ifEmpty { state.allTracks },
                                    topTracksOverall = localMusic.topTracks.ifEmpty { state.topTracksOverall },
                                    topTracks7Days = localMusic.topTracks7Days.ifEmpty { state.topTracks7Days },
                                    topTracks30Days = localMusic.topTracks30Days.ifEmpty { state.topTracks30Days },
                                    topArtists = localMusic.topArtists.take(10).ifEmpty { state.topArtists },
                                    topAlbums = localMusic.topAlbums.take(10).ifEmpty { state.topAlbums },
                                )
                            } else {
                                base.copy(stats = unifiedStats)
                            }
                        }
                    }
                    if (!_uiState.value.isViewingFriend && localMusic != null &&
                        (_uiState.value.isLocalStatsMode || shouldUseUnifiedLocalCharts(latestLastFmStats, localMusic.stats))
                    ) {
                        enrichArtistArtworks(localMusic.topArtists.take(10))
                    }
                }
        }
        viewModelScope.launch {
            scrobbleSyncEngine.pendingSyncCount.collect { pending ->
                _uiState.update { it.copy(pendingSyncCount = pending) }
            }
        }
        viewModelScope.launch {
            combine(
                musicPlayer.chromeState,
                scrobbleSyncEngine.nowPlaying,
            ) { chrome, externalNp ->
                chrome to externalNp
            }.collect { (chrome, externalNp) ->
                if (_uiState.value.isViewingFriend) return@collect
                val liveNowPlaying = deriveOwnNowPlaying(
                    chrome = chrome,
                    externalNp = externalNp,
                    previous = _uiState.value.nowPlaying,
                )
                val prev = _uiState.value.nowPlaying
                val changed = prev?.name != liveNowPlaying?.name ||
                    prev?.artist != liveNowPlaying?.artist ||
                    (prev == null) != (liveNowPlaying == null)
                if (changed) {
                    _listenElapsedSeconds.value = 0
                    notifyNowPlayingArtwork(liveNowPlaying)
                }
                _uiState.update { state ->
                    if (state.isViewingFriend) state else state.copy(nowPlaying = liveNowPlaying)
                }
            }
        }
        viewModelScope.launch {
            uiState
                .map {
                    RowsKey(
                        allTracks = it.allTracks,
                        sortMode = it.sortMode,
                        nowPlaying = it.nowPlaying,
                        topTracksOverall = it.topTracksOverall,
                        topTracks7Days = it.topTracks7Days,
                        topTracks30Days = it.topTracks30Days,
                        topArtists = it.topArtists,
                        topAlbums = it.topAlbums,
                    )
                }
                .distinctUntilChanged()
                .collectLatest { key ->
                    val computed = withContext(Dispatchers.Default) {
                        HomeUiState(
                            allTracks = key.allTracks,
                            sortMode = key.sortMode,
                            nowPlaying = key.nowPlaying,
                            topTracksOverall = key.topTracksOverall,
                            topTracks7Days = key.topTracks7Days,
                            topTracks30Days = key.topTracks30Days,
                            topArtists = key.topArtists,
                            topAlbums = key.topAlbums,
                        ).visibleRows()
                    }
                    _rows.value = computed
                }
        }
    }

    /** Dynamic Now Playing Theme (§5): tells ThemeRepository what track is
     *  currently playing so it can resolve real artwork (through the same
     *  Last.fm -> iTunes fallback every other screen uses) and extract an
     *  accent color from it. Cheap and safe to call every time nowPlaying is
     *  (re)computed, including from every poll tick — ThemeRepository
     *  dedupes on the track's cache key internally, so this only triggers
     *  real work when the track actually changes. */
    private fun notifyNowPlayingArtwork(track: HomeTrack?) {
        themeRepository.updateNowPlayingArtwork(track?.name, track?.artist)
    }

    private fun mergeRecentWithTop(
        nowPlaying: RecentTrack?,
        recent: List<RecentTrack>,
        topTracks: List<HomeTrack>,
        previousNowPlaying: HomeTrack? = _uiState.value.nowPlaying,
    ): Pair<HomeTrack?, List<HomeTrack>> {
        val topCountByKey = topTracks.associate { "${it.name.lowercase()}|${it.artist.lowercase()}" to it.playCount }
        val recentAsHome = recent.map { t ->
            val safeArtist = t.artist.displayName.takeIf { !com.lastwave.app.util.ArtistHelper.isPlayCountOrStat(it) } ?: ""
            val key = "${t.name.lowercase()}|${safeArtist.lowercase()}"
            HomeTrack(
                name = t.name,
                artist = safeArtist,
                artworkUrl = t.artworkUrl,
                timestampMillis = t.date?.uts?.toLongOrNull()?.times(1000),
                playCount = topCountByKey[key] ?: 0,
            )
        }
        val recentKeys = recentAsHome.map { it.key }.toSet()
        val extra = topTracks.filter { it.key !in recentKeys }
        val nowPlayingHome = nowPlaying?.let { np ->
            // Keep the previous HomeTrack instance structurally identical when
            // the same track is still playing: stamping a fresh wall-clock
            // timestamp on every 12s poll changed the data-class identity and
            // forced every downstream remember/derive on Home to recompute.
            val previous = previousNowPlaying
            val safeNpArtist = np.artist.displayName.takeIf { !com.lastwave.app.util.ArtistHelper.isPlayCountOrStat(it) } ?: ""
            val sameTrackStillPlaying = previous != null && previous.isNowPlaying &&
                previous.name.equals(np.name, ignoreCase = true) &&
                previous.artist.equals(safeNpArtist, ignoreCase = true)
            HomeTrack(
                name = np.name,
                artist = safeNpArtist,
                artworkUrl = np.artworkUrl,
                timestampMillis = if (sameTrackStillPlaying && previous != null) previous.timestampMillis else System.currentTimeMillis(),
                playCount = 0,
                isNowPlaying = true,
            )
        }
        return nowPlayingHome to (recentAsHome + extra)
    }

    private fun deriveOwnNowPlaying(
        chrome: com.lastwave.app.playback.PlaybackChromeState = musicPlayer.chromeState.value,
        externalNp: com.lastwave.app.data.scrobble.ActiveNowPlaying? = scrobbleSyncEngine.nowPlaying.value,
        previous: HomeTrack? = _uiState.value.nowPlaying,
    ): HomeTrack? {
        val currentTrack = chrome.current
        if (chrome.isPlaying && currentTrack != null &&
            currentTrack.mediaType == com.lastwave.app.playback.MediaType.SONG &&
            currentTrack.showId.isNullOrBlank()
        ) {
            val same = previous != null && previous.isNowPlaying &&
                previous.name.equals(currentTrack.title, ignoreCase = true) &&
                previous.artist.equals(currentTrack.artist, ignoreCase = true)
            return HomeTrack(
                name = currentTrack.title,
                artist = currentTrack.artist,
                artworkUrl = currentTrack.artworkUrl,
                timestampMillis = if (same && previous != null) previous.timestampMillis else System.currentTimeMillis(),
                playCount = 0,
                isNowPlaying = true,
                videoId = currentTrack.videoId,
            )
        }
        if (externalNp != null &&
            com.lastwave.app.data.scrobble.ScrobbleMediaCategory.isMusic(externalNp.mediaCategory) &&
            externalNp.title.isNotBlank() &&
            externalNp.artist.isNotBlank()
        ) {
            val same = previous != null && previous.isNowPlaying &&
                previous.name.equals(externalNp.title, ignoreCase = true) &&
                previous.artist.equals(externalNp.artist, ignoreCase = true)
            return HomeTrack(
                name = externalNp.title,
                artist = externalNp.artist,
                artworkUrl = previous?.takeIf { same }?.artworkUrl,
                timestampMillis = if (same && previous != null) previous.timestampMillis else externalNp.startedAtMs,
                playCount = 0,
                isNowPlaying = true,
            )
        }
        return null
    }

    private fun applyLastFmInitialData(
        username: String,
        data: HomeInitialData,
        connected: Boolean,
    ) {
        val isFriend = username.isNotBlank() && username != _uiState.value.username
        if (!isFriend) {
            latestLastFmStats = data.stats
        }
        val localMusic = if (isFriend) null else latestLocalMusicStats
        val useUnifiedLocal = !isFriend && shouldUseUnifiedLocalCharts(data.stats, localMusic?.stats)
        val effectiveStats = if (isFriend) data.stats else (mergeUnifiedHomeStats(data.stats, localMusic?.stats) ?: data.stats)
        cachedTopTracks = if (useUnifiedLocal && !localMusic?.topTracks.isNullOrEmpty()) localMusic!!.topTracks else data.topTracks
        val (lastFmNowPlaying, merged) = mergeRecentWithTop(data.recent.nowPlaying, data.recent.tracks, cachedTopTracks)
        if (!isFriend) {
            latestRemoteRecentTracks = merged
        }
        val finalTracks = if (useUnifiedLocal && localMusic != null && localMusic.recentTracks.isNotEmpty()) {
            mergeUnifiedRecentTracks(
                localRecent = localMusic.recentTracks,
                remoteRecent = merged,
                cap = HOME_TRACK_HISTORY_CAP,
            )
        } else {
            merged
        }
        // Own profile strictly reflects live playback (Onyx or active external app) so paused/stopped tracks
        // never stay stuck as "Now Playing" from stale Last.fm cache. Friend profiles still show Last.fm status.
        val resolvedNowPlaying = if (isFriend) lastFmNowPlaying else deriveOwnNowPlaying()
        notifyNowPlayingArtwork(resolvedNowPlaying)
        val resetFallbackSort = fallbackForcedMostPlayed
        fallbackForcedMostPlayed = false
        _uiState.update { state ->
            state.copy(
                isLoading = false,
                isRefreshing = false,
                viewingUsername = username,
                stats = effectiveStats,
                nowPlaying = resolvedNowPlaying,
                allTracks = finalTracks,
                topTracksOverall = cachedTopTracks,
                topTracks7Days = if (useUnifiedLocal && localMusic != null) localMusic.topTracks7Days else state.topTracks7Days,
                topTracks30Days = if (useUnifiedLocal && localMusic != null) localMusic.topTracks30Days else state.topTracks30Days,
                topArtists = if (useUnifiedLocal && localMusic != null) localMusic.topArtists.take(10) else state.topArtists,
                topAlbums = if (useUnifiedLocal && localMusic != null) localMusic.topAlbums.take(10) else state.topAlbums,
                page = data.recent.page,
                totalPages = data.recent.totalPages,
                sortMode = if (resetFallbackSort && state.sortMode == HomeSortMode.MOST_PLAYED) {
                    HomeSortMode.RECENT
                } else {
                    state.sortMode
                },
                isLocalStatsMode = false,
                isLastFmConnected = connected,
                error = null,
            )
        }
        if (useUnifiedLocal && localMusic != null) {
            preloadLocalTags()
            enrichArtistArtworks(localMusic.topArtists.take(10))
        } else {
            preloadPeriodTracks()
            preloadTopMeta(username)
        }
    }

    /**
     * Local Stats Mode: aggregates plays, top artists/tracks, and listening
     * time directly from the local Room database (saved playlists + liked +
     * downloads). Used when Last.fm is disconnected or temporarily unreachable.
     */
    private suspend fun tryLoadLocalStats(username: String, isConnected: Boolean): Boolean {
        val local = latestLocalMusicStats?.takeIf { it.stats.scrobbles > 0L }
            ?: runCatching { localStatsRepository.load() }.getOrNull()
            ?: return false
        cachedTopTracks = local.topTracks
        val hasTimestampedRecent = local.recentTracks.isNotEmpty()
        fallbackForcedMostPlayed = !hasTimestampedRecent
        _uiState.update {
            it.copy(
                isLoading = false,
                isRefreshing = false,
                viewingUsername = username,
                stats = local.stats,
                nowPlaying = deriveOwnNowPlaying(),
                // Use Recent when real timestamped scrobble events exist;
                // fall back to Most Played when only library aggregates exist.
                sortMode = if (hasTimestampedRecent) HomeSortMode.RECENT else HomeSortMode.MOST_PLAYED,
                allTracks = if (hasTimestampedRecent) local.recentTracks else local.topTracks,
                topTracksOverall = local.topTracks,
                topTracks7Days = local.topTracks7Days,
                topTracks30Days = local.topTracks30Days,
                topArtists = local.topArtists.take(10),
                topAlbums = local.topAlbums.take(10),
                page = 1,
                totalPages = 1,
                isLocalStatsMode = true,
                isLastFmConnected = isConnected,
                error = null,
            )
        }
        preloadLocalTags()
        enrichArtistArtworks(local.topArtists.take(10))
        return true
    }

    /** Genre chips from the taste profile (Last.fm tags or chart defaults for
     *  guests). Never fails the Stats screen — empty means hide the row. */
    private fun preloadLocalTags() {
        viewModelScope.launch(Dispatchers.IO) {
            val tags = runCatching { tasteProfileProvider.get().topTags.toList() }
                .getOrDefault(emptyList()).take(8)
            _uiState.update { it.copy(topTags = tags) }
        }
    }

    /** Podium meta for a connected Last.fm account: top artists + albums for
     *  [username] (own or friend) plus own taste tags. Each fetch fails
     *  independently so one flaky call never clears the others. */
    private fun preloadTopMeta(username: String, period: String = "overall") {
        viewModelScope.launch(Dispatchers.IO) {
            homeRepository.fetchTopArtistsForPeriod(period, 10, username = username)
                .onSuccess { artists ->
                    if (_uiState.value.viewingUsername != username || _uiState.value.isLocalStatsMode) return@onSuccess
                    val top = artists.take(10)
                    _uiState.update { it.copy(topArtists = top) }
                    enrichArtistArtworks(top)
                }
        }
        viewModelScope.launch(Dispatchers.IO) {
            homeRepository.fetchTopAlbums(period = period, limit = 10, username = username)
                .onSuccess { albums ->
                    if (_uiState.value.viewingUsername != username || _uiState.value.isLocalStatsMode) return@onSuccess
                    _uiState.update { it.copy(topAlbums = albums.take(10)) }
                }
        }
        // Tags are personal (own taste), not the viewed friend's.
        if (!isLastFmUsername(_uiState.value.username)) {
            preloadLocalTags()
            return
        }
        if (_uiState.value.isViewingFriend) {
            _uiState.update { it.copy(topTags = emptyList()) }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val tags = runCatching { tasteProfileProvider.get().topTags.toList() }
                .getOrDefault(emptyList()).take(8)
            _uiState.update { it.copy(topTags = tags) }
        }
    }

    private fun preloadPeriodTracks() {
        val target = _uiState.value.viewingUsername
        viewModelScope.launch(Dispatchers.IO) {
            homeRepository.fetchTopTracksForPeriod("7day", 50, username = target).onSuccess { tracks ->
                if (_uiState.value.viewingUsername == target) {
                    _uiState.update { it.copy(topTracks7Days = tracks) }
                }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            homeRepository.fetchTopTracksForPeriod("1month", 50, username = target).onSuccess { tracks ->
                if (_uiState.value.viewingUsername == target) {
                    _uiState.update { it.copy(topTracks30Days = tracks) }
                }
            }
        }
    }

    private fun enrichArtistArtworks(artists: List<HomeArtistItem>) {
        if (artists.isEmpty()) return
        val expectedNames = artists.map { it.name }
        viewModelScope.launch(Dispatchers.IO) {
            val updated = artists.map { artist ->
                if (artist.artworkUrl.isNullOrBlank()) {
                    val resolved = artworkRepository.resolveArtist(artist.name)
                    if (resolved != null) artist.copy(artworkUrl = resolved) else artist
                } else artist
            }
            _uiState.update { state ->
                if (state.topArtists.map { it.name } == expectedNames) {
                    state.copy(topArtists = updated)
                } else {
                    state
                }
            }
        }
    }

    fun refresh() {
        // When degraded to local stats while signed in, pull-to-refresh must
        // retry Last.fm instead of trapping the user until relogin.
        if (_uiState.value.isLocalStatsMode && !_uiState.value.isViewingFriend) {
            viewModelScope.launch(Dispatchers.IO) {
                _uiState.update { it.copy(isRefreshing = true) }
                val session = sessionPreferences.awaitLoadedSession()
                val connected = isLastFmUsername(session.username) && session.apiKey.isNotBlank()
                if (connected) {
                    var recovered = false
                    homeRepository.fetchInitialData(username = session.username, forceRefresh = true)
                        .onSuccess { data ->
                            applyLastFmInitialData(session.username, data, connected = true)
                            recovered = true
                        }
                    if (recovered) return@launch
                }
                try {
                    val local = localStatsRepository.load()
                    cachedTopTracks = local.topTracks
                    val tags = runCatching { tasteProfileProvider.get().topTags.toList() }
                        .getOrDefault(emptyList()).take(8)
                    _uiState.update {
                        it.copy(
                            isRefreshing = false,
                            stats = local.stats,
                            allTracks = if (local.recentTracks.isNotEmpty()) local.recentTracks else local.topTracks,
                            topTracksOverall = local.topTracks,
                            topTracks7Days = local.topTracks7Days,
                            topTracks30Days = local.topTracks30Days,
                            topArtists = local.topArtists.take(10),
                            topAlbums = local.topAlbums.take(10),
                            topTags = tags,
                            isLastFmConnected = connected,
                            error = null,
                        )
                    }
                } catch (e: Exception) {
                    _uiState.update { it.copy(isRefreshing = false, error = e.message) }
                }
            }
            return
        }
        val target = _uiState.value.viewingUsername
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isRefreshing = true) }
            try {
                val recent = homeRepository.fetchRecentTracks(username = target, forceRefresh = true)
                val statsResult = homeRepository.fetchStats(username = target, forceRefresh = true)
                recent.fold(
                    onSuccess = { page ->
                        val (lastFmNp, merged) = mergeRecentWithTop(page.nowPlaying, page.tracks, cachedTopTracks)
                        val resolvedNp = if (_uiState.value.isViewingFriend) lastFmNp else deriveOwnNowPlaying()
                        notifyNowPlayingArtwork(resolvedNp)
                        val freshStats = statsResult.getOrNull()
                        if (!_uiState.value.isViewingFriend && freshStats != null) {
                            latestLastFmStats = freshStats
                        }
                        val localMusic = if (_uiState.value.isViewingFriend) null else latestLocalMusicStats
                        if (!_uiState.value.isViewingFriend) {
                            latestRemoteRecentTracks = merged
                        }
                        val useUnifiedLocal = !_uiState.value.isViewingFriend &&
                            shouldUseUnifiedLocalCharts(freshStats ?: latestLastFmStats, localMusic?.stats)
                        val finalMerged = if (useUnifiedLocal && localMusic != null && localMusic.recentTracks.isNotEmpty()) {
                            mergeUnifiedRecentTracks(
                                localRecent = localMusic.recentTracks,
                                remoteRecent = merged,
                                cap = HOME_TRACK_HISTORY_CAP,
                            )
                        } else {
                            merged
                        }
                        _uiState.update { state ->
                            val baseStats = freshStats ?: latestLastFmStats ?: state.stats
                            val resolvedRemote = if (baseStats != null && baseStats.scrobbles <= 0L && page.totalScrobbles > 0L) {
                                baseStats.copy(scrobbles = page.totalScrobbles)
                            } else baseStats
                            val resolvedStats = if (state.isViewingFriend) {
                                resolvedRemote
                            } else {
                                mergeUnifiedHomeStats(resolvedRemote, localMusic?.stats) ?: resolvedRemote
                            }
                            state.copy(
                                isRefreshing = false,
                                stats = resolvedStats,
                                nowPlaying = resolvedNp,
                                allTracks = finalMerged,
                                page = page.page,
                                totalPages = page.totalPages,
                                error = null,
                            )
                        }
                        if (!useUnifiedLocal) {
                            preloadPeriodTracks()
                        }
                    },
                    onFailure = { e -> _uiState.update { it.copy(isRefreshing = false, error = e.message) } },
                )
            } catch (e: Exception) {
                _uiState.update { it.copy(isRefreshing = false, error = e.message) }
            } finally {
                _uiState.update { it.copy(isRefreshing = false) }
            }
        }
    }

    private var pageLoadInFlight = false

    fun loadNextPage() {
        val current = _uiState.value
        if (current.page >= current.totalPages) return
        // One page request at a time: oscillation around the "near end"
        // scroll threshold used to fire duplicate concurrent requests for
        // the same page while the first fetch was still in flight.
        if (pageLoadInFlight) return
        pageLoadInFlight = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                homeRepository.fetchRecentTracks(page = current.page + 1, username = current.viewingUsername).onSuccess { page ->
                    val (_, merged) = mergeRecentWithTop(null, page.tracks, cachedTopTracks)
                    if (!current.isViewingFriend) {
                        val existingRemote = latestRemoteRecentTracks.map { it.key to it.timestampMillis }.toSet()
                        val newRemote = merged.filter { (it.key to it.timestampMillis) !in existingRemote }
                        latestRemoteRecentTracks = latestRemoteRecentTracks + newRemote
                    }
                    _uiState.update { state ->
                        val localMusic = if (state.isViewingFriend) null else latestLocalMusicStats
                        val useUnifiedLocal = !state.isViewingFriend &&
                            shouldUseUnifiedLocalCharts(latestLastFmStats ?: state.stats, localMusic?.stats)
                        val updatedTracks = if (useUnifiedLocal && localMusic != null && localMusic.recentTracks.isNotEmpty()) {
                            mergeUnifiedRecentTracks(
                                localRecent = localMusic.recentTracks,
                                remoteRecent = latestRemoteRecentTracks,
                                cap = maxOf(HOME_TRACK_HISTORY_CAP, state.allTracks.size + merged.size),
                            )
                        } else {
                            val existingKeys = state.allTracks.map { it.key to it.timestampMillis }.toSet()
                            val newOnes = merged.filter { (it.key to it.timestampMillis) !in existingKeys }
                            state.allTracks + newOnes
                        }
                        state.copy(
                            allTracks = updatedTracks,
                            page = page.page,
                            totalPages = page.totalPages,
                        )
                    }
                }
            } finally {
                pageLoadInFlight = false
            }
        }
    }

    fun setSortMode(mode: HomeSortMode) {
        _uiState.update { it.copy(sortMode = mode) }
        val target = _uiState.value.viewingUsername
        
        val period = when (mode) {
            HomeSortMode.RECENT, HomeSortMode.MOST_PLAYED, HomeSortMode.TOP_ALBUMS, HomeSortMode.TOP_ARTISTS -> "overall"
            HomeSortMode.LAST_7_DAYS -> "7day"
            HomeSortMode.LAST_30_DAYS -> "1month"
        }
        val useUnifiedLocal = !_uiState.value.isViewingFriend &&
            shouldUseUnifiedLocalCharts(latestLastFmStats, latestLocalMusicStats?.stats)
        if (!_uiState.value.isLocalStatsMode && !useUnifiedLocal) {
            preloadTopMeta(target, period)
        }
        
        if (mode == HomeSortMode.LAST_7_DAYS && _uiState.value.topTracks7Days.isEmpty()) {
            viewModelScope.launch(Dispatchers.IO) {
                homeRepository.fetchTopTracksForPeriod("7day", 50, username = target).onSuccess { tracks ->
                    _uiState.update { it.copy(topTracks7Days = tracks) }
                }
            }
        } else if (mode == HomeSortMode.LAST_30_DAYS && _uiState.value.topTracks30Days.isEmpty()) {
            viewModelScope.launch(Dispatchers.IO) {
                homeRepository.fetchTopTracksForPeriod("1month", 50, username = target).onSuccess { tracks ->
                    _uiState.update { it.copy(topTracks30Days = tracks) }
                }
            }
        }
    }

    /** Opens the friend-switcher sheet — lazily loads the signed-in user's
     *  own friends list (user.getfriends) the first time it's opened. */
    fun openFriendsSheet() {
        _uiState.update { it.copy(showFriendsSheet = true) }
        if (_uiState.value.friends.isEmpty()) {
            viewModelScope.launch(Dispatchers.IO) {
                _uiState.update { it.copy(isLoadingFriends = true) }
                homeRepository.fetchFriends().fold(
                    onSuccess = { list -> _uiState.update { it.copy(friends = list, isLoadingFriends = false) } },
                    onFailure = { _uiState.update { it.copy(isLoadingFriends = false) } },
                )
            }
        }
    }

    fun dismissFriendsSheet() {
        _uiState.update { it.copy(showFriendsSheet = false) }
    }

    fun toggleFriendPinned(username: String) {
        viewModelScope.launch { settingsPreferences.toggleFriendPinned(username) }
    }

    /** Switches the whole Home screen over to a friend's data — every
     *  fetch (recent tracks, stats, top tracks for every period) re-runs
     *  for [friend]'s username instead of the signed-in one. */
    fun viewFriend(friend: FriendEntry) {
        _uiState.update { it.copy(showFriendsSheet = false) }
        viewingProfileState.set(friend.name)
        loadForUsername(friend.name)
    }

    /** Switches back to the signed-in user's own data. */
    fun returnToOwnProfile() {
        viewingProfileState.set(null)
        loadForUsername(_uiState.value.username)
    }

    private fun loadForUsername(username: String, isConnectedSession: Boolean? = null) {
        profileLoadJob?.cancel()
        profileLoadJob = viewModelScope.launch(Dispatchers.IO) {
            val connected = isConnectedSession ?: run {
                val session = sessionPreferences.awaitLoadedSession()
                isLastFmUsername(session.username) && session.apiKey.isNotBlank()
            }
            val currentOwn = _uiState.value.username
            val isOwnProfile = !isLastFmUsername(username) || username == currentOwn
            // Blank / "Guest User" (or signed-in username missing an API key) runs locally.
            if (!isLastFmUsername(username) || (isOwnProfile && !connected)) {
                _uiState.update {
                    it.copy(
                        isLoading = true,
                        error = null,
                        viewingUsername = username,
                        isLastFmConnected = connected,
                    )
                }
                if (!tryLoadLocalStats(username, isConnected = connected)) {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            viewingUsername = username,
                            stats = null,
                            allTracks = emptyList(),
                            topTracksOverall = emptyList(),
                            isLocalStatsMode = true,
                            isLastFmConnected = connected,
                            error = "Couldn't load local stats",
                        )
                    }
                }
                return@launch
            }
            _uiState.update {
                it.copy(
                    isLoading = true,
                    error = null,
                    viewingUsername = username,
                    isLastFmConnected = connected,
                    // Reset period caches from the previous account — the
                    // 7-day/30-day tabs would otherwise briefly show the
                    // last-viewed account's tracks under the new one's name.
                    topTracks7Days = emptyList(),
                    topTracks30Days = emptyList(),
                )
            }
            val result = homeRepository.fetchInitialData(username = username)
            result.fold(
                onSuccess = { data -> applyLastFmInitialData(username, data, connected) },
                onFailure = { e ->
                    // Own profile failing (e.g. offline / cold-start timeout)
                    // degrades to local mode; friend failures stay errors.
                    if (isOwnProfile) {
                        if (!tryLoadLocalStats(username, isConnected = connected)) {
                            _uiState.update {
                                it.copy(isLoading = false, error = e.message ?: "Couldn't load that profile")
                            }
                        }
                    } else {
                        _uiState.update { it.copy(isLoading = false, error = e.message ?: "Couldn't load that profile") }
                    }
                },
            )
        }
    }

    fun refreshSilently() {
        // Recover automatically to Last.fm when signed in if earlier cold-start
        // fell back to local stats; otherwise refresh Room aggregates cheaply.
        if (_uiState.value.isLocalStatsMode && !_uiState.value.isViewingFriend) {
            viewModelScope.launch(Dispatchers.IO) {
                val session = sessionPreferences.awaitLoadedSession()
                val connected = isLastFmUsername(session.username) && session.apiKey.isNotBlank()
                if (connected) {
                    val result = runCatching {
                        homeRepository.fetchInitialData(username = session.username, forceRefresh = true)
                    }.getOrNull()
                    var recovered = false
                    result?.onSuccess { data ->
                        if (!_uiState.value.isViewingFriend) {
                            applyLastFmInitialData(session.username, data, connected = true)
                        }
                        recovered = true
                    }
                    if (recovered) return@launch
                }
                runCatching { localStatsRepository.load() }.onSuccess { local ->
                    cachedTopTracks = local.topTracks
                    _uiState.update {
                        it.copy(
                            stats = local.stats,
                            allTracks = if (local.recentTracks.isNotEmpty()) local.recentTracks else local.topTracks,
                            topTracksOverall = local.topTracks,
                            topTracks7Days = local.topTracks7Days,
                            topTracks30Days = local.topTracks30Days,
                            topArtists = local.topArtists.take(10),
                            topAlbums = local.topAlbums.take(10),
                            isLastFmConnected = connected,
                        )
                    }
                }
                val tags = runCatching { tasteProfileProvider.get().topTags.toList() }
                    .getOrDefault(emptyList()).take(8)
                _uiState.update { it.copy(topTags = tags) }
            }
            return
        }
        val target = _uiState.value.viewingUsername
        if (target.isBlank() || target.equals("Guest User", ignoreCase = true)) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                var recentTotalScrobbles = 0L
                val recent = homeRepository.fetchRecentTracks(username = target, forceRefresh = true)
                recent.onSuccess { page ->
                    recentTotalScrobbles = page.totalScrobbles
                    val (lastFmNp, merged) = mergeRecentWithTop(page.nowPlaying, page.tracks, cachedTopTracks)
                    val resolvedNp = if (_uiState.value.isViewingFriend) lastFmNp else deriveOwnNowPlaying()
                    notifyNowPlayingArtwork(resolvedNp)
                    if (!_uiState.value.isViewingFriend) {
                        latestRemoteRecentTracks = merged
                    }
                    _uiState.update { state ->
                        val baseStats = state.stats
                        val resolvedStats = if (baseStats != null && baseStats.scrobbles <= 0L && page.totalScrobbles > 0L) {
                            baseStats.copy(scrobbles = page.totalScrobbles)
                        } else baseStats
                        val localMusic = if (state.isViewingFriend) null else latestLocalMusicStats
                        val useUnifiedLocal = !state.isViewingFriend &&
                            shouldUseUnifiedLocalCharts(latestLastFmStats ?: resolvedStats, localMusic?.stats)
                        val unifiedTracks = if (useUnifiedLocal && localMusic != null && localMusic.recentTracks.isNotEmpty()) {
                            mergeUnifiedRecentTracks(
                                localRecent = localMusic.recentTracks,
                                remoteRecent = merged,
                                cap = HOME_TRACK_HISTORY_CAP,
                            )
                        } else {
                            merged
                        }
                        state.copy(
                            stats = resolvedStats,
                            nowPlaying = resolvedNp,
                            allTracks = unifiedTracks,
                            page = page.page,
                            totalPages = page.totalPages,
                        )
                    }
                }
                homeRepository.fetchStats(username = target, forceRefresh = true).onSuccess { freshStats ->
                    if (!_uiState.value.isViewingFriend) {
                        latestLastFmStats = freshStats
                    }
                    _uiState.update { state ->
                        val finalScrobbles = when {
                            freshStats.scrobbles > 0L -> freshStats.scrobbles
                            recentTotalScrobbles > 0L -> recentTotalScrobbles
                            (latestLastFmStats?.scrobbles ?: 0L) > 0L -> latestLastFmStats!!.scrobbles
                            else -> 0L
                        }
                        val resolvedRemote = if (freshStats.scrobbles <= 0L && finalScrobbles > 0L) {
                            freshStats.copy(scrobbles = finalScrobbles)
                        } else freshStats
                        val resolved = if (state.isViewingFriend) {
                            resolvedRemote
                        } else {
                            mergeUnifiedHomeStats(resolvedRemote, latestLocalMusicStats?.stats) ?: resolvedRemote
                        }
                        state.copy(stats = resolved)
                    }
                }
            }
        }
    }

    /** Runs the now-playing + recent-tracks + listen-timer loops concurrently.
     *  Call from a lifecycle-aware LaunchedEffect(repeatOnLifecycle(STARTED))
     *  so polling stops the moment the screen backgrounds. Polls whichever
     *  account is currently being viewed (yours, or a friend's). */
    suspend fun pollWhileActive() = coroutineScope {
        // Retry Last.fm automatically when Home resumes while stuck in an
        // offline fallback for a signed-in user; already-loaded Last.fm sessions
        // stay manual-refresh only.
        val current = _uiState.value
        if (!current.isLoading && current.isLocalStatsMode && !current.isViewingFriend && current.isLastFmConnected) {
            refreshSilently()
        }
        // We no longer refresh automatically on opening/returning to Home screen
        // refreshSilently()

        // Also disabling the automatic polling loops to prevent auto-refreshing at the home page.
        // If users want new data, they must manually pull-to-refresh.
        /*
        launch {
            while (true) {
                delay(NOW_PLAYING_POLL_MS)
                val target = _uiState.value.viewingUsername
                if (target.isNotBlank() && !target.equals("Guest User", ignoreCase = true)) {
                    val result = runCatching { homeRepository.fetchRecentTracks(limit = 2, username = target, forceRefresh = true) }.getOrNull()
                    result?.onSuccess { page ->
                        val (nowPlaying, _) = mergeRecentWithTop(page.nowPlaying, emptyList(), cachedTopTracks)
                        val previousNp = _uiState.value.nowPlaying
                        val trackEnded = previousNp != null && nowPlaying == null
                        val trackChanged = (previousNp?.name != nowPlaying?.name || previousNp?.artist != nowPlaying?.artist)

                        notifyNowPlayingArtwork(nowPlaying)
                        if (trackChanged) _listenElapsedSeconds.value = 0
                        _uiState.update { state ->
                            state.copy(nowPlaying = nowPlaying)
                        }
                        // When a track finishes or changes, auto-refresh recent tracks list immediately
                        if (trackEnded || (trackChanged && previousNp != null)) {
                            // refreshSilently() // disabled
                        }
                    }?.onFailure {
                        // On error or rate limit, back off for 15 seconds before retrying
                        delay(15_000L)
                    }
                }
            }
        }
        */
        /*
        launch {
            while (true) {
                delay(RECENT_TRACKS_POLL_MS)
                val target = _uiState.value.viewingUsername
                if (target.isNotBlank() && !target.equals("Guest User", ignoreCase = true)) {
                    val result = runCatching { homeRepository.fetchRecentTracks(username = target, forceRefresh = true) }.getOrNull()
                    result?.onSuccess { page ->
                        val (nowPlaying, merged) = mergeRecentWithTop(page.nowPlaying, page.tracks, cachedTopTracks)
                        notifyNowPlayingArtwork(nowPlaying)
                        _uiState.update { state ->
                            val recentOnly = merged.filter { it.timestampMillis != null }
                            val existingKeys = state.allTracks.map { it.key to it.timestampMillis }.toSet()
                            val newOnes = recentOnly.filter { (it.key to it.timestampMillis) !in existingKeys }
                            val combined = (newOnes + state.allTracks)
                                .distinctBy { it.key to it.timestampMillis }
                                .take(HOME_TRACK_HISTORY_CAP)
                            val baseStats = state.stats
                            val resolvedStats = if (baseStats != null && baseStats.scrobbles <= 0L && page.totalScrobbles > 0L) {
                                baseStats.copy(scrobbles = page.totalScrobbles)
                            } else baseStats
                            state.copy(stats = resolvedStats, nowPlaying = nowPlaying, allTracks = combined, totalPages = page.totalPages)
                        }
                    }?.onFailure {
                        // On error or rate limit, back off for 20 seconds before retrying
                        delay(20_000L)
                    }
                }
            }
        }
        */
        launch {
            while (true) {
                delay(LISTEN_TICK_MS)
                if (_uiState.value.nowPlaying != null) {
                    _listenElapsedSeconds.update { it + 1 }
                }
            }
        }
    }

    fun dismissError() = _uiState.update { it.copy(error = null) }

    fun toggleScrobbleLove(event: com.lastwave.app.data.scrobble.ScrobbleEventEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            scrobbleSyncEngine.setTrackLoved(
                artist = event.artist,
                title = event.title,
                loved = !event.isLoved,
                eventId = event.id,
            )
        }
    }

    fun deleteScrobbleEvent(event: com.lastwave.app.data.scrobble.ScrobbleEventEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            scrobbleSyncEngine.deleteScrobble(event.id)
        }
    }

    fun changeScrobbleCategory(event: com.lastwave.app.data.scrobble.ScrobbleEventEntity, newCategory: String) {
        viewModelScope.launch(Dispatchers.IO) {
            scrobbleSyncEngine.updateScrobbleCategory(event.id, newCategory)
        }
    }

    fun editScrobbleEvent(
        event: com.lastwave.app.data.scrobble.ScrobbleEventEntity,
        newTitle: String,
        newArtist: String,
        newAlbum: String,
        saveAsAutoRule: Boolean,
        applyRetroactively: Boolean,
        newGenre: String = event.genre,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            scrobbleSyncEngine.editScrobbleEvent(
                event = event,
                newTitle = newTitle,
                newArtist = newArtist,
                newAlbum = newAlbum,
                saveAsAutoRule = saveAsAutoRule,
                applyRetroactively = applyRetroactively,
            )
            if (newGenre.trim() != event.genre.trim()) {
                scrobbleSyncEngine.updateFullScrobbleMetadata(
                    id = event.id,
                    title = newTitle.trim().ifBlank { event.title },
                    artist = newArtist.trim().ifBlank { event.artist },
                    album = newAlbum.trim(),
                    genre = newGenre.trim(),
                )
            }
        }
    }
}
