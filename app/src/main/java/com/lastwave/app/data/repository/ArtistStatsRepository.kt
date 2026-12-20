package com.lastwave.app.data.repository

import com.lastwave.app.data.local.ArtistStatSource
import com.lastwave.app.data.model.ArtistStatEntry
import com.lastwave.app.data.model.formatArtistAudienceCount
import com.lastwave.app.data.music.TextMatch
import com.lastwave.app.data.spotify.SpotifyAuthRepository
import com.lastwave.app.data.spotify.SpotifyWebPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Audience figures and chart-ordered top tracks from services other than
 * YouTube Music: Deezer (public API, no login) and Spotify (Pathfinder
 * `queryArtistOverview` for monthly listeners, which the Web API does not
 * expose). Every provider is fault-isolated; a rate-limited or unavailable
 * service simply contributes nothing and the artist page keeps the others.
 */
@Singleton
class ArtistStatsRepository @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val spotifyAuth: SpotifyAuthRepository,
) {
    data class ExternalTopTrack(
        val title: String,
        val artist: String,
        val album: String? = null,
        val durationMs: Long? = null,
        val artworkUrl: String? = null,
        val sourceLabel: String = "",
    )

    data class ExternalArtistStats(
        val spotify: ArtistStatEntry? = null,
        val deezer: ArtistStatEntry? = null,
        val topTracks: List<ExternalTopTrack> = emptyList(),
    )

    private data class ProviderResult(
        val stat: ArtistStatEntry? = null,
        val topTracks: List<ExternalTopTrack> = emptyList(),
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val cache = ConcurrentHashMap<String, Pair<Long, ExternalArtistStats>>()

    @Volatile private var spotifyBackoffUntilMs: Long = 0L
    @Volatile private var spotifyLastWarnAtMs: Long = 0L

    suspend fun fetch(artistName: String): ExternalArtistStats = withContext(Dispatchers.IO) {
        val key = TextMatch.normalize(artistName)
        if (key.isBlank()) return@withContext ExternalArtistStats()
        cache[key]?.takeIf { System.currentTimeMillis() - it.first < CACHE_TTL_MS }?.let {
            return@withContext it.second
        }
        coroutineScope {
            val deezerDeferred = async {
                withTimeoutOrNull(6_000L) { runCatching { fetchDeezer(artistName) }.getOrNull() }
            }
            val spotifyDeferred = async {
                withTimeoutOrNull(8_000L) { runCatching { fetchSpotify(artistName) }.getOrNull() }
            }
            val deezer = deezerDeferred.await()
            val spotify = spotifyDeferred.await()
            val bundle = ExternalArtistStats(
                spotify = spotify?.stat,
                deezer = deezer?.stat,
                topTracks = mergeTopTracks(
                    spotify?.topTracks.orEmpty(),
                    deezer?.topTracks.orEmpty(),
                    artistName,
                ),
            )
            if (cache.size >= 80) cache.clear()
            cache[key] = System.currentTimeMillis() to bundle
            bundle
        }
    }

    private fun mergeTopTracks(
        spotify: List<ExternalTopTrack>,
        deezer: List<ExternalTopTrack>,
        artistName: String,
    ): List<ExternalTopTrack> {
        val seen = HashSet<String>()
        val merged = ArrayList<ExternalTopTrack>(12)
        for (track in spotify + deezer) {
            if (track.title.isBlank()) continue
            if (track.artist.isNotBlank() && TextMatch.isCoverOrDerivativeArtist(track.artist, artistName)) continue
            val key = TextMatch.normalize(track.title) + "|" +
                TextMatch.normalize(track.artist.substringBefore(',').trim())
            if (key == "|" || !seen.add(key)) continue
            merged += track
            if (merged.size >= 12) break
        }
        return merged
    }

    private fun encode(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")

    private fun httpJson(
        url: String,
        headers: Map<String, String> = emptyMap(),
    ): Pair<Int, JsonObject?>? = runCatching {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", BROWSER_UA)
            .header("Accept", "application/json")
        headers.forEach { (name, value) -> builder.header(name, value) }
        okHttpClient.newCall(builder.build()).execute().use { response ->
            val bodyText = response.body?.string().orEmpty()
            val parsed = runCatching {
                json.parseToJsonElement(bodyText) as? JsonObject
            }.getOrNull()
            response.code to parsed
        }
    }.getOrNull()

    private fun fetchDeezer(artistName: String): ProviderResult? {
        val (status, search) = httpJson("https://api.deezer.com/search/artist?q=${encode(artistName)}&limit=5")
            ?: return null
        if (status !in 200..299 || search == null) return null
        val candidates = (search["data"] as? JsonArray).orEmpty().mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val id = (obj["id"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (name.isBlank()) return@mapNotNull null
            Triple(id, name, obj)
        }
        val wantedNorm = TextMatch.normalize(artistName)
        val chosen = candidates.firstOrNull { TextMatch.normalize(it.second) == wantedNorm }
            ?: candidates.firstOrNull { TextMatch.similarity(it.second, artistName) >= 90 }
            ?: return null
        val fans = (chosen.third["nb_fan"] as? JsonPrimitive)?.longOrNull
        val stat = fans?.takeIf { it > 0L }?.let { count ->
            ArtistStatEntry(
                source = ArtistStatSource.DEEZER,
                sourceLabel = "Deezer",
                metricLabel = "fans",
                value = formatArtistAudienceCount(count, "fans"),
                rawCount = count,
            )
        }
        val (topStatus, topJson) = httpJson("https://api.deezer.com/artist/${chosen.first}/top?limit=10")
            ?: return ProviderResult(stat, emptyList())
        if (topStatus !in 200..299 || topJson == null) return ProviderResult(stat, emptyList())
        val tracks = (topJson["data"] as? JsonArray).orEmpty().mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (title.isBlank()) return@mapNotNull null
            val artist = (obj["artist"] as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull
                ?.trim().orEmpty().ifBlank { chosen.second }
            val albumObj = obj["album"] as? JsonObject
            val durationMs = (obj["duration"] as? JsonPrimitive)?.longOrNull
                ?.takeIf { it > 0L }?.times(1_000L)
            ExternalTopTrack(
                title = title,
                artist = artist,
                album = albumObj?.get("title")?.jsonPrimitive?.contentOrNull?.trim(),
                durationMs = durationMs,
                artworkUrl = albumObj?.get("cover_xl")?.jsonPrimitive?.contentOrNull
                    ?: albumObj?.get("cover_big")?.jsonPrimitive?.contentOrNull,
                sourceLabel = "Deezer",
            )
        }
        return ProviderResult(stat, tracks)
    }

    private fun spotifyBackedOff(): Boolean = System.currentTimeMillis() < spotifyBackoffUntilMs

    private fun noteSpotifyRateLimit(retryAfterHeader: String?, code: Int) {
        val seconds = retryAfterHeader?.trim()?.toLongOrNull()?.coerceIn(1L, 600L) ?: 60L
        val waitMs = (seconds * 1_000L).coerceAtLeast(30_000L)
        spotifyBackoffUntilMs = maxOf(spotifyBackoffUntilMs, System.currentTimeMillis() + waitMs)
        val now = System.currentTimeMillis()
        if (now - spotifyLastWarnAtMs > 5 * 60_000L) {
            spotifyLastWarnAtMs = now
            android.util.Log.i("ArtistStats", "Spotify artist stats paused ${waitMs / 1000}s after HTTP $code")
        }
    }

    private suspend fun fetchSpotify(artistName: String): ProviderResult? {
        if (spotifyBackedOff()) return null
        val token = runCatching { spotifyAuth.getPersonalToken() }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: return null

        // 1. Resolve the Spotify artist id through the Web API search.
        val (searchStatus, searchBody) = httpJson(
            "https://api.spotify.com/v1/search?q=${encode(artistName)}&type=artist&limit=5",
            mapOf("Authorization" to "Bearer $token"),
        ) ?: return null
        if (searchStatus == 429) {
            noteSpotifyRateLimit(null, 429)
            return null
        }
        if (searchStatus !in 200..299 || searchBody == null) return null
        val artistItems = ((searchBody["artists"] as? JsonObject)?.get("items") as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }
        val wantedNorm = TextMatch.normalize(artistName)
        val chosen = artistItems.firstOrNull {
            TextMatch.normalize(it["name"]?.jsonPrimitive?.contentOrNull.orEmpty()) == wantedNorm
        } ?: artistItems.firstOrNull {
            TextMatch.similarity(it["name"]?.jsonPrimitive?.contentOrNull.orEmpty(), artistName) >= 90
        } ?: return null
        val artistId = chosen["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val followers = ((chosen["followers"] as? JsonObject)?.get("total") as? JsonPrimitive)?.longOrNull

        // 2. Pathfinder queryArtistOverview: monthly listeners + top tracks.
        val clientToken = runCatching { spotifyAuth.getClientToken() }.getOrNull()
        var overview = fetchSpotifyArtistOverview(artistId, token, clientToken)
        if (overview == null) {
            // Stale persisted-query hash: refresh once from the web player bundles.
            val refreshed = runCatching {
                SpotifyWebPlayer.findHash(okHttpClient, ARTIST_OVERVIEW_OPERATION, forceRefresh = true)
            }.getOrNull()
            if (!refreshed.isNullOrBlank() && refreshed != lastArtistHashUsed) {
                overview = fetchSpotifyArtistOverview(artistId, token, clientToken)
            }
        }
        val artistUnion = ((overview?.get("data") as? JsonObject)?.get("artistUnion") as? JsonObject)
        val monthly = artistUnion?.let { parseSpotifyCount(it["stats"]?.let { s -> (s as? JsonObject)?.get("monthlyListeners") }) }
        val stat = when {
            monthly != null && monthly > 0L -> ArtistStatEntry(
                source = ArtistStatSource.SPOTIFY,
                sourceLabel = "Spotify",
                metricLabel = "monthly listeners",
                value = formatArtistAudienceCount(monthly, "monthly listeners"),
                rawCount = monthly,
            )
            followers != null && followers > 0L -> ArtistStatEntry(
                source = ArtistStatSource.SPOTIFY,
                sourceLabel = "Spotify",
                metricLabel = "followers",
                value = formatArtistAudienceCount(followers, "followers"),
                rawCount = followers,
            )
            else -> null
        }
        val topTracks = artistUnion?.let(::parseSpotifyTopTracks).orEmpty()
        if (stat == null && topTracks.isEmpty()) return null
        return ProviderResult(stat, topTracks)
    }

    private var lastArtistHashUsed: String? = null

    private suspend fun fetchSpotifyArtistOverview(
        artistId: String,
        token: String,
        clientToken: String?,
    ): JsonObject? {
        if (spotifyBackedOff()) return null
        val hash = runCatching {
            // findHash itself is cheap once cached in SpotifyWebPlayer.
            SpotifyWebPlayer.findHash(okHttpClient, ARTIST_OVERVIEW_OPERATION)
        }.getOrNull() ?: FALLBACK_ARTIST_OVERVIEW_HASH
        lastArtistHashUsed = hash
        val body = buildJsonObject {
            put("operationName", ARTIST_OVERVIEW_OPERATION)
            putJsonObject("variables") {
                put("uri", "spotify:artist:$artistId")
                put("locale", "")
                put("includePrerelease", true)
                put("preReleaseV2", false)
            }
            putJsonObject("extensions") {
                putJsonObject("persistedQuery") {
                    put("version", 1)
                    put("sha256Hash", hash)
                }
            }
        }.toString()
        val builder = Request.Builder()
            .url(SPOTIFY_PATHFINDER_URL)
            .header("Authorization", "Bearer $token")
            .header("App-platform", "WebPlayer")
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .header("User-Agent", BROWSER_UA)
            .post(body.toByteArray(Charsets.UTF_8).toRequestBody("application/json".toMediaType()))
        if (!clientToken.isNullOrBlank()) builder.header("Client-Token", clientToken)
        return runCatching {
            okHttpClient.newCall(builder.build()).execute().use { response ->
                if (response.code == 429) {
                    noteSpotifyRateLimit(response.header("Retry-After"), 429)
                    return@use null
                }
                if (!response.isSuccessful) return@use null
                val text = response.body?.string().orEmpty()
                json.parseToJsonElement(text) as? JsonObject
            }
        }.getOrNull()
    }

    private fun parseSpotifyCount(element: Any?): Long? {
        val primitive = element as? JsonPrimitive ?: return null
        return primitive.longOrNull ?: primitive.contentOrNull?.trim()?.toLongOrNull()
    }

    private fun parseSpotifyTopTracks(artistUnion: JsonObject): List<ExternalTopTrack> {
        val items = (((artistUnion["discography"] as? JsonObject)?.get("topTracks") as? JsonObject)
            ?.get("items") as? JsonArray).orEmpty()
        return items.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val track = (item["track"] as? JsonObject)
                ?: (item["data"] as? JsonObject)
                ?: item
            val uri = track["uri"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (uri.contains(":local:", ignoreCase = true)) return@mapNotNull null
            val title = track["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (title.isBlank()) return@mapNotNull null
            val artists = ((track["artists"] as? JsonObject)?.get("items") as? JsonArray).orEmpty()
                .mapNotNull { artistElement ->
                    val obj = artistElement as? JsonObject ?: return@mapNotNull null
                    (obj["profile"] as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull
                        ?: obj["name"]?.jsonPrimitive?.contentOrNull
                }
                .map { it.trim() }
                .filter { it.isNotBlank() }
            val albumObj = (track["albumOfTrack"] as? JsonObject) ?: (track["album"] as? JsonObject)
            val artwork = ((albumObj?.get("coverArt") as? JsonObject)?.get("sources") as? JsonArray)
                .orEmpty()
                .mapNotNull { it as? JsonObject }
                .lastOrNull()
                ?.get("url")?.jsonPrimitive?.contentOrNull
            val durationMs = ((track["duration"] as? JsonObject)?.get("totalMilliseconds") as? JsonPrimitive)
                ?.longOrNull
            ExternalTopTrack(
                title = title,
                artist = artists.joinToString(", "),
                album = albumObj?.get("name")?.jsonPrimitive?.contentOrNull?.trim(),
                durationMs = durationMs,
                artworkUrl = artwork,
                sourceLabel = "Spotify",
            )
        }
    }

    companion object {
        private const val CACHE_TTL_MS = 10L * 60_000L
        private const val ARTIST_OVERVIEW_OPERATION = "queryArtistOverview"
        private const val SPOTIFY_PATHFINDER_URL = "https://api-partner.spotify.com/pathfinder/v2/query"
        // Last known hash; normally refreshed from the web player bundles.
        private const val FALLBACK_ARTIST_OVERVIEW_HASH =
            "4bc52527bb77a5f8bbb9afe491e9aa725698d29ab73bff58d49169ee29800167"
        private const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Safari/537.36"
    }
}
