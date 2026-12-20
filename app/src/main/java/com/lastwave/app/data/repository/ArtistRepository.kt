package com.lastwave.app.data.repository

import com.lastwave.app.data.local.ArtistStatSource
import com.lastwave.app.data.local.SessionPreferences
import com.lastwave.app.data.local.awaitLoadedSession
import com.lastwave.app.data.artwork.ArtworkNormalizer
import com.lastwave.app.data.model.ArtistAlbumItem
import com.lastwave.app.data.model.ArtistPageData
import com.lastwave.app.data.model.ArtistStatEntry
import com.lastwave.app.data.model.ArtistSummaryItem
import com.lastwave.app.data.model.formatArtistAudienceCount
import com.lastwave.app.data.music.InnerTubeMusicApi
import com.lastwave.app.data.music.TextMatch
import com.lastwave.app.data.network.LastFmApiService
import com.lastwave.app.playback.PlayableTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ArtistRepository @Inject constructor(
    private val innerTube: InnerTubeMusicApi,
    private val relatedGraph: RelatedGraphRepository,
    private val lastFmApi: LastFmApiService,
    private val sessionPreferences: SessionPreferences,
    private val artistStatsRepository: ArtistStatsRepository,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val artistCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, ArtistPageData>>()

    private fun cacheKey(name: String, browseId: String?): String =
        browseId?.takeIf { it.isNotBlank() }?.lowercase() ?: name.lowercase()

    suspend fun getArtistDetails(
        artistName: String,
        browseId: String? = null,
        onLoaded: (ArtistPageData) -> Unit = {},
    ): ArtistPageData = withContext(Dispatchers.IO) {
        val cleanName = com.lastwave.app.util.ArtistHelper.primaryArtist(artistName).trim()
        if (cleanName.isBlank()) throw java.io.IOException("Artist name is empty.")

        val key = cacheKey(cleanName, browseId)
        artistCache[key]?.takeIf { System.currentTimeMillis() - it.first < ARTIST_CACHE_TTL_MS }?.second?.let { cached ->
            onLoaded(cached)
            return@withContext cached
        }

        // The whole resolve + load runs under one timeout so a stalled
        // lookup can never leave the screen on its spinner forever — a
        // timeout surfaces as an error with Retry instead.
        val loaded = kotlinx.coroutines.withTimeoutOrNull(25_000L) {
            var targetBrowseId = browseId?.takeIf { it.startsWith("UC") }
            var searchArtwork: String? = null

            // 1. Resolve browseId if missing
            if (targetBrowseId == null) {
                val searchResults = runCatching { innerTube.searchArtists(cleanName, limit = 5) }.getOrNull().orEmpty()
                // Never fall back to "whatever ranked first": a near-miss
                // search (common names, typos, features) opened a different
                // artist's page. No confident match -> name-based songs below.
                val match = pickArtistMatch(searchResults, cleanName)
                targetBrowseId = match?.browseId
                searchArtwork = match?.artworkUrl?.takeIf(ArtworkNormalizer::isRealImage)
            }
            val resolvedId = targetBrowseId

            coroutineScope {
            // Load InnerTube artist data in parallel with Last.fm metadata and
            // external audience/chart providers (Spotify, Deezer).
            val innerTubeDeferred = async {
                runCatching { resolvedId?.let { innerTube.fetchArtistPage(it, artistNameFallback = cleanName, onLoaded = onLoaded, includeFullDiscography = true) } }.getOrNull()
            }

            val lastFmDeferred = async {
                runCatching { fetchLastFmArtistInfo(cleanName) }.getOrNull()
            }

            val externalStatsDeferred = async {
                runCatching { artistStatsRepository.fetch(cleanName) }.getOrNull()
            }

            val ytData = innerTubeDeferred.await()
            ytData?.takeIf { it.topSongs.isNotEmpty() }?.let(onLoaded)

            // Merge InnerTube rich playable songs & discography with Last.fm bio & tags
            val finalName = ytData?.name?.takeIf(String::isNotBlank)?.let { com.lastwave.app.util.ArtistHelper.primaryArtist(it).trim() }
                ?: cleanName.ifBlank { "Artist" }
            if (!ArtworkNormalizer.isRealImage(ytData?.artworkUrl) && searchArtwork == null) {
                searchArtwork = runCatching {
                    innerTube.searchArtists(cleanName, limit = 5)
                        .firstOrNull { it.name.equals(cleanName, ignoreCase = true) }
                        ?.artworkUrl?.takeIf(ArtworkNormalizer::isRealImage)
                }.getOrNull()
            }
            val artwork = ytData?.artworkUrl?.takeIf(ArtworkNormalizer::isRealImage)
                ?: searchArtwork
            val banner = ytData?.bannerUrl?.takeIf(ArtworkNormalizer::isRealImage) ?: artwork
            val bio = ytData?.bio?.takeIf(String::isNotBlank)

            val lfmData = lastFmDeferred.await()
            val externalStats = externalStatsDeferred.await()

            // Audience figures per service. Each source keeps its own metric so
            // the UI can show any one of them or all side by side.
            val stats = buildList {
                externalStats?.spotify?.let(::add)
                ytData?.subscribers?.takeIf { it.isNotBlank() }?.let { subscribersText ->
                    add(
                        ArtistStatEntry(
                            source = ArtistStatSource.YOUTUBE_MUSIC,
                            sourceLabel = "YouTube Music",
                            metricLabel = "subscribers",
                            value = subscribersText,
                        ),
                    )
                }
                lfmData?.listenersCount?.takeIf { it > 0L }?.let { count ->
                    add(
                        ArtistStatEntry(
                            source = ArtistStatSource.LAST_FM,
                            sourceLabel = "Last.fm",
                            metricLabel = "listeners",
                            value = formatArtistAudienceCount(count, "listeners"),
                            rawCount = count,
                        ),
                    )
                } ?: lfmData?.listeners?.takeIf { it.isNotBlank() }?.let { listenersText ->
                    add(
                        ArtistStatEntry(
                            source = ArtistStatSource.LAST_FM,
                            sourceLabel = "Last.fm",
                            metricLabel = "listeners",
                            value = listenersText,
                        ),
                    )
                }
                externalStats?.deezer?.let(::add)
            }.distinctBy { it.source }
            val spotifyMonthly = externalStats?.spotify?.takeIf { it.metricLabel == "monthly listeners" }?.value
            val lastFmListeners = lfmData?.listenersCount?.takeIf { it > 0L }
                ?.let { formatArtistAudienceCount(it, "listeners") } ?: lfmData?.listeners

            // Top songs: chart order from Spotify/Deezer is authoritative when
            // available (resolved to playable YT Music videos), then the YT Music
            // popular shelf fills the rest.
            val ytTopSongs = ytData?.topSongs.orEmpty()
            val chartedTopSongs = resolveExternalTopTracks(
                external = externalStats?.topTracks.orEmpty(),
                wantedArtist = cleanName,
                fallbackArtwork = artwork,
                ytTopSongs = ytTopSongs,
            )
            var topSongs = mergeArtistTopSongs(chartedTopSongs, ytTopSongs)

            // Search only when the artist page has no playable songs.
            if (topSongs.isEmpty() && finalName.isNotBlank()) {
                val songs = runCatching { innerTube.searchSongs(finalName, limit = 30) }.getOrDefault(emptyList())
                val existingIds = topSongs.mapNotNull { it.videoId }.toSet()
                val existingTitles = topSongs.map { it.title.lowercase().trim() }.toSet()
                val additionalTracks = songs
                    .filterNot { it.videoId in existingIds || it.title.lowercase().trim() in existingTitles }
                    .filter { track ->
                        track.artist.contains(finalName, ignoreCase = true) ||
                        finalName.contains(track.artist, ignoreCase = true) ||
                        track.artist.equals("Unknown artist", ignoreCase = true)
                    }
                    .map { track ->
                        PlayableTrack(
                            title = track.title,
                            artist = track.artist.takeUnless { it == "Unknown artist" } ?: finalName,
                            album = track.album,
                            artworkUrl = track.artworkUrl ?: artwork,
                            videoId = track.videoId,
                        )
                    }
                topSongs = (topSongs + additionalTracks).distinctBy { it.videoId ?: it.title }
            }

            val pageData = ArtistPageData(
                name = finalName,
                browseId = resolvedId.orEmpty(),
                artworkUrl = artwork,
                fallbackArtworkUrl = searchArtwork,
                bannerUrl = banner,
                monthlyListeners = spotifyMonthly ?: ytData?.monthlyListeners ?: lastFmListeners,
                subscribers = ytData?.subscribers ?: lastFmListeners,
                bio = bio,
                topSongs = topSongs,
                albums = ytData?.albums.orEmpty(),
                singles = ytData?.singles.orEmpty(),
                similarArtists = ytData?.similarArtists.orEmpty(),
                stats = stats,
            )
            if (topSongs.isNotEmpty()) onLoaded(pageData)
            pageData.copy(
                artworkUrl = pageData.artworkUrl ?: lfmData?.artworkUrl?.takeIf(ArtworkNormalizer::isRealImage),
                bannerUrl = pageData.bannerUrl ?: lfmData?.artworkUrl?.takeIf(ArtworkNormalizer::isRealImage),
                bio = pageData.bio ?: lfmData?.bio,
                tags = lfmData?.tags.orEmpty(),
                similarArtists = pageData.similarArtists.ifEmpty { lfmData?.similarArtists.orEmpty() },
            )
            }
        } ?: throw java.io.IOException("Couldn't load \"$cleanName\". Check your connection and try again.")

        // Never hand the UI a completely hollow page (no songs, no albums,
        // no artwork): it looks exactly like a stuck loader with dead play
        // buttons. Surface an error with Retry instead.
        if (loaded.topSongs.isEmpty() && loaded.albums.isEmpty() && loaded.singles.isEmpty() &&
            !ArtworkNormalizer.isRealImage(loaded.artworkUrl)
        ) {
            throw java.io.IOException("No playable tracks found for \"$cleanName\" right now.")
        }
        if (artistCache.size >= 40) artistCache.clear()
        val now = System.currentTimeMillis()
        artistCache[key] = now to loaded
        if (loaded.browseId.isNotBlank()) {
            artistCache[loaded.browseId.lowercase()] = now to loaded
        }
        loaded
    }

    companion object {
        private const val ARTIST_CACHE_TTL_MS = 10L * 60L * 1000L
    }

    private data class LastFmArtistMeta(
        val bio: String? = null,
        val artworkUrl: String? = null,
        val listeners: String? = null,
        val listenersCount: Long? = null,
        val playcountCount: Long? = null,
        val tags: List<String> = emptyList(),
        val similarArtists: List<ArtistSummaryItem> = emptyList(),
    )

    /**
     * Resolves chart-ordered top tracks from Spotify/Deezer to playable YouTube
     * Music videos. Tracks already on the YT Music shelf are reused without a
     * search; the rest get one bounded, fallback-free catalog search each.
     */
    private suspend fun resolveExternalTopTracks(
        external: List<ArtistStatsRepository.ExternalTopTrack>,
        wantedArtist: String,
        fallbackArtwork: String?,
        ytTopSongs: List<PlayableTrack>,
    ): List<PlayableTrack> = coroutineScope {
        if (external.isEmpty()) return@coroutineScope emptyList()
        fun songKey(title: String, artist: String): String =
            TextMatch.normalize(TextMatch.baseTitle(title)) + "|" +
                TextMatch.normalize(com.lastwave.app.util.ArtistHelper.primaryArtist(artist))
        val ytByKey = HashMap<String, PlayableTrack>()
        for (track in ytTopSongs) {
            ytByKey.putIfAbsent(songKey(track.title, track.artist), track)
        }
        val gate = Semaphore(4)
        external.take(10).map { ext ->
            async {
                val key = songKey(ext.title, ext.artist)
                ytByKey[key]?.let { hit ->
                    return@async hit.copy(
                        album = ext.album ?: hit.album,
                        artworkUrl = ext.artworkUrl?.takeIf(ArtworkNormalizer::isRealImage)
                            ?: hit.artworkUrl ?: fallbackArtwork,
                        durationMs = ext.durationMs ?: hit.durationMs,
                    )
                }
                gate.withPermit {
                    val match = withTimeoutOrNull(6_000L) {
                        runCatching {
                            innerTube.findBestMatchOrNull(
                                title = ext.title,
                                artist = ext.artist.ifBlank { wantedArtist },
                                prefetchStreams = false,
                                expectedDurationMs = ext.durationMs,
                                allowQueryFallbacks = false,
                            )
                        }.getOrNull()
                    }
                    match?.let { m ->
                        PlayableTrack(
                            title = ext.title.ifBlank { m.title },
                            artist = m.artist.takeUnless { it.equals("Unknown artist", ignoreCase = true) }
                                ?: ext.artist.ifBlank { wantedArtist },
                            album = ext.album ?: m.album,
                            artworkUrl = ext.artworkUrl?.takeIf(ArtworkNormalizer::isRealImage)
                                ?: m.artworkUrl ?: fallbackArtwork,
                            videoId = m.videoId,
                            durationMs = ext.durationMs ?: m.durationSeconds?.takeIf { it > 0 }?.times(1_000L),
                        )
                    }
                }
            }
        }.awaitAll().filterNotNull()
    }

    private fun mergeArtistTopSongs(
        charted: List<PlayableTrack>,
        ytTopSongs: List<PlayableTrack>,
    ): List<PlayableTrack> {
        val seenIds = HashSet<String>()
        val seenKeys = HashSet<String>()
        val merged = ArrayList<PlayableTrack>(24)
        fun offer(track: PlayableTrack) {
            if (merged.size >= 24) return
            val id = track.videoId?.takeIf { it.isNotBlank() }
            val key = TextMatch.normalize(TextMatch.baseTitle(track.title)) + "|" +
                TextMatch.normalize(com.lastwave.app.util.ArtistHelper.primaryArtist(track.artist))
            if (id != null && !seenIds.add(id)) return
            if (key != "|" && !seenKeys.add(key)) return
            merged += track
        }
        charted.forEach(::offer)
        ytTopSongs.forEach(::offer)
        return merged
    }

    private suspend fun fetchLastFmArtistInfo(artistName: String): LastFmArtistMeta? {
        val session = runCatching { sessionPreferences.awaitLoadedSession() }.getOrNull()
        // No shared key: without a personal key the YT Music path below is used.
        val apiKey = session?.apiKey?.takeIf(String::isNotBlank) ?: return null

        val response = lastFmApi.get(
            mapOf(
                "method" to "artist.getinfo",
                "artist" to artistName,
                "autocorrect" to "1",
                "api_key" to apiKey,
                "format" to "json",
            ),
        )
        if (!response.isSuccessful) return null
        val body = response.body()?.string().orEmpty()
        val artistObj = json.parseToJsonElement(body).jsonObject["artist"]?.jsonObject ?: return null

        val fullBio = artistObj["bio"]?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
            ?.replace(Regex("<a\\b[^>]*>.*?</a>", RegexOption.IGNORE_CASE), "")
            ?.replace(Regex("<[^>]*>"), "")
            ?.trim()?.takeIf(String::isNotBlank)

        val summaryBio = artistObj["bio"]?.jsonObject?.get("summary")?.jsonPrimitive?.contentOrNull
            ?.replace(Regex("<a\\b[^>]*>.*?</a>", RegexOption.IGNORE_CASE), "")
            ?.replace(Regex("<[^>]*>"), "")
            ?.trim()?.takeIf(String::isNotBlank)

        val bio = fullBio ?: summaryBio

        val listenersCount = artistObj["stats"]?.jsonObject?.get("listeners")?.jsonPrimitive?.contentOrNull
            ?.toLongOrNull()
        val playcountCount = artistObj["stats"]?.jsonObject?.get("playcount")?.jsonPrimitive?.contentOrNull
            ?.toLongOrNull()
        val listenersFormatted = listenersCount?.let { count ->
            formatArtistAudienceCount(count, "listeners")
        }

        val tags = artistObj["tags"]?.jsonObject?.get("tag")?.jsonArray?.mapNotNull {
            it.jsonObject["name"]?.jsonPrimitive?.contentOrNull
        }.orEmpty()

        val images = artistObj["image"]?.jsonArray?.mapNotNull { it.jsonObject }
        val artworkUrl = images?.lastOrNull {
            it["#text"]?.jsonPrimitive?.contentOrNull?.isNotBlank() == true
        }?.get("#text")?.jsonPrimitive?.contentOrNull

        val similar = artistObj["similar"]?.jsonObject?.get("artist")?.jsonArray?.flatMap { elem ->
            val name = elem.jsonObject["name"]?.jsonPrimitive?.contentOrNull ?: return@flatMap emptyList()
            val img = elem.jsonObject["image"]?.jsonArray?.lastOrNull()?.jsonObject?.get("#text")?.jsonPrimitive?.contentOrNull
            com.lastwave.app.util.ArtistHelper.splitArtists(name).map { singleName ->
                ArtistSummaryItem(name = singleName, artworkUrl = img)
            }
        }.orEmpty().distinctBy { it.name.lowercase().trim() }

        return LastFmArtistMeta(
            bio = bio,
            artworkUrl = artworkUrl,
            listeners = listenersFormatted,
            listenersCount = listenersCount,
            playcountCount = playcountCount,
            tags = tags,
            similarArtists = similar,
        )
    }

    suspend fun getArtistRadio(
        artistName: String,
        seedTrack: PlayableTrack? = null,
    ): List<PlayableTrack> = withContext(Dispatchers.IO) {
        val cleanArtist = artistName.trim()
        val seedVideoId = seedTrack?.videoId?.takeIf(String::isNotBlank)
            ?: runCatching {
                innerTube.searchSongs("$cleanArtist songs", limit = 5, prefetchStreams = false)
                    .firstOrNull { it.artist.contains(cleanArtist, ignoreCase = true) || cleanArtist.contains(it.artist, ignoreCase = true) }
                    ?.videoId
            }.getOrNull()

        val related = if (!seedVideoId.isNullOrBlank()) {
            runCatching {
                relatedGraph.relatedFor(seedVideoId, limit = 30, prefetchStreams = false, forceNetwork = true)
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val relatedPlayable = related.map { track ->
            PlayableTrack(
                title = track.title,
                artist = track.artist,
                album = track.album,
                artworkUrl = track.artworkUrl,
                videoId = track.videoId.takeIf(String::isNotBlank),
            )
        }

        (listOfNotNull(seedTrack) + relatedPlayable).distinctBy { it.videoId ?: it.title }
    }
}

/**
 * The search result that is really [name]: identical once case, accents
 * and punctuation are normalised (or with spacing removed: "AC/DC" vs
 * "ACDC"), otherwise a very close spelling among the top results.
 */
internal fun pickArtistMatch(
    results: List<com.lastwave.app.data.music.YouTubeMusicEntity>,
    name: String,
): com.lastwave.app.data.music.YouTubeMusicEntity? {
    val want = com.lastwave.app.data.music.TextMatch.normalize(name)
    if (want.isBlank()) return null
    val wantCompact = want.replace(" ", "")
    results.firstOrNull { com.lastwave.app.data.music.TextMatch.normalize(it.name) == want }?.let { return it }
    results.firstOrNull {
        com.lastwave.app.data.music.TextMatch.normalize(it.name).replace(" ", "") == wantCompact
    }?.let { return it }
    return results.take(3)
        .map { it to com.lastwave.app.data.music.TextMatch.similarity(it.name, name) }
        .filter { (_, score) -> score >= 90 }
        .maxByOrNull { (_, score) -> score }
        ?.first
}
