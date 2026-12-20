package com.lastwave.app.ui.search

import android.os.SystemClock
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import com.lastwave.app.diagnostics.AppLog
import com.lastwave.app.diagnostics.FlightRecorder
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lastwave.app.data.generate.LocalAudioFormats
import com.lastwave.app.data.generate.isLocalAudioPath
import com.lastwave.app.data.search.SearchHistoryRepository
import com.lastwave.app.data.search.SearchRepository
import com.lastwave.app.data.search.SearchResultItem
import com.lastwave.app.data.search.SearchResultType
import com.lastwave.app.data.search.SearchTab
import com.lastwave.app.data.search.effectiveTab
import com.lastwave.app.playback.MediaType
import com.lastwave.app.playback.MusicPlayer
import com.lastwave.app.playback.PlayableTrack
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

enum class SearchStatus { IDLE, LOADING, EMPTY, RESULTS }

@Immutable
data class SearchUiState(
    val query: String = "",
    val tab: SearchTab = SearchTab.ALL,
    val status: SearchStatus = SearchStatus.IDLE,
    val results: List<SearchResultItem> = emptyList(),
    /** Query the current [results] belong to, so stale rows are never kept. */
    val resultsQuery: String = "",
    /** True once the full multi-source search has replaced the fast pass for [resultsQuery]. */
    val resultsEnriched: Boolean = false,
    val suggestions: List<String> = emptyList(),
    val recentSearches: List<String> = emptyList(),
    val isShowingSuggestions: Boolean = false,
)

/**
 * YouTube Music & Last.fm search with live auto-complete suggestions,
 * persistent search history, debounced search, and multi-tab results.
 */
