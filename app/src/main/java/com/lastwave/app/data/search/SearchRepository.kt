package com.lastwave.app.data.search

import com.lastwave.app.data.artwork.awaitSuccessfulBodyOrNull
import androidx.compose.runtime.Immutable
import com.lastwave.app.data.generate.GenerateJson
import com.lastwave.app.data.generate.GeneratedTrack
import com.lastwave.app.data.generate.LocalAudioFormats
import com.lastwave.app.data.local.db.DownloadedTrackDao
import com.lastwave.app.data.localmusic.LocalOfflineRepository
import com.lastwave.app.data.lyrics.GeniusLyricsApi
import com.lastwave.app.data.lyrics.MusixmatchLyricsApi
import com.lastwave.app.data.playlist.PlaylistRepository
import com.lastwave.app.data.local.SessionPreferences
import com.lastwave.app.data.local.awaitLoadedSession
import com.lastwave.app.data.music.InnerTubeMusicApi
import com.lastwave.app.data.music.AudiusApi
import com.lastwave.app.data.music.TextMatch
import com.lastwave.app.data.music.YouTubeMusicTrack
import com.lastwave.app.data.network.LastFmApiService
import com.lastwave.app.data.repository.RelatedGraphRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import com.lastwave.app.data.music.YOUTUBE_WEB_USER_AGENT
import com.lastwave.app.ui.feed.FeedPlaylistDetailViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

private val WHITESPACE_SPLIT = Regex("\\s+")

enum class SearchTab { ALL, TRACKS, LOCAL, PODCASTS, ARTISTS, ALBUMS, PLAYLISTS, USERS }

enum class SearchResultType { TRACK, LOCAL, PODCAST, ARTIST, ALBUM, PLAYLIST, USER }

@Immutable
data class SearchResultItem(
    val name: String,
    val artist: String? = null,
    val url: String = "",
    val listeners: String? = null,
    val artworkUrl: String? = null,
    val subtitle: String? = null,
    val videoId: String? = null,
    val entityId: String? = null,
    val durationMs: Long? = null,
    val showId: String? = null,
    val trackNumber: Int? = null,
    val matchedLyricSnippet: String? = null,
    val resultType: SearchResultType? = null,
    /** A directly playable remote audio URL (Audius and similar sources). */
    val streamUrl: String? = null,
)

private fun SearchTab.resultType(): SearchResultType? = when (this) {
    SearchTab.ALL -> null
    SearchTab.TRACKS -> SearchResultType.TRACK
    SearchTab.LOCAL -> SearchResultType.LOCAL
    SearchTab.PODCASTS -> SearchResultType.PODCAST
    SearchTab.ARTISTS -> SearchResultType.ARTIST
    SearchTab.ALBUMS -> SearchResultType.ALBUM
    SearchTab.PLAYLISTS -> SearchResultType.PLAYLIST
    SearchTab.USERS -> SearchResultType.USER
}

internal fun SearchResultItem.effectiveTab(fallback: SearchTab): SearchTab = when (resultType) {
    SearchResultType.TRACK -> SearchTab.TRACKS
    SearchResultType.LOCAL -> SearchTab.LOCAL
    SearchResultType.PODCAST -> SearchTab.PODCASTS
    SearchResultType.ARTIST -> SearchTab.ARTISTS
    SearchResultType.ALBUM -> SearchTab.ALBUMS
    SearchResultType.PLAYLIST -> SearchTab.PLAYLISTS
    SearchResultType.USER -> SearchTab.USERS
    null -> fallback.takeUnless { it == SearchTab.ALL } ?: SearchTab.TRACKS
}

/**
 * Account-free YouTube Music search for songs, artists, albums and playlists,
 * Spotify-style fuzzy lyrics matching (Genius + Musixmatch + offline lyrics + YT lyrics),
 * plus instant offline search across indexed device audio and offline playlists.
 */