@HiltViewModel
class SearchViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: SearchRepository,
    private val historyRepository: SearchHistoryRepository,
    private val musicPlayer: MusicPlayer,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SearchUiState())
    val uiState: StateFlow<SearchUiState> = _uiState.asStateFlow()

    private var debounceJob: Job? = null
    private var suggestionsJob: Job? = null
    private var fastSearchJob: Job? = null
    private var searchJob: Job? = null
    private var searchQueueJob: Job? = null
    private var playResolveJob: Job? = null
    /**
     * Every keystroke, tab change, or explicit search bumps this. Results and
     * failures from an older request are dropped even if their provider ignored
     * cancellation.
     */
    private var searchGeneration: Int = 0

    init {
        // Opened with a ready-made query (e.g. from music recognition).
        savedStateHandle.get<String>("q")?.takeIf { it.isNotBlank() }?.let(::executeSearch)
        viewModelScope.launch {
            historyRepository.history.collect { history ->
                _uiState.update { it.copy(recentSearches = history) }
            }
        }
    }

    fun setQuery(query: String) {
        val generation = ++searchGeneration
        debounceJob?.cancel()
        suggestionsJob?.cancel()
        fastSearchJob?.cancel()
        searchJob?.cancel()

        val trimmed = query.trim()
        _uiState.update {
            it.copy(
                query = query,
                isShowingSuggestions = trimmed.isNotBlank(),
                // Keep the previous results on screen while the tiny first
                // search runs. Replacing them with a full-screen spinner on
                // every keystroke is what made live search feel frozen.
                status = when {
                    trimmed.isBlank() -> SearchStatus.IDLE
                    it.results.isEmpty() -> SearchStatus.LOADING
                    else -> SearchStatus.RESULTS
                },
                results = if (trimmed.isBlank()) emptyList() else it.results,
                resultsQuery = if (trimmed.isBlank()) "" else it.resultsQuery,
                suggestions = if (trimmed.isBlank()) emptyList() else it.suggestions,
            )
        }

        if (trimmed.isBlank()) {
            musicPlayer.cancelSearchResultWarm()
            _uiState.update {
                it.copy(
                    status = SearchStatus.IDLE,
                    results = emptyList(),
                    resultsQuery = "",
                    resultsEnriched = false,
                    suggestions = emptyList(),
                    isShowingSuggestions = false,
                )
            }
            return
        }

        // Suggestions stay snappy, but no longer race the result search on
        // every single character.
        suggestionsJob = if (trimmed.length >= 2) {
            viewModelScope.launch {
                delay(220)
                val suggestions = repository.getSuggestions(trimmed)
                if (generation == searchGeneration && _uiState.value.query.trim() == trimmed) {
                    _uiState.update { it.copy(suggestions = suggestions) }
                }
            }
        } else null

        // First paint: one lightweight YouTube Music query + the on-device
        // index. This is what the user sees while still typing.
        fastSearchJob = viewModelScope.launch {
            delay(200)
            val tab = _uiState.value.tab
            val startedAt = SystemClock.elapsedRealtime()
            // A slow fast-pass (network congestion, large local library) must not
            // land seconds later and reshuffle an already enriched result list
            // under the user's finger.
            val fast = withTimeoutOrNull(FAST_SEARCH_TIMEOUT_MS) {
                repository.searchFast(tab, trimmed)
            }.orEmpty()
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            if (generation != searchGeneration ||
                _uiState.value.query.trim() != trimmed ||
                _uiState.value.tab != tab
            ) return@launch
            val current = _uiState.value
            // Full results for this exact query are already on screen: keep them.
            // Replacing them with the lightweight fast pass reordered rows (e.g.
            // "Can't Stop" jumping away while the user was tapping it).
            if (current.resultsQuery == trimmed && current.resultsEnriched) return@launch
            if (fast.isNotEmpty()) {
                _uiState.update {
                    it.copy(
                        status = SearchStatus.RESULTS,
                        results = fast,
                        resultsQuery = trimmed,
                        resultsEnriched = false,
                    )
                }
                FlightRecorder.recordResponse(
                    action = "search.fast",
                    detail = "tab=${tab.name} q='${trimmed.take(60)}' top=${describeTop(fast)}",
                    result = "results:${fast.size}",
                    durationMs = elapsed,
                )
            }
        }

        // Full multi-source enrichment waits until typing settles. Previous
        // behaviour fired the complete ALL search (songs, artists, albums,
        // playlists, podcasts, Spotify, Deezer, lyrics) on a 180 ms debounce,
        // producing hundreds of requests and heavy GC churn per query.
        debounceJob = if (trimmed.length >= 2) {
            viewModelScope.launch {
                delay(800)
                if (generation == searchGeneration) {
                    triggerSearch(trimmed, saveToHistory = false, generation = generation)
                }
            }
        } else null
    }

    fun setTab(tab: SearchTab) {
        if (_uiState.value.tab == tab) return
        val generation = ++searchGeneration
        debounceJob?.cancel()
        suggestionsJob?.cancel()
        fastSearchJob?.cancel()
        searchJob?.cancel()
        _uiState.update {
            it.copy(
                tab = tab,
                isShowingSuggestions = false,
                results = emptyList(),
                resultsQuery = "",
                resultsEnriched = false,
                status = if (it.query.isBlank()) SearchStatus.IDLE else SearchStatus.LOADING,
            )
        }
        val q = _uiState.value.query
        if (q.isNotBlank()) {
            triggerSearch(q, saveToHistory = false, generation = generation)
        }
    }

    fun searchNow() {
        val q = _uiState.value.query
        if (q.isBlank()) return
        executeSearch(q)
    }

    fun executeSearch(query: String) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return
        val generation = ++searchGeneration
        debounceJob?.cancel()
        suggestionsJob?.cancel()
        fastSearchJob?.cancel()
        searchJob?.cancel()
        historyRepository.add(trimmed)
        _uiState.update {
            it.copy(
                query = trimmed,
                status = SearchStatus.LOADING,
                results = emptyList(),
                resultsQuery = "",
                resultsEnriched = false,
                isShowingSuggestions = false,
            )
        }
        fastSearchJob = viewModelScope.launch {
            val tab = _uiState.value.tab
            val startedAt = SystemClock.elapsedRealtime()
            val fast = withTimeoutOrNull(FAST_SEARCH_TIMEOUT_MS) {
                repository.searchFast(tab, trimmed)
            }.orEmpty()
            val elapsed = SystemClock.elapsedRealtime() - startedAt
            if (generation != searchGeneration ||
                _uiState.value.query.trim() != trimmed ||
                _uiState.value.tab != tab
            ) return@launch
            val current = _uiState.value
            if (current.resultsQuery == trimmed && current.resultsEnriched) return@launch
            if (fast.isNotEmpty()) {
                _uiState.update {
                    it.copy(
                        status = SearchStatus.RESULTS,
                        results = fast,
                        resultsQuery = trimmed,
                        resultsEnriched = false,
                    )
                }
                FlightRecorder.recordResponse(
                    action = "search.fast",
                    detail = "tab=${tab.name} q='${trimmed.take(60)}' top=${describeTop(fast)}",
                    result = "results:${fast.size}",
                    durationMs = elapsed,
                )
            }
        }
        triggerSearch(trimmed, saveToHistory = true, generation = generation)
    }

    private fun cancelSearchRequests() {
        searchGeneration++
        debounceJob?.cancel()
        suggestionsJob?.cancel()
        fastSearchJob?.cancel()
        searchJob?.cancel()
    }

    /** Stop in-flight work when the search screen leaves the composition. */
    fun cancelInFlight() {
        cancelSearchRequests()
        musicPlayer.cancelSearchResultWarm()
    }

    private fun triggerSearch(
        query: String,
        saveToHistory: Boolean,
        generation: Int = searchGeneration,
    ) {
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            runSearch(query, saveToHistory, generation)
        }
    }

    fun removeRecentSearch(query: String) {
        historyRepository.remove(query)
    }

    fun clearRecentSearches() {
        historyRepository.clear()
    }

    fun dismissSuggestions() {
        _uiState.update { it.copy(isShowingSuggestions = false) }
    }

    /**
     * Queues a search result, resolving a playable YouTube/Audius identity first
     * when the row came from Spotify/Deezer/Apple without a [SearchResultItem.videoId].
     */
    fun queueResult(item: SearchResultItem) {
        val tab = item.effectiveTab(_uiState.value.tab)
        if (item.entityId?.startsWith("offline_playlist:") == true) return
        val isPodcast = tab == SearchTab.PODCASTS
        if (tab == SearchTab.TRACKS &&
            item.videoId.isNullOrBlank() &&
            item.streamUrl.isNullOrBlank() &&
            item.url.isBlank()
        ) {
            viewModelScope.launch {
                val resolved = repository.resolvePlayable(item)
                musicPlayer.addToQueue(resolved.toPlayableTrack(podcast = false))
            }
        } else {
            musicPlayer.addToQueue(item.toPlayableTrack(podcast = isPodcast))
        }
    }

    fun playResult(item: SearchResultItem) {
        // Once a result is chosen, stop the remaining provider fan-out. It
        // otherwise keeps using the same connection while playback resolves.
        cancelSearchRequests()
        playResolveJob?.cancel()
        searchQueueJob?.cancel()
        val tab = item.effectiveTab(_uiState.value.tab)
        when (tab) {
            SearchTab.TRACKS -> {
                // Start immediately when the row already has a stream identity.
                // Spotify/Deezer/Apple rows carry no videoId, so resolve one
                // first instead of failing with "No playable match found".
                if (item.videoId.isNullOrBlank() && item.streamUrl.isNullOrBlank() && item.url.isBlank()) {
                    playResolveJob?.cancel()
                    playResolveJob = viewModelScope.launch {
                        val resolved = repository.resolvePlayable(item)
                        musicPlayer.play(
                            resolved.toPlayableTrack(),
                            sourceLabel = "Search",
                            startRadio = true,
                        )
                    }
                } else {
                    val selected = item.toPlayableTrack()
                    musicPlayer.play(selected, sourceLabel = "Search", startRadio = true)
                }
            }
            SearchTab.LOCAL -> {
                val id = item.entityId
                if (id != null && id.startsWith("offline_playlist:")) {
                    val plId = id.removePrefix("offline_playlist:")
                    viewModelScope.launch {
                        val tracks = repository.localTracksForOfflinePlaylist(plId)
                        if (tracks.isNotEmpty()) {
                            musicPlayer.playQueue(
                                tracks = tracks.map { t ->
                                    PlayableTrack(
                                        title = t.name,
                                        artist = t.artist,
                                        album = t.album,
                                        artworkUrl = t.artworkUrl,
                                        playbackUrl = t.url,
                                        playbackMimeType = LocalAudioFormats.mimeFor(t.url),
                                        durationMs = t.durationMs,
                                        trackNumber = t.trackNumber,
                                    )
                                },
                                startIndex = 0,
                                sourceLabel = item.name,
                                enableRadioContinuation = false,
                            )
                        }
                    }
                } else {
                    val localItems = _uiState.value.results.filter { isLocalAudioPath(it.url) }
                    val targetIdx = localItems.indexOfFirst { it.url == item.url }.coerceAtLeast(0)
                    val queue = if (localItems.isNotEmpty()) localItems else listOf(item)
                    musicPlayer.playQueue(
                        tracks = queue.map { it.toPlayableTrack() },
                        startIndex = targetIdx,
                        sourceLabel = "Local Search",
                        enableRadioContinuation = false,
                    )
                }
            }
            SearchTab.ARTISTS, SearchTab.ALBUMS -> viewModelScope.launch {
                val tracks = runCatching { repository.songsFor(item) }.getOrDefault(emptyList())
                if (tracks.isNotEmpty()) {
                    musicPlayer.playQueue(tracks.map { track ->
                        PlayableTrack(
                            title = track.title,
                            artist = track.artist.takeUnless { it == "Unknown artist" } ?: item.artist ?: item.name,
                            album = track.album ?: if (tab == SearchTab.ALBUMS) item.name else null,
                            artworkUrl = track.artworkUrl ?: item.artworkUrl,
                            videoId = track.videoId,
                            durationMs = track.durationSeconds?.takeIf { it > 0 }?.times(1_000L),
                        )
                    }, sourceLabel = "Search")
                }
            }
            SearchTab.PODCASTS -> {
                val selected = item.toPlayableTrack(podcast = true)
                musicPlayer.playPodcastQueue(listOf(selected), startIndex = 0, sourceLabel = "Search")
            }
            SearchTab.PLAYLISTS, SearchTab.USERS -> Unit
            SearchTab.ALL -> Unit
        }
    }

    private suspend fun runSearch(query: String, saveToHistory: Boolean, generation: Int) {
        val tab = _uiState.value.tab
        if (generation != searchGeneration) return
        val startedAt = SystemClock.elapsedRealtime()
        // When the fast pass already painted songs, keep them visible while
        // the remaining providers finish. A spinner replacing live results
        // was the "search looks stuck" symptom.
        _uiState.update {
            if (it.results.isEmpty()) it.copy(status = SearchStatus.LOADING) else it
        }
        if (saveToHistory) {
            historyRepository.add(query)
        }
        try {
            val results = repository.search(tab, query)
            if (generation != searchGeneration ||
                _uiState.value.query.trim() != query.trim() ||
                _uiState.value.tab != tab
            ) return
            val current = _uiState.value.results
            // A transient provider failure must not blank out good fast
            // results for the same query. Results left over from a different
            // query are stale and must go.
            val keepCurrent = results.isEmpty() &&
                current.isNotEmpty() &&
                _uiState.value.resultsQuery.trim() == query.trim()
            val finalResults = if (keepCurrent) current else results
            _uiState.update {
                it.copy(
                    status = if (finalResults.isEmpty()) SearchStatus.EMPTY else SearchStatus.RESULTS,
                    results = finalResults,
                    resultsQuery = if (finalResults.isEmpty()) "" else query.trim(),
                    resultsEnriched = finalResults.isNotEmpty() && !keepCurrent,
                )
            }
            // Log both the intent and the verified outcome: what we searched
            // for, which tab, how many rows came back, and the first few rows
            // (so a wrong-song top hit can be diagnosed from the bundle).
            FlightRecorder.recordOutcome(
                category = FlightRecorder.CAT_APP_RESPONSE,
                action = "search.done",
                expected = "ranked ${tab.name.lowercase()} results for '${query.take(60)}'",
                actual = if (finalResults.isEmpty()) {
                    "0 results"
                } else {
                    "${finalResults.size} results; top=${describeTop(finalResults)}"
                },
                detail = "tab=${tab.name} saved=${saveToHistory} keptPrevious=${keepCurrent && results.isEmpty()}",
                result = if (finalResults.isEmpty()) "empty" else "ok",
                durationMs = SystemClock.elapsedRealtime() - startedAt,
            )
            if (tab == SearchTab.TRACKS || tab == SearchTab.ALL) {
                // Warm only the first few visible songs, after the results have
                // settled. Warming every row on every debounce competed with
                // playback resolve and held several stream metadata trees.
                musicPlayer.warmLikelyPlays(
                    finalResults
                        .asSequence()
                        .filter { item -> item.resultType == null || item.resultType == SearchResultType.TRACK }
                        .take(3)
                        .map { it.toPlayableTrack() }
                        .toList(),
                )
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (generation != searchGeneration ||
                _uiState.value.query.trim() != query.trim() ||
                _uiState.value.tab != tab
            ) return
            AppLog.w("Search", "Search failed tab=${tab.name} q='${query.take(80)}' gen=$generation", e)
            FlightRecorder.recordOutcome(
                category = FlightRecorder.CAT_APP_RESPONSE,
                action = "search.done",
                expected = "ranked ${tab.name.lowercase()} results for '${query.take(60)}'",
                actual = "exception ${e.javaClass.simpleName}: ${e.message.orEmpty().take(100)}",
                result = "err:${e.javaClass.simpleName}",
                durationMs = SystemClock.elapsedRealtime() - startedAt,
            )
            if (_uiState.value.results.isEmpty()) {
                _uiState.update { it.copy(status = SearchStatus.EMPTY) }
            }
        }
    }

    private fun describeTop(items: List<SearchResultItem>, limit: Int = 3): String =
        items.take(limit).joinToString(" | ") { item ->
            val type = item.resultType?.name?.lowercase() ?: "row"
            "$type:${item.name.take(30)}${if (item.artist.isNullOrBlank()) "" else " - ${item.artist.take(24)}"}"
        }

    fun clearQuery() {
        searchGeneration++
        musicPlayer.cancelSearchResultWarm()
        debounceJob?.cancel()
        suggestionsJob?.cancel()
        fastSearchJob?.cancel()
        searchJob?.cancel()
        _uiState.update {
            it.copy(
                query = "",
                status = SearchStatus.IDLE,
                results = emptyList(),
                resultsQuery = "",
                resultsEnriched = false,
                suggestions = emptyList(),
                isShowingSuggestions = false,
            )
        }
    }

    private companion object {
        /** Upper bound for the lightweight first-paint pass. */
        const val FAST_SEARCH_TIMEOUT_MS = 2_500L
    }
}

/** Taps, menus and warm-ups keep the same recording rather than resolving its title again. */
internal fun SearchResultItem.toPlayableTrack(podcast: Boolean = false): PlayableTrack {
    val isLocal = isLocalAudioPath(url)
    val directRemote = streamUrl?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
    return PlayableTrack(
        title = name,
        artist = artist.orEmpty().ifBlank { if (podcast) "Podcast" else "" },
        album = if (podcast) null else subtitle,
        artworkUrl = artworkUrl,
        videoId = videoId,
        playbackUrl = when {
            isLocal -> url
            directRemote != null -> directRemote
            else -> null
        },
        playbackMimeType = when {
            isLocal -> LocalAudioFormats.mimeFor(url)
            directRemote != null -> "audio/mpeg"
            else -> null
        },
        durationMs = durationMs,
        trackNumber = trackNumber,
        mediaType = if (podcast) MediaType.PODCAST_EPISODE else MediaType.SONG,
        showId = if (podcast) showId else null,
    )
}