@Singleton
class SearchRepository @Inject constructor(
    private val api: LastFmApiService,
    private val sessionPreferences: SessionPreferences,
    private val innerTube: InnerTubeMusicApi,
    private val relatedGraph: RelatedGraphRepository,
    private val http: OkHttpClient,
    private val playlistRepository: PlaylistRepository,
    private val localOfflineRepository: LocalOfflineRepository,
    private val multiSourceSearch: MultiSourceCatalogSearch,
    private val geniusLyricsApi: GeniusLyricsApi,
    private val musixmatchLyricsApi: MusixmatchLyricsApi,
    private val downloadedTrackDao: DownloadedTrackDao,
    private val songPlayStatsDao: com.lastwave.app.data.local.db.SongPlayStatsDao,
    private val searchHistoryRepository: SearchHistoryRepository,
    private val audiusApi: AudiusApi,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val searchCache = object : LinkedHashMap<String, List<SearchResultItem>>(80, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<SearchResultItem>>?): Boolean {
            return size > 80
        }
    }
    private val cacheLock = Any()
    private val personalizationLock = Any()

    private data class LocalSearchEntry(
        val track: GeneratedTrack,
        val haystack: String,
        val nameLower: String,
        val artistLower: String,
        val artworkUrl: String?,
    )

    @Volatile private var localIndexSource: List<GeneratedTrack>? = null
    @Volatile private var localIndexEntries: List<LocalSearchEntry> = emptyList()

    private fun localSearchEntries(tracks: List<GeneratedTrack>): List<LocalSearchEntry> {
        if (localIndexSource === tracks) return localIndexEntries
        val built = tracks.map { track ->
            val nameLower = track.name.lowercase()
            val artistLower = track.artist.lowercase()
            val haystack = buildString {
                append(nameLower).append(' ')
                append(artistLower).append(' ')
                append(track.album.orEmpty().lowercase()).append(' ')
                append(track.albumArtist.orEmpty().lowercase())
            }
            LocalSearchEntry(track, haystack, nameLower, artistLower, track.artworkUrl)
        }
        localIndexSource = tracks
        localIndexEntries = built
        return built
    }

    suspend fun getSuggestions(query: String): List<String> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return@withContext emptyList()
        val urls = listOf(
            "https://suggestqueries.google.com/complete/search?client=firefox&ds=yt&q=${URLEncoder.encode(trimmed, "UTF-8")}",
            "https://suggestqueries-clients6.youtube.com/complete/search?client=firefox&ds=yt&q=${URLEncoder.encode(trimmed, "UTF-8")}",
        )
        for (url in urls) {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", YOUTUBE_WEB_USER_AGENT)
                .build()
            // Cancellable: each keystroke cancels the previous lookup, and a blocking
            // execute() kept that request running (and then tried the next endpoint).
            val body = http.newCall(request).awaitSuccessfulBodyOrNull() ?: continue
            val parsed = runCatching {
                ((json.parseToJsonElement(body) as? JsonArray)?.getOrNull(1) as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.content }
            }.getOrNull()
            if (!parsed.isNullOrEmpty()) {
                return@withContext (personalizedSuggestionTerms(trimmed) + parsed)
                    .distinctBy { it.lowercase() }
                    .take(10)
            }
        }
        personalizedSuggestionTerms(trimmed)
    }

    /**
     * The first, tiny search used while the user is still typing. It asks only
     * YouTube Music (one request) and the on-device index, so results appear
     * immediately instead of waiting for Spotify/Deezer/lyrics enrichment.
     */
    suspend fun searchFast(tab: SearchTab, query: String): List<SearchResultItem> {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return emptyList()
        if (tab != SearchTab.LOCAL) {
            val cacheKey = "${tab.name}:${trimmed.lowercase()}"
            synchronized(cacheLock) {
                searchCache[cacheKey]?.let { return it }
            }
        }
        // Typing-speed pass: only the single YouTube songs query + local index.
        // Artists/albums and catalog providers arrive with the settled full search
        // so each keystroke no longer fires 7+ overlapping network requests and
        // their JSON parsing/normalisation churn.
        return withContext(Dispatchers.Default) {
            when (tab) {
                SearchTab.ALL -> coroutineScope {
                    val ytSongsDeferred = async {
                        providerOrNull { innerTube.searchSongs(trimmed, limit = 16) }
                            .orEmpty()
                            .map { it.toSearchItem() }
                    }
                    val localDeferred = async {
                        providerOrNull { searchLocal(trimmed) }.orEmpty()
                            .asSequence()
                            .filter { it.url.isNotBlank() }
                            .take(8)
                            .map { it.copy(resultType = SearchResultType.LOCAL) }
                            .toList()
                    }
                    personalize(
                        composeAllResults(
                            query = trimmed,
                            tracks = ytSongsDeferred.await(),
                            local = localDeferred.await(),
                            artists = emptyList(),
                            albums = emptyList(),
                            playlists = emptyList(),
                            podcasts = emptyList(),
                        ),
                        trimmed,
                    )
                }
                SearchTab.TRACKS -> coroutineScope {
                    val ytDeferred = async {
                        providerOrNull { innerTube.searchSongs(trimmed, limit = 40) }.orEmpty()
                    }
                    val localDeferred = async {
                        providerOrNull { searchLocal(trimmed) }.orEmpty()
                    }
                    val out = LinkedHashMap<String, SearchResultItem>()
                    fun add(item: SearchResultItem) {
                        val key = "${item.resultType}:${TextMatch.normalize(item.name)}|" +
                            TextMatch.normalize(item.artist.orEmpty())
                        if (item.name.isNotBlank()) out.putIfAbsent(key, item)
                    }
                    ytDeferred.await().forEach { add(it.toSearchItem()) }
                    localDeferred.await()
                        .asSequence()
                        .filter { it.url.isNotBlank() }
                        .take(12)
                        .map { it.copy(resultType = SearchResultType.LOCAL) }
                        .forEach(::add)
                    personalize(out.values.toList(), trimmed)
                }
                SearchTab.LOCAL -> providerOrNull { searchLocal(trimmed) }.orEmpty()
                    .map { it.copy(resultType = SearchResultType.LOCAL) }
                    .take(40)
                else -> emptyList()
            }
        }
    }

    /**
     * Catalog results from Spotify/Deezer/Apple have no YouTube identity.
     * Resolve one before playback so tapping it does not fail with
     * "No playable match found" when a perfectly good YouTube upload exists.
     */
    suspend fun resolvePlayable(item: SearchResultItem): SearchResultItem {
        if (!item.videoId.isNullOrBlank() || !item.streamUrl.isNullOrBlank() || item.url.isNotBlank()) return item
        if (item.name.isBlank()) return item
        val match = providerOrNull {
            innerTube.findBestMatchOrNull(
                title = item.name,
                artist = item.artist.orEmpty(),
                prefetchStreams = true,
                expectedDurationMs = item.durationMs,
            )
        }
        if (match != null) {
            return item.copy(
                videoId = match.videoId,
                entityId = match.videoId,
                artworkUrl = item.artworkUrl ?: match.artworkUrl,
                subtitle = item.subtitle ?: match.album,
                durationMs = item.durationMs ?: match.durationSeconds?.takeIf { it > 0 }?.times(1_000L),
                resultType = SearchResultType.TRACK,
            )
        }
        // No YouTube identity: Audius serves a complete stream and needs no
        // video match. Better than surfacing "No playable match found".
        val audius = providerOrNull {
            withTimeoutOrNull(4_000L) {
                audiusApi.findBest(item.name, item.artist.orEmpty(), item.durationMs)
            }
        }
        return if (audius != null) {
            item.copy(
                entityId = "audius:${audius.id}",
                streamUrl = audius.streamUrl,
                artworkUrl = item.artworkUrl ?: audius.artworkUrl,
                subtitle = item.subtitle ?: audius.album ?: "Audius",
                durationMs = item.durationMs ?: audius.durationMs,
                resultType = SearchResultType.TRACK,
            )
        } else {
            item
        }
    }

    suspend fun search(tab: SearchTab, query: String): List<SearchResultItem> {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return emptyList()
        val cacheKey = "${tab.name}:${trimmed.lowercase()}"
        if (tab != SearchTab.LOCAL) {
            synchronized(cacheLock) {
                searchCache[cacheKey]?.let { return it }
            }
        }

        return withContext(Dispatchers.Default) {
        val rawResults = when (tab) {
            SearchTab.ALL -> searchAll(trimmed)
            SearchTab.TRACKS -> coroutineScope {
                val queryWords = trimmed.split(WHITESPACE_SPLIT).filter { it.length >= 2 }
                val eagerLyrics = queryWords.size >= 3 || trimmed.length >= 16

                val ytDeferred = async {
                    providerOrNull { innerTube.searchSongs(trimmed, limit = 40) }
                        .orEmpty()
                        .map { it.toSearchItem() }
                }
                val spotifyDeferred = async {
                    providerOrNull { multiSourceSearch.searchSpotifyTracks(trimmed, limit = 20) }.orEmpty()
                }
                val deezerDeferred = async {
                    providerOrNull { multiSourceSearch.searchDeezerTracks(trimmed, limit = 20) }.orEmpty()
                }
                val audiusDeferred = async {
                    providerOrNull {
                        withTimeoutOrNull(1_800L) { audiusApi.search(trimmed, "", limit = 8) }
                            .orEmpty()
                            .map { track ->
                                SearchResultItem(
                                    name = track.title,
                                    artist = track.artist,
                                    artworkUrl = track.artworkUrl,
                                    subtitle = track.album ?: "Audius",
                                    entityId = "audius:${track.id}",
                                    durationMs = track.durationMs,
                                    streamUrl = track.streamUrl,
                                )
                            }
                    }.orEmpty()
                }
                val localDeferred = async {
                    providerOrNull { searchLocal(trimmed) }.orEmpty()
                        .filter { it.url.isNotBlank() }
                        .take(24)
                }
                val eagerLyricsDeferred = if (eagerLyrics) {
                    async {
                        withTimeoutOrNull(2_800L) { searchByLyrics(trimmed, includeYoutubeFallback = false) }
                            .orEmpty()
                    }
                } else null

                val ytTracks = ytDeferred.await()
                val spTracks = spotifyDeferred.await()
                val dzTracks = deezerDeferred.await()
                val audiusTracks = audiusDeferred.await()
                val onDevice = localDeferred.await()

                val regular = ArrayList<SearchResultItem>(64)
                val regularByKey = LinkedHashMap<String, SearchResultItem>(64)
                fun addRegular(list: List<SearchResultItem>) {
                    for (item in list) {
                        val normKey = "${TextMatch.normalize(item.name)}|${TextMatch.normalize(item.artist.orEmpty())}"
                        val rawKey = "${item.name.trim().lowercase()}|${item.artist.orEmpty().trim().lowercase()}"
                        val key = normKey.takeIf { it != "|" } ?: rawKey
                        if (key == "|") continue
                        val existing = regularByKey[key]
                        if (existing == null) {
                            regularByKey[key] = item
                        } else if (existing.videoId.isNullOrBlank() && !item.videoId.isNullOrBlank()) {
                            // Prefer playable YouTube videoId while preserving richer artwork/subtitle if needed.
                            regularByKey[key] = existing.copy(
                                videoId = item.videoId,
                                entityId = existing.entityId ?: item.entityId,
                                artworkUrl = existing.artworkUrl ?: item.artworkUrl,
                                durationMs = existing.durationMs ?: item.durationMs,
                            )
                        }
                    }
                }
                addRegular(ytTracks)
                addRegular(spTracks)
                addRegular(dzTracks)
                addRegular(audiusTracks)
                addRegular(onDevice)
                regular += rankTrackSearchResults(trimmed, regularByKey.values.toList())

                val strongRegularMatch = hasStrongTitleOrArtistMatch(trimmed, regular.take(6))
                val lyricMatches = if (eagerLyricsDeferred != null) {
                    val initial = eagerLyricsDeferred.await()
                    if (!strongRegularMatch && initial.isEmpty()) {
                        withTimeoutOrNull(2_500L) { searchByLyrics(trimmed, includeYoutubeFallback = true) }.orEmpty()
                    } else if (!strongRegularMatch && initial.size < 3) {
                        val ytLyrics = withTimeoutOrNull(1_800L) { searchYoutubeByLyrics(trimmed) }.orEmpty()
                        (initial + ytLyrics).distinctBy {
                            "${it.name.trim().lowercase()}|${it.artist.orEmpty().trim().lowercase()}"
                        }
                    } else {
                        initial
                    }
                } else if (!strongRegularMatch && queryWords.size >= 2) {
                    withTimeoutOrNull(2_500L) { searchByLyrics(trimmed, includeYoutubeFallback = true) }.orEmpty()
                } else {
                    emptyList()
                }

                // Annotate any regular playable hit that was ALSO confirmed by lyrics search,
                // and promote lyrics matches to the top when no song title/artist really matched!
                val lyricSnippetByKey = HashMap<String, String>()
                for (lm in lyricMatches) {
                    val key = "${lm.name.trim().lowercase()}|${lm.artist.orEmpty().trim().lowercase()}"
                    lyricSnippetByKey.putIfAbsent(key, lm.matchedLyricSnippet ?: "Matched by lyrics")
                }
                val enrichedRegular = regular.map { item ->
                    val key = "${item.name.trim().lowercase()}|${item.artist.orEmpty().trim().lowercase()}"
                    val snippet = lyricSnippetByKey[key]
                    if (snippet != null && item.matchedLyricSnippet == null) {
                        item.copy(matchedLyricSnippet = snippet)
                    } else item
                }
                val regularLookupByKey = enrichedRegular.associateBy {
                    "${it.name.trim().lowercase()}|${it.artist.orEmpty().trim().lowercase()}"
                }
                val resolvedLyricMatches = lyricMatches.map { lm ->
                    val key = "${lm.name.trim().lowercase()}|${lm.artist.orEmpty().trim().lowercase()}"
                    val playable = regularLookupByKey[key]
                    if (playable != null) {
                        playable.copy(matchedLyricSnippet = lm.matchedLyricSnippet ?: playable.matchedLyricSnippet ?: "Matched by lyrics")
                    } else {
                        lm
                    }
                }

                val seen = HashSet<String>()
                val merged = ArrayList<SearchResultItem>(70)
                fun addUnique(list: List<SearchResultItem>) {
                    for (item in list) {
                        val key = "${item.name.trim().lowercase()}|${item.artist.orEmpty().trim().lowercase()}"
                        if (key != "|" && seen.add(key)) merged += item
                    }
                }
                if (!strongRegularMatch && resolvedLyricMatches.isNotEmpty()) {
                    // User typed lyrics rather than a matching title/artist -> show lyric hits first!
                    addUnique(resolvedLyricMatches)
                    addUnique(enrichedRegular)
                } else {
                    addUnique(enrichedRegular)
                    addUnique(resolvedLyricMatches)
                }
                merged.take(70)
            }
            SearchTab.LOCAL -> searchLocal(trimmed)
            SearchTab.ARTISTS -> coroutineScope {
                val ytDeferred = async {
                    providerOrNull { innerTube.searchArtists(trimmed, limit = 30) }
                        .orEmpty()
                        .map { artist ->
                            SearchResultItem(
                                name = artist.name,
                                artworkUrl = artist.artworkUrl,
                                subtitle = artist.subtitle?.takeIf { it.isNotBlank() } ?: "Artist • YouTube Music",
                                entityId = artist.browseId,
                            )
                        }
                }
                val spotifyDeferred = async {
                    providerOrNull { multiSourceSearch.searchSpotifyArtists(trimmed, limit = 15) }.orEmpty()
                }
                val deezerDeferred = async {
                    providerOrNull { multiSourceSearch.searchDeezerArtists(trimmed, limit = 15) }.orEmpty()
                }
                MultiSourceCatalogSearch.interleaveDistinct(
                    lists = listOf(ytDeferred.await(), spotifyDeferred.await(), deezerDeferred.await()),
                    limit = 45,
                    keyOf = { it.name },
                )
            }
            SearchTab.ALBUMS -> coroutineScope {
                val ytDeferred = async {
                    providerOrNull {
                        val albums = innerTube.searchAlbums(trimmed, limit = 30)
                        val finalAlbums = if (albums.isEmpty() && !trimmed.lowercase().contains("album")) {
                            innerTube.searchAlbums("$trimmed album", limit = 30)
                        } else albums
                        finalAlbums.map { album ->
                            SearchResultItem(
                                name = album.name,
                                artist = album.artist,
                                artworkUrl = album.artworkUrl,
                                subtitle = album.subtitle?.takeIf { it.isNotBlank() } ?: "Album • YouTube Music",
                                entityId = album.browseId,
                            )
                        }
                    }.orEmpty()
                }
                val spotifyDeferred = async {
                    providerOrNull { multiSourceSearch.searchSpotifyAlbums(trimmed, limit = 15) }.orEmpty()
                }
                val deezerDeferred = async {
                    providerOrNull { multiSourceSearch.searchDeezerAlbums(trimmed, limit = 20) }.orEmpty()
                }
                val itunesDeferred = async {
                    providerOrNull { multiSourceSearch.searchItunesAlbums(trimmed, limit = 15) }.orEmpty()
                }
                MultiSourceCatalogSearch.interleaveDistinct(
                    lists = listOf(ytDeferred.await(), spotifyDeferred.await(), deezerDeferred.await(), itunesDeferred.await()),
                    limit = 55,
                    keyOf = { "${it.name}|${it.artist.orEmpty()}" },
                )
            }
            SearchTab.PLAYLISTS -> coroutineScope {
                val ytDeferred = async {
                    providerOrNull { innerTube.searchPlaylists(trimmed, limit = 50) }
                        .orEmpty()
                        .map { playlist ->
                            val sub = listOfNotNull(
                                "YouTube Music",
                                playlist.author?.takeIf(String::isNotBlank),
                                playlist.trackCountText?.takeIf(String::isNotBlank),
                            ).joinToString(" • ")
                            SearchResultItem(
                                name = playlist.title,
                                artist = playlist.author,
                                artworkUrl = playlist.artworkUrl,
                                subtitle = sub,
                                entityId = playlist.id,
                            )
                        }
                }
                val spotifyDeferred = async {
                    providerOrNull { multiSourceSearch.searchSpotifyPlaylists(trimmed, limit = 25) }.orEmpty()
                }
                val deezerDeferred = async {
                    providerOrNull { multiSourceSearch.searchDeezerPlaylists(trimmed, limit = 25) }.orEmpty()
                }

                val merged = MultiSourceCatalogSearch.interleaveDistinct(
                    lists = listOf(ytDeferred.await(), spotifyDeferred.await(), deezerDeferred.await()),
                    limit = 80,
                    keyOf = { item ->
                        item.entityId?.takeIf { it.isNotBlank() } ?: "${item.name}|${item.artist.orEmpty()}"
                    },
                )
                // Prime instant header metadata so clicking ANY search playlist renders title & cover at 0ms!
                merged.forEach { item ->
                    val id = item.entityId?.takeIf { it.isNotBlank() } ?: return@forEach
                    FeedPlaylistDetailViewModel.primeMetadataHint(
                        playlistId = id,
                        title = item.name,
                        author = item.subtitle ?: item.artist,
                        artworkUrl = item.artworkUrl,
                    )
                }
                merged
            }
            SearchTab.PODCASTS -> innerTube.searchPodcasts(trimmed).map { episode ->
                SearchResultItem(
                    name = episode.title,
                    artist = episode.showTitle ?: "Podcast",
                    artworkUrl = episode.artworkUrl,
                    subtitle = listOfNotNull(episode.showTitle, episode.publishedLabel)
                        .filter(String::isNotBlank)
                        .joinToString(" • ")
                        .ifBlank { "Podcast" },
                    videoId = episode.videoId,
                    entityId = episode.videoId,
                    durationMs = episode.durationMs,
                    showId = episode.showId,
                )
            }
            // No shared key: user search needs a personal key, otherwise empty.
            SearchTab.USERS -> {
                val key = sessionPreferences.awaitLoadedSession().apiKey
                if (key.isBlank()) emptyList() else lookupUser(key, trimmed)
            }
        }.filter { it.name.isNotBlank() }
            .map { item ->
                if (item.resultType != null) item else item.copy(resultType = tab.resultType())
            }

        val results = if (tab == SearchTab.TRACKS) personalize(rawResults, trimmed) else rawResults
        if (tab != SearchTab.LOCAL && results.isNotEmpty()) {
            synchronized(cacheLock) {
                searchCache[cacheKey] = results
            }
        }
        results
        }
    }

    private fun YouTubeMusicTrack.toSearchItem(): SearchResultItem = SearchResultItem(
        name = title,
        artist = artist,
        artworkUrl = artworkUrl,
        subtitle = album,
        videoId = videoId,
        entityId = videoId,
        durationMs = durationSeconds?.takeIf { it > 0 }?.times(1_000L),
        resultType = SearchResultType.TRACK,
    )

    /**
     * A failed provider returns nothing; cancellation always propagates.
     * The failure is recorded (class, message and the originating provider
     * frame) instead of being indistinguishable from "no results".
     */
    private suspend fun <T> providerOrNull(block: suspend () -> T): T? = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        val frame = error.stackTrace.firstOrNull {
            it.className.startsWith("com.lastwave.app.data.")
        }
        val where = frame?.let {
            it.className.substringAfterLast('.') + "." + it.methodName + ":" + it.lineNumber
        } ?: error.stackTrace.firstOrNull()?.let {
            it.className.substringAfterLast('.') + "." + it.methodName
        }.orEmpty()
        com.lastwave.app.diagnostics.FlightRecorder.recordResponse(
            action = "search.provider",
            detail = "$where ${error.javaClass.simpleName}: ${error.message.orEmpty().take(140)}",
            result = "unavailable",
        )
        null
    }

    /**
     * Default mixed search: songs, local files, artists, albums and playlists
     * all answer the same query. Results are filtered only by relevance, not
     * by a tab the user never chose.
     */
    private suspend fun searchAll(query: String): List<SearchResultItem> = coroutineScope {
        // The ALL tab is the default. The fast pass (searchFast) already paints
        // YouTube + local results while typing; once typing settles this full
        // pass adds Spotify/Deezer catalog tracks (so versions YouTube's search
        // buries are still found), merges them by normalized title+artist, keeps
        // the playable YouTube row, and falls back to lyrics when nothing
        // strongly matches the title/artist. Catalog calls are time-boxed so a
        // slow provider cannot hold the settled results hostage.
        val songsDeferred = async {
            providerOrNull { innerTube.searchSongs(query, limit = 16) }
                .orEmpty()
                .map { it.toSearchItem() }
        }
        val spotifyDeferred = async {
            withTimeoutOrNull(3_500L) {
                providerOrNull { multiSourceSearch.searchSpotifyTracks(query, limit = 12) }.orEmpty()
            }.orEmpty()
        }
        val deezerDeferred = async {
            withTimeoutOrNull(3_500L) {
                providerOrNull { multiSourceSearch.searchDeezerTracks(query, limit = 12) }.orEmpty()
            }.orEmpty()
        }
        val artistsDeferred = async {
            providerOrNull { innerTube.searchArtists(query, limit = 3) }
                .orEmpty()
                .map { artist ->
                    SearchResultItem(
                        name = artist.name,
                        artworkUrl = artist.artworkUrl,
                        subtitle = artist.subtitle?.takeIf { it.isNotBlank() } ?: "Artist",
                        entityId = artist.browseId,
                        resultType = SearchResultType.ARTIST,
                    )
                }
        }
        val albumsDeferred = async {
            providerOrNull { innerTube.searchAlbums(query, limit = 4) }
                .orEmpty()
                .map { album ->
                    SearchResultItem(
                        name = album.name,
                        artist = album.artist,
                        artworkUrl = album.artworkUrl,
                        subtitle = album.subtitle?.takeIf { it.isNotBlank() } ?: "Album",
                        entityId = album.browseId,
                        resultType = SearchResultType.ALBUM,
                    )
                }
        }
        val localDeferred = async { providerOrNull { searchLocal(query) }.orEmpty() }

        val mergedByKey = LinkedHashMap<String, SearchResultItem>(64)
        fun mergeIntoRegular(list: List<SearchResultItem>) {
            for (item in list) {
                if (item.name.isBlank()) continue
                val key = "${searchNormalize(item.name)}|${searchNormalize(item.artist.orEmpty())}"
                if (key == "|") continue
                val existing = mergedByKey[key]
                if (existing == null) {
                    mergedByKey[key] = item
                } else if (existing.videoId.isNullOrBlank() && !item.videoId.isNullOrBlank()) {
                    // Prefer the playable YouTube row, keeping catalog artwork/
                    // subtitle only where the YouTube row has none.
                    mergedByKey[key] = existing.copy(
                        videoId = item.videoId,
                        entityId = existing.entityId ?: item.entityId,
                        artworkUrl = existing.artworkUrl ?: item.artworkUrl,
                        durationMs = existing.durationMs ?: item.durationMs,
                    )
                }
            }
        }
        mergeIntoRegular(songsDeferred.await())
        mergeIntoRegular(spotifyDeferred.await())
        mergeIntoRegular(deezerDeferred.await())
        val regular = rankTrackSearchResults(query, mergedByKey.values.toList())

        // Lyrics only take over when the title/artist did not really match, so
        // "SAD!" always returns the song before anything matched only by lyrics.
        val lyricHits = if (!hasStrongTitleOrArtistMatch(query, regular.take(6)) &&
            query.split(WHITESPACE_SPLIT).count { it.length >= 2 } >= 2
        ) {
            withTimeoutOrNull(2_500L) {
                providerOrNull { searchByLyrics(query, includeYoutubeFallback = false) }.orEmpty()
            }.orEmpty()
        } else {
            emptyList()
        }
        val tracks = personalize(
            if (lyricHits.isEmpty()) regular else (lyricHits + regular).distinctBy {
                "${TextMatch.normalize(it.name)}|${TextMatch.normalize(it.artist.orEmpty())}"
            },
            query,
        )
        val artists = personalize(artistsDeferred.await(), query)
        val albums = personalize(albumsDeferred.await(), query)
        val local = localDeferred.await().filter { it.url.isNotBlank() }

        return@coroutineScope personalize(
            composeAllResults(
                query = query,
                tracks = tracks.take(32),
                local = local,
                artists = artists,
                albums = albums,
                playlists = emptyList(),
                podcasts = emptyList(),
            ),
            query,
        )
    }

    internal fun composeAllResults(
        query: String,
        tracks: List<SearchResultItem>,
        local: List<SearchResultItem>,
        artists: List<SearchResultItem>,
        albums: List<SearchResultItem>,
        playlists: List<SearchResultItem>,
        podcasts: List<SearchResultItem>,
    ): List<SearchResultItem> {
        val out = ArrayList<SearchResultItem>(72)
        val seen = HashSet<String>()
        // Spotify/Deezer rows have no videoId, so keying by entityId let the
        // same song appear twice: a playable YouTube row and an unplayable
        // catalog row. Tapping the latter produced "No playable match found".
        // Tracks are merged by normalized title+artist so the YouTube row wins.
        val seenSongKeys = HashSet<String>()
        fun keyOf(item: SearchResultItem) =
            "${item.resultType}:${item.entityId ?: item.videoId ?: "${item.name.lowercase()}|${item.artist.orEmpty().lowercase()}"}"

        fun add(item: SearchResultItem?): Boolean {
            if (item == null || item.name.isBlank()) return false
            if (item.resultType == SearchResultType.TRACK) {
                val songKey = "${searchNormalize(item.name)}|${searchNormalize(item.artist.orEmpty())}"
                if (songKey != "|" && !seenSongKeys.add(songKey)) return false
            }
            if (!seen.add(keyOf(item))) return false
            out += item
            return true
        }

        val normQuery = searchNormalize(query)
        fun isStrongMatch(name: String): Boolean {
            val n = searchNormalize(name)
            return normQuery.isNotBlank() && (n == normQuery || n.startsWith(normQuery) || (normQuery.length >= 4 && n.contains(normQuery)))
        }

        // Surface an exact/strong artist or album match near the very top instead of
        // burying it below 10 songs with identical album artwork.
        val topArtist = artists.firstOrNull { isStrongMatch(it.name) }
        val topAlbum = albums.firstOrNull { isStrongMatch(it.name) }
        val exactTrack = tracks.firstOrNull { searchNormalize(it.name) == normQuery }

        if (exactTrack != null) {
            add(exactTrack)
            add(topArtist)
            add(topAlbum)
        } else {
            add(topArtist)
            add(topAlbum)
        }

        tracks.take(5).forEach { add(it) }
        artists.take(3).forEach { add(it) }
        albums.take(4).forEach { add(it) }
        playlists.take(3).forEach { add(it) }
        local.take(4).forEach { add(it) }
        podcasts.take(2).forEach { add(it) }

        // Round-robin the remaining slots so no single type takes over.
        val queues = listOf(
            tracks.drop(5),
            local.drop(4),
            artists.drop(3),
            albums.drop(4),
            playlists.drop(3),
            podcasts.drop(2),
        ).map { it.iterator() }
        while (out.size < 64 && queues.any { it.hasNext() }) {
            queues.forEach { queue -> if (out.size < 64 && queue.hasNext()) add(queue.next()) }
        }
        return out
    }

    /**
     * Spotify-style personalisation: exact title hits stay on top, while
     * songs by artists this listener actually plays, recently played tracks,
     * and results matching their own previous queries move up. The original
     * provider order is preserved as the tie-breaker.
     */
    private data class PersonalizationIndex(
        val statByKey: Map<String, com.lastwave.app.data.local.db.SongPlayStatsEntity>,
        val likedByKey: Set<String>,
        val downloadedByKey: Set<String>,
        val artistAffinity: List<Pair<String, Int>>,
        val historyTexts: List<String>,
    )

    /**
     * Built once per personalisation snapshot instead of once per provider
     * list. Previously every search normalised all ~3,500 liked songs (twice)
     * plus downloads/stats on the calling thread, stalling the main thread for
     * 5+ seconds and exhausting the heap with regex matcher garbage.
     */
    private fun buildPersonalizationIndex(
        stats: List<com.lastwave.app.data.local.db.SongPlayStatsEntity>,
        liked: List<GeneratedTrack>,
        downloaded: List<com.lastwave.app.data.local.db.DownloadedTrackEntity>,
        history: List<String>,
    ): PersonalizationIndex {
        fun norm(raw: String?): String = TextMatch.normalize(raw.orEmpty())
        fun matchKey(title: String, artist: String): String = "${norm(title)}|${norm(artist)}"
        val statByKey = HashMap<String, com.lastwave.app.data.local.db.SongPlayStatsEntity>(stats.size * 2)
        val likedByKey = HashSet<String>(liked.size * 2 + 16)
        val downloadedByKey = HashSet<String>(downloaded.size * 2 + 16)
        val artistScores = HashMap<String, Int>(stats.size + liked.size + downloaded.size)
        val recentCutoff = System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000
        for (stat in stats) {
            statByKey.putIfAbsent(matchKey(stat.title, stat.artist), stat)
            val artist = norm(stat.artist)
            if (artist.isNotBlank()) {
                artistScores[artist] = (artistScores[artist] ?: 0) + 20 +
                    (stat.playCount.coerceAtMost(20) * 4) +
                    if (stat.lastPlayedAtMillis > recentCutoff) 10 else 0
            }
        }
        // A like is a much stronger statement than a play. Downloads are a
        // deliberate save too, so both shape the artist and track boosts.
        for (track in liked) {
            likedByKey += matchKey(track.name, track.artist)
            val artist = norm(track.artist)
            if (artist.isNotBlank()) artistScores[artist] = (artistScores[artist] ?: 0) + 55
        }
        for (track in downloaded) {
            downloadedByKey += matchKey(track.title, track.artist)
            val artist = norm(track.artist)
            if (artist.isNotBlank()) artistScores[artist] = (artistScores[artist] ?: 0) + 35
        }
        val artistAffinity = artistScores.entries
            .filter { it.key.isNotBlank() && it.value > 0 }
            .map { it.key to it.value }
        val historyTexts = history.map(::norm).filter { it.isNotBlank() }
        return PersonalizationIndex(statByKey, likedByKey, downloadedByKey, artistAffinity, historyTexts)
    }

    private suspend fun personalize(items: List<SearchResultItem>, query: String): List<SearchResultItem> {
        if (items.size < 2) return items
        val profile = personalizationSnapshot()
        if (profile.stats.isEmpty() && profile.liked.isEmpty() &&
            profile.downloaded.isEmpty() && profile.history.isEmpty()
        ) return items

        fun norm(raw: String?): String = TextMatch.normalize(raw.orEmpty())
        val index = profile.index
        val normQuery = norm(query)

        return items.withIndex()
            .map { (position, item) ->
                val name = norm(item.name)
                val artist = norm(item.artist.orEmpty())
                var score = 0
                if (name == normQuery) score += 700
                else if (normQuery.isNotBlank() && name.startsWith(normQuery)) score += 260
                else if (normQuery.isNotBlank() && name.contains(normQuery)) score += 90
                if (artist.isNotBlank() && artist == normQuery) score += 650
                else if (artist.isNotBlank() && normQuery.isNotBlank() && artist.contains(normQuery)) score += 200

                val key = "$name|$artist"
                index.statByKey[key]?.let { stat ->
                    score += 230 + (stat.playCount.coerceAtMost(30) * 8) -
                        (stat.skipCount.coerceAtMost(20) * 3)
                }
                if (key in index.likedByKey) score += 420
                if (key in index.downloadedByKey) score += 240
                if (artist.isNotBlank()) {
                    var affinity = 0
                    for ((knownArtist, value) in index.artistAffinity) {
                        if (value > affinity &&
                            (artist.contains(knownArtist) || knownArtist.contains(artist))
                        ) affinity = value
                    }
                    score += affinity
                }
                for (old in index.historyTexts) {
                    if (old.length >= 3 && (name.contains(old) || artist.contains(old))) score += 45
                }
                score to position
            }
            .sortedWith(compareByDescending<Pair<Int, Int>> { it.first }.thenBy { it.second })
            .map { items[it.second] }
    }

    private data class PersonalizationProfile(
        val stats: List<com.lastwave.app.data.local.db.SongPlayStatsEntity>,
        val liked: List<GeneratedTrack>,
        val downloaded: List<com.lastwave.app.data.local.db.DownloadedTrackEntity>,
        val history: List<String>,
        val index: PersonalizationIndex,
    )

    private data class CachedPersonalization(
        val atMs: Long,
        val profile: PersonalizationProfile,
    )

    @Volatile private var personalizationCache: CachedPersonalization? = null

    private suspend fun personalizationSnapshot(): PersonalizationProfile {
        val now = System.currentTimeMillis()
        personalizationCache?.takeIf { now - it.atMs < 30_000L }?.let { return it.profile }
        synchronized(personalizationLock) {
            personalizationCache?.takeIf { System.currentTimeMillis() - it.atMs < 30_000L }?.let { return it.profile }
        }
        val recent = runCatching { songPlayStatsDao.recentlyPlayed(200) }.getOrDefault(emptyList())
        val top = runCatching {
            songPlayStatsDao.mostPlayedSince(now - 180L * 24 * 60 * 60 * 1000, 200)
        }.getOrDefault(emptyList())
        val stats = (recent + top).distinctBy { it.trackKey }
        val liked = runCatching { playlistRepository.getLikedSongs()?.tracks.orEmpty() }
            .getOrDefault(emptyList())
        val downloaded = runCatching { downloadedTrackDao.getAllList() }.getOrDefault(emptyList())
        val history = searchHistoryRepository.history.value.take(20)
        val index = buildPersonalizationIndex(stats, liked, downloaded, history)
        val profile = PersonalizationProfile(stats, liked, downloaded, history, index)
        synchronized(personalizationLock) {
            personalizationCache = CachedPersonalization(now, profile)
        }
        return profile
    }

    /**
     * Search-box suggestions drawn from the listener's own artists, likes and
     * downloads, not just Google's global autocomplete.
     */
    private suspend fun personalizedSuggestionTerms(query: String): List<String> {
        val profile = personalizationSnapshot()
        val normQuery = TextMatch.normalize(query)
        if (normQuery.isBlank()) return emptyList()
        val candidates = LinkedHashMap<String, Int>()
        fun offer(value: String, weight: Int) {
            val clean = value.trim()
            if (clean.isBlank()) return
            val norm = TextMatch.normalize(clean)
            if (norm.isBlank() || !norm.contains(normQuery) || norm == normQuery) return
            candidates[clean] = maxOf(candidates[clean] ?: 0, weight)
        }
        profile.stats.forEach {
            offer(it.artist, 30 + it.playCount)
            offer(it.title, 20 + it.playCount)
        }
        profile.liked.forEach {
            offer(it.artist, 70)
            offer(it.name, 60)
        }
        profile.downloaded.forEach {
            offer(it.artist, 50)
            offer(it.title, 45)
        }
        return candidates.entries
            .sortedByDescending { it.value }
            .map { it.key }
            .take(4)
    }

    private suspend fun searchLocal(query: String): List<SearchResultItem> {
        val localTracks = playlistRepository.getLocalSongs()?.tracks.orEmpty()
        val entries = localSearchEntries(localTracks)
        val offlinePlaylists = localOfflineRepository.playlists.value

        // Token AND-match across name/artist/album: "daft punk discovery"
        // still finds the track when the tags split the words differently.
        // Single-token queries keep the cheap substring path. Lowercased
        // haystacks are cached per local-playlist version (see localSearchEntries).
        val q = query.trim().lowercase()
        val tokens = q.split(WHITESPACE_SPLIT).filter { it.length > 1 }
        val matchingTracks = entries.asSequence()
            .filter { entry ->
                if (tokens.size < 2) entry.haystack.contains(q)
                else tokens.all { entry.haystack.contains(it) }
            }
            .sortedWith(
                compareBy(
                    { entry ->
                        when {
                            entry.nameLower == q -> 0
                            entry.nameLower.startsWith(q) -> 1
                            entry.artistLower.startsWith(q) -> 2
                            entry.nameLower.contains(q) -> 3
                            else -> 4
                        }
                    },
                    // A shorter name that matches beats a long one that merely contains it.
                    { it.track.name.length },
                )
            )
            .take(120)
            .map { entry ->
                val track = entry.track
                val ext = LocalAudioFormats.extensionOf(track.url).uppercase().takeIf { it.isNotBlank() }
                SearchResultItem(
                    name = track.name,
                    artist = track.artist,
                    url = track.url,
                    artworkUrl = track.artworkUrl,
                    subtitle = listOfNotNull(track.album?.takeIf { it.isNotBlank() }, ext).joinToString("  "),
                    entityId = track.url,
                    durationMs = track.durationMs,
                    trackNumber = track.trackNumber,
                )
            }
            .toList()

        val matchingPlaylists = if (offlinePlaylists.isEmpty()) {
            emptyList()
        } else {
            val artByUrl = entries.associate { it.track.url to it.artworkUrl }
            offlinePlaylists
                .filter { pl -> pl.name.contains(query, ignoreCase = true) }
                .take(15)
                .map { pl ->
                    val art = pl.trackUrls.firstNotNullOfOrNull { artByUrl[it] }
                    SearchResultItem(
                        name = pl.name,
                        artist = "Offline playlist",
                        artworkUrl = art,
                        subtitle = "${pl.trackUrls.size} tracks",
                        entityId = "offline_playlist:${pl.id}",
                    )
                }
        }

        return matchingTracks + matchingPlaylists
    }

    suspend fun localTracksForOfflinePlaylist(playlistId: String): List<GeneratedTrack> {
        val pl = localOfflineRepository.playlists.value.firstOrNull { it.id == playlistId } ?: return emptyList()
        val tracksByUrl = playlistRepository.getLocalSongs()?.tracks.orEmpty().associateBy { it.url }
        return pl.trackUrls.mapNotNull { url -> tracksByUrl[url] }
    }

    /** Returns the native-playable tracks behind a YT Music artist/album result. */
    suspend fun songsFor(item: SearchResultItem): List<YouTubeMusicTrack> =
        item.entityId?.takeIf(String::isNotBlank)?.let { innerTube.browseSongs(it) }.orEmpty()

    /**
     * Builds playback continuation for a selected search result without
     * changing the visible search results. Similar tracks come from Last.fm;
     * an artist search is only a fallback when that graph is unavailable.
     * Titles are deliberately unique so covers/remakes of the searched song
     * cannot fill the queue.
     */
    suspend fun similarSongsFor(item: SearchResultItem, limit: Int = 25): List<GeneratedTrack> =
        withContext(Dispatchers.IO) {
            val seedTitle = item.name.trim()
            val seedArtist = item.artist.orEmpty().trim()
            val videoId = item.videoId
            if (seedTitle.isBlank()) return@withContext emptyList()

            val related = if (!videoId.isNullOrBlank()) {
                try {
                    relatedGraph.relatedFor(videoId, limit = limit * 2, prefetchStreams = false, forceNetwork = true)
                } catch (_: Exception) {
                    emptyList()
                }
            } else {
                emptyList()
            }

            val candidates = if (related.isNotEmpty()) {
                related.map { track ->
                    GeneratedTrack(
                        name = track.title,
                        artist = track.artist,
                        artworkUrl = track.artworkUrl,
                        album = track.album,
                        url = "https://music.youtube.com/watch?v=${track.videoId}",
                    )
                }
            } else {
                // No shared key: without a personal key there is no Last.fm
                // fallback — the YT radio above (empty here) is the result.
                val apiKey = sessionPreferences.awaitLoadedSession().apiKey
                if (apiKey.isBlank()) {
                    emptyList()
                } else try {
                    val response = api.get(
                        mapOf(
                            "method" to "track.getsimilar",
                            "track" to seedTitle,
                            "artist" to seedArtist,
                            "limit" to (limit * 3).coerceAtMost(100).toString(),
                            "api_key" to apiKey,
                            "format" to "json",
                            "autocorrect" to "1",
                        ),
                    )
                    val body = response.body()?.string()
                    if (!response.isSuccessful || body.isNullOrBlank()) {
                        emptyList()
                    } else {
                        val root = json.parseToJsonElement(body).jsonObject
                        GenerateJson.normalise(root["similartracks"]?.jsonObject?.get("track"))
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    emptyList()
                }
            }

            val seedTitleKey = queueTitleKey(seedTitle)
            val seedTitleLower = seedTitle.lowercase()
            val seenTitles = mutableSetOf(seedTitleKey)
            val artistCounts = mutableMapOf<String, Int>()

            candidates.filter { candidate ->
                val title = candidate.name.trim()
                val titleLower = title.lowercase()
                val titleKey = queueTitleKey(title)
                val artistKey = candidate.artist.trim().lowercase()
                val artistCount = artistCounts[artistKey] ?: 0

                val isDisallowed = titleLower.contains("mashup") || titleLower.contains("jukebox") ||
                    titleLower.contains("megamix") || titleLower.contains("all songs") ||
                    titleLower.contains("nonstop") || titleLower.contains("slowed") ||
                    titleLower.contains("compilation")
                val isSameSong = titleKey == seedTitleKey || titleLower == seedTitleLower

                val keep = !isDisallowed && !isSameSong &&
                    titleKey.isNotBlank() &&
                    candidate.artist.isNotBlank() &&
                    artistCount < 3 &&
                    seenTitles.add(titleKey)

                if (keep) artistCounts[artistKey] = artistCount + 1
                keep
            }.take(limit)
        }

    private suspend fun lookupUser(key: String, username: String): List<SearchResultItem> {
        val response = api.get(
            mapOf(
                "method" to "user.getinfo",
                "user" to username.trim(),
                "api_key" to key,
                "format" to "json",
            ),
        )
        val body = response.body()?.string() ?: return emptyList()
        if (!response.isSuccessful) return emptyList()
        val user = json.parseToJsonElement(body).jsonObject["user"]?.jsonObject ?: return emptyList()
        val name = (user["name"] as? JsonPrimitive)?.content.orEmpty()
        if (name.isBlank()) return emptyList()
        val images = user["image"]?.let { GenerateJson.asObjectList(it) }.orEmpty()
        val avatarUrl = images.lastOrNull {
            (it["#text"] as? JsonPrimitive)?.content?.isNotBlank() == true
        }?.get("#text")?.let { (it as? JsonPrimitive)?.content }
        val realName = (user["realname"] as? JsonPrimitive)?.content
        val playcount = (user["playcount"] as? JsonPrimitive)?.content
        return listOf(
            SearchResultItem(
                name = name,
                artist = realName?.takeIf(String::isNotBlank),
                url = (user["url"] as? JsonPrimitive)?.content.orEmpty(),
                listeners = playcount,
                artworkUrl = avatarUrl,
            ),
        )
    }

    internal fun hasStrongTitleOrArtistMatch(query: String, candidates: List<SearchResultItem>): Boolean {
        if (candidates.isEmpty()) return false
        // Always treat exact or strong song title matches as decisive (e.g. "sad!" -> "SAD!"),
        // so lyric/vibe matching never overshadows a real song title.
        if (candidates.any { scoreTrackTitleRelevance(query, it) >= 60 }) return true
        val normQuery = TextMatch.normalize(query)
        if (normQuery.isBlank()) return false
        val rawTokens = normQuery.split(' ').filter { it.length >= 2 }
        if (rawTokens.isEmpty()) return true
        val contentTokens = if (rawTokens.size >= 3) {
            rawTokens.filterNot { it in LYRIC_STOP_WORDS }.ifEmpty { rawTokens }
        } else rawTokens

        return candidates.any { item ->
            val haystack = TextMatch.normalize("${item.name} ${item.artist.orEmpty()}")
            if (haystack.isBlank()) return@any false
            if (haystack.contains(normQuery) || (normQuery.contains(haystack) && haystack.length >= 4)) {
                return@any true
            }
            val haystackWords = haystack.split(' ').toHashSet()
            val matchedCount = contentTokens.count { tok ->
                tok in haystackWords || haystackWords.any { w -> w.startsWith(tok) || (tok.length >= 4 && w.contains(tok)) }
            }
            val ratio = matchedCount.toDouble() / contentTokens.size.toDouble()
            if (contentTokens.size <= 2) ratio >= 1.0 else ratio >= 0.65
        }
    }

    private suspend fun searchByLyrics(
        query: String,
        includeYoutubeFallback: Boolean,
    ): List<SearchResultItem> = coroutineScope {
        val geniusDef = async {
            providerOrNull { geniusLyricsApi.searchByLyricSnippetDetailed(query, limit = 8) }.orEmpty()
        }
        val mxmDef = async {
            providerOrNull { musixmatchLyricsApi.searchByLyrics(query, limit = 8) }.orEmpty()
        }
        val localDef = async {
            providerOrNull { searchDownloadedLyrics(query) }.orEmpty()
        }
        val ytLyricsDef = if (includeYoutubeFallback) {
            async { providerOrNull { searchYoutubeByLyrics(query) }.orEmpty() }
        } else null

        val geniusHits = geniusDef.await()
        val mxmHits = mxmDef.await()
        val localHits = localDef.await()
        val ytHits = ytLyricsDef?.await().orEmpty()

        val seen = HashSet<String>()
        val out = ArrayList<SearchResultItem>(20)
        fun add(item: SearchResultItem) {
            val key = "${item.name.trim().lowercase()}|${item.artist.orEmpty().trim().lowercase()}"
            if (key != "|" && seen.add(key)) out += item
        }

        // Prioritize explicit lyric-section matches & local downloaded lyric matches first.
        localHits.forEach(::add)
        geniusHits.filter { it.fromLyricSection }.forEach { hit ->
            add(
                SearchResultItem(
                    name = hit.title,
                    artist = hit.artist,
                    artworkUrl = hit.coverUrl,
                    matchedLyricSnippet = hit.matchedSnippet ?: "Matched by lyrics",
                ),
            )
        }
        mxmHits.forEach { hit ->
            add(
                SearchResultItem(
                    name = hit.title,
                    artist = hit.artist,
                    durationMs = hit.durationMs,
                    matchedLyricSnippet = "Matched by lyrics",
                ),
            )
        }
        geniusHits.filterNot { it.fromLyricSection }.forEach { hit ->
            add(
                SearchResultItem(
                    name = hit.title,
                    artist = hit.artist,
                    artworkUrl = hit.coverUrl,
                    matchedLyricSnippet = hit.matchedSnippet ?: "Matched by lyrics",
                ),
            )
        }
        ytHits.forEach(::add)
        out.take(15)
    }

    private suspend fun searchYoutubeByLyrics(query: String): List<SearchResultItem> {
        val searchTerm = if (query.lowercase().contains("lyrics")) query else "$query lyrics"
        return innerTube.searchSongs(searchTerm, limit = 10).map { track ->
            SearchResultItem(
                name = track.title,
                artist = track.artist,
                artworkUrl = track.artworkUrl,
                subtitle = track.album,
                videoId = track.videoId,
                entityId = track.videoId,
                durationMs = track.durationSeconds?.takeIf { it > 0 }?.times(1_000L),
                matchedLyricSnippet = "Matched by lyrics",
            )
        }
    }

    private suspend fun searchDownloadedLyrics(query: String): List<SearchResultItem> = withContext(Dispatchers.IO) {
        val normQuery = TextMatch.normalize(query)
        val tokens = normQuery.split(' ').filter { it.length >= 2 }.filterNot { it in LYRIC_STOP_WORDS }
            .ifEmpty { normQuery.split(' ').filter { it.length >= 2 } }
        if (tokens.size < 2) return@withContext emptyList()
        val tracks = downloadedTrackDao.getTracksWithLyrics()
        if (tracks.isEmpty()) return@withContext emptyList()

        tracks.mapNotNull { entity ->
            val rawLyrics = entity.plainLyrics?.takeIf { it.isNotBlank() }
                ?: entity.syncedLyrics?.replace(LRC_TIMESTAMP_REGEX, " ")
                ?: return@mapNotNull null
            val (score, snippet) = scoreFuzzyLyricMatch(normQuery, tokens, rawLyrics)
            if (score < 0.58) return@mapNotNull null
            score to SearchResultItem(
                name = entity.title,
                artist = entity.artist,
                url = entity.filePath,
                artworkUrl = entity.artworkUrl,
                subtitle = entity.album,
                videoId = null,
                entityId = entity.trackKey,
                durationMs = entity.durationMs,
                matchedLyricSnippet = snippet ?: "Matched by lyrics",
            )
        }.sortedByDescending { it.first }
            .take(6)
            .map { it.second }
    }

    internal fun scoreFuzzyLyricMatch(
        normQuery: String,
        queryTokens: List<String>,
        rawLyrics: String,
    ): Pair<Double, String?> {
        if (queryTokens.isEmpty()) return 0.0 to null
        val normBody = TextMatch.normalize(rawLyrics)
        if (normBody.isBlank()) return 0.0 to null
        if (normBody.contains(normQuery)) {
            val matchingLine = rawLyrics.lineSequence()
                .map { it.trim() }
                .firstOrNull { line -> line.isNotBlank() && TextMatch.normalize(line).contains(normQuery) }
            return 1.0 to matchingLine?.take(96)
        }
        // Check sliding line windows (1 or 2 consecutive lyric lines) for imperfect / fuzzy lyric matches.
        val lines = rawLyrics.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toList()
        var bestScore = 0.0
        var bestSnippet: String? = null
        for (i in lines.indices) {
            val windowText = if (i + 1 < lines.size) "${lines[i]} ${lines[i + 1]}" else lines[i]
            val windowWords = TextMatch.normalize(windowText).split(' ').toHashSet()
            var hits = 0
            for (tok in queryTokens) {
                if (tok in windowWords || (tok.length >= 4 && windowWords.any { w ->
                        w.startsWith(tok.take(4)) && kotlin.math.abs(w.length - tok.length) <= 2
                    })
                ) {
                    hits++
                }
            }
            val score = hits.toDouble() / queryTokens.size.toDouble()
            if (score > bestScore) {
                bestScore = score
                bestSnippet = lines[i].take(96)
            }
        }
        return bestScore to bestSnippet
    }

    private fun queueTitleKey(title: String): String = title
        .lowercase()
        .replace(TITLE_VARIANT, " ")
        .replace(NON_TITLE_CHARACTER, "")

    companion object {
        private val TITLE_VARIANT = Regex(
            """\s*[\[(][^)\]]*\b(?:official|video|audio|lyrics?|cover|karaoke|remaster(?:ed)?|live|version|edit|mix|slowed|reverb)[^)\]]*[])]""",
            RegexOption.IGNORE_CASE,
        )
        private val NON_TITLE_CHARACTER = Regex("[^\\p{L}\\p{N}]+")
        private val LRC_TIMESTAMP_REGEX = Regex("""\[\d{1,2}:\d{2}(?:\.\d{1,3})?]""")
        private val LYRIC_STOP_WORDS = setOf(
            "the", "and", "that", "this", "with", "from", "your", "you", "are", "was",
            "were", "for", "but", "not", "all", "can", "had", "her", "him", "his",
            "how", "its", "let", "may", "now", "our", "out", "she", "too", "use",
            "just", "like", "know", "when", "what", "will", "dont", "cant", "wont",
        )

        /**
         * Scores how closely a track matches a search query by **song title first**
         * (preserving exact punctuation like `"sad!"` -> `"SAD!"`), then title prefix /
         * all-words-in-title, then title+artist, and finally artist/loose matches.
         */
        internal fun scoreTrackTitleRelevance(query: String, item: SearchResultItem): Int {
            val rawQ = query.trim().lowercase()
            // Fold apostrophes inside words before normalising: "cant stop" must
            // match "Can't Stop" (which otherwise normalises to "can t stop" and
            // fell all the way to the loose-match tier).
            val normQ = searchNormalize(query)
            if (rawQ.isBlank() && normQ.isBlank()) return 0

            val rawTitle = item.name.trim().lowercase()
            val baseRawTitle = TextMatch.baseTitle(item.name).trim().lowercase()
            val normTitle = searchNormalize(item.name)
            val normBaseTitle = searchNormalize(TextMatch.baseTitle(item.name))
            val normArtist = searchNormalize(item.artist.orEmpty())
            val titleWords = normTitle.split(' ').filter(String::isNotBlank)
            val baseTitleWords = normBaseTitle.split(' ').filter(String::isNotBlank)
            val qWords = normQ.split(' ').filter(String::isNotBlank)
            val combinedWords = (titleWords + normArtist.split(' ').filter(String::isNotBlank)).toHashSet()

            // Tier 1: Exact raw title match (e.g. query "sad!" == track "SAD!")
            if (rawQ.isNotBlank() && (rawTitle == rawQ || baseRawTitle == rawQ)) {
                return if (rawTitle == rawQ) 110 else 100
            }
            // Tier 2: Exact normalized title match (e.g. "sad" == "SAD!" or "Sad")
            if (normQ.isNotBlank() && (normTitle == normQ || normBaseTitle == normQ)) {
                return if (normTitle == normQ) 90 else 85
            }
            // Tier 3: Title starts with exact query as word/phrase boundary
            if (rawQ.isNotBlank() && (
                    rawTitle.startsWith("$rawQ ") ||
                        rawTitle.startsWith("$rawQ(") ||
                        rawTitle.startsWith("$rawQ-") ||
                        rawTitle.startsWith("$rawQ:")
                )
            ) {
                return 75
            }
            if (normQ.isNotBlank() && (
                    normTitle.startsWith("$normQ ") ||
                        normBaseTitle.startsWith("$normQ ")
                )
            ) {
                return 70
            }
            // Tier 4: All query words appear as whole words inside the track title
            if (qWords.isNotEmpty() && (qWords.all { it in titleWords } || qWords.all { it in baseTitleWords })) {
                return 60
            }
            // Tier 5: Multi-word query matches title + artist together (e.g. "sad xxxtentacion")
            if (qWords.size >= 2 && qWords.all { w -> combinedWords.any { cw -> cw == w || cw.startsWith(w) } }) {
                val hasTitleHit = qWords.any { w -> titleWords.any { tw -> tw == w || tw.startsWith(w) } }
                return if (hasTitleHit) 55 else 30
            }
            // Tier 6: Partial title hit
            if (normQ.length >= 2 && (normTitle.contains(normQ) || normBaseTitle.contains(normQ))) {
                return 40
            }
            // Tier 7: Artist exact / prefix match
            if (normQ.isNotBlank() && (normArtist == normQ || normArtist.startsWith("$normQ "))) {
                return 25
            }
            // Tier 8: Loose / mood / vibe / lyrics match
            return 10
        }

        /**
         * Sorts track search results so exact & near-exact **song title matches** ALWAYS rank
         * ahead of mood/vibe or unrelated results across YouTube Music, Spotify, Deezer & Local,
         * while preserving provider order within the same relevance tier.
         */
        internal fun rankTrackSearchResults(
            query: String,
            items: List<SearchResultItem>,
        ): List<SearchResultItem> {
            if (items.size <= 1 || query.isBlank()) return items
            return items.withIndex()
                .sortedWith(
                    compareByDescending<IndexedValue<SearchResultItem>> { scoreTrackTitleRelevance(query, it.value) }
                        .thenBy { it.value.name.trim().length }
                        .thenByDescending { if (!it.value.videoId.isNullOrBlank() || it.value.url.isNotBlank()) 1 else 0 }
                        .thenBy { it.index },
                )
                .map { it.value }
        }
    }
}

private val APOSTROPHE_INSIDE_WORD = Regex("(?<=\\p{L})['\u2019\u2018`](?=\\p{L})")

/**
 * Normalisation used by search ranking and de-duplication. Apostrophes inside
 * words are dropped so "Can't Stop" and "Cant Stop" compare equal.
 */
internal fun searchNormalize(value: String): String =
    TextMatch.normalize(APOSTROPHE_INSIDE_WORD.replace(value, ""))
