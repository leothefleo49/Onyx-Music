package com.lastwave.app.data.search

import android.util.Log
import com.lastwave.app.data.music.YouTubeMusicTrack
import com.lastwave.app.data.music.YouTubePlaylistResult
import com.lastwave.app.data.spotify.SpotifyAuthRepository
import com.lastwave.app.data.spotify.SpotifyPreferences
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

private const val TAG = "MultiSourceSearch"
private const val SEARCH_TIMEOUT_MS = 4_000L
private const val PLAYLIST_TIMEOUT_MS = 6_000L

/**
 * Multi-source public + authenticated music catalog search & fast playlist loader
 * supplementing YouTube Music with Deezer, Apple Music / iTunes, and Spotify (when connected).
 *
 * Every source is fault-isolated with tight timeouts so a slow or rate-limited provider
 * can never stall search results.
 */
@Singleton
class MultiSourceCatalogSearch @Inject constructor(
    okHttpClient: OkHttpClient,
    private val spotifyAuth: SpotifyAuthRepository,
    private val spotifyPreferences: SpotifyPreferences,
) {
    private val searchClient = okHttpClient.newBuilder()
        .callTimeout(SEARCH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()
    private val playlistClient = okHttpClient.newBuilder()
        .callTimeout(PLAYLIST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()
    private val spotifySearchBackoffUntilMs = AtomicLong(0L)

    // -------------------------------------------------------------------------
    // Deezer Public Catalog (no login required, ~150-250ms JSON REST)
    // -------------------------------------------------------------------------

    suspend fun searchDeezerPlaylists(query: String, limit: Int = 25): List<SearchResultItem> = withContext(Dispatchers.IO) {
        val body = getJson("https://api.deezer.com/search/playlist?q=${encode(query)}&limit=$limit") ?: return@withContext emptyList()
        parseDeezerPlaylists(body)
    }

    suspend fun searchDeezerAlbums(query: String, limit: Int = 20): List<SearchResultItem> = withContext(Dispatchers.IO) {
        val body = getJson("https://api.deezer.com/search/album?q=${encode(query)}&limit=$limit") ?: return@withContext emptyList()
        parseDeezerAlbums(body)
    }

    suspend fun searchDeezerArtists(query: String, limit: Int = 15): List<SearchResultItem> = withContext(Dispatchers.IO) {
        val body = getJson("https://api.deezer.com/search/artist?q=${encode(query)}&limit=$limit") ?: return@withContext emptyList()
        parseDeezerArtists(body)
    }

    suspend fun searchDeezerTracks(query: String, limit: Int = 20): List<SearchResultItem> = withContext(Dispatchers.IO) {
        val body = getJson("https://api.deezer.com/search/track?q=${encode(query)}&limit=$limit") ?: return@withContext emptyList()
        parseDeezerTracks(body)
    }

    /**
     * Fetches a Deezer playlist (`dz_<id>`) in a single fast request (~200ms),
     * returning full track metadata + HD artwork ready for immediate display & playback.
     */
    suspend fun fetchDeezerPlaylist(playlistId: String): YouTubePlaylistResult? = withContext(Dispatchers.IO) {
        val cleanId = playlistId.removePrefix("dz_").removePrefix("deezer:").trim()
        if (cleanId.isBlank() || !cleanId.all { it.isDigit() }) return@withContext null
        val req = Request.Builder()
            .url("https://api.deezer.com/playlist/$cleanId")
            .header("User-Agent", UA)
            .header("Accept", "application/json")
            .get()
            .build()
        val body = try {
            playlistClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() else null
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            Log.w(TAG, "Deezer playlist $cleanId failed: ${e.message}")
            null
        } ?: return@withContext null
        parseDeezerPlaylistDetail("dz_$cleanId", body)
    }

    // -------------------------------------------------------------------------
    // Spotify Catalog Search (when Spotify account is connected)
    // -------------------------------------------------------------------------

    suspend fun searchSpotifyPlaylists(query: String, limit: Int = 20): List<SearchResultItem> =
        searchSpotify(query, "playlist", limit)?.let(::parseSpotifyPlaylists).orEmpty()

    suspend fun searchSpotifyAlbums(query: String, limit: Int = 15): List<SearchResultItem> =
        searchSpotify(query, "album", limit)?.let(::parseSpotifyAlbums).orEmpty()

    suspend fun searchSpotifyArtists(query: String, limit: Int = 15): List<SearchResultItem> =
        searchSpotify(query, "artist", limit)?.let(::parseSpotifyArtists).orEmpty()

    suspend fun searchSpotifyTracks(query: String, limit: Int = 20): List<SearchResultItem> =
        searchSpotify(query, "track", limit)?.let(::parseSpotifyTracks).orEmpty()

    private suspend fun searchSpotify(query: String, type: String, limit: Int): String? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (now < spotifySearchBackoffUntilMs.get()) return@withContext null
        val connected = runCatching { spotifyPreferences.isConnected.first() }.getOrDefault(false)
        if (!connected) return@withContext null
        val token = runCatching { spotifyAuth.getPersonalToken() }.getOrNull() ?: return@withContext null
        val url = "https://api.spotify.com/v1/search?q=${encode(query)}&type=$type&limit=$limit"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .header("User-Agent", UA)
            .get()
            .build()
        try {
            searchClient.newCall(req).execute().use { resp ->
                if (resp.code == 429) {
                    val retrySec = resp.header("Retry-After")?.trim()?.toLongOrNull()?.coerceIn(30L, 300L) ?: 90L
                    spotifySearchBackoffUntilMs.set(System.currentTimeMillis() + retrySec * 1000L)
                    return@withContext null
                }
                if (resp.isSuccessful) resp.body?.string() else null
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            null
        }
    }

    // -------------------------------------------------------------------------
    // Apple Music / iTunes Public Catalog (no login required, HD album art)
    // -------------------------------------------------------------------------

    suspend fun searchItunesAlbums(query: String, limit: Int = 15): List<SearchResultItem> = withContext(Dispatchers.IO) {
        val body = getJson("https://itunes.apple.com/search?term=${encode(query)}&media=music&entity=album&limit=$limit")
            ?: return@withContext emptyList()
        parseItunesAlbums(body)
    }

    private fun getJson(url: String): String? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept", "application/json")
            .get()
            .build()
        return try {
            searchClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() else null
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            null
        }
    }

    private fun encode(s: String): String = URLEncoder.encode(s.trim(), "UTF-8")

    companion object {
        private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        // -------------------------------------------------------------------------
        // Pure JSON Parsers (unit-testable without network or Hilt mocks)
        // -------------------------------------------------------------------------

        internal fun parseDeezerPlaylists(body: String): List<SearchResultItem> {
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
            val data = root["data"] as? JsonArray ?: return emptyList()
            return data.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val title = (obj["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (title.isBlank()) return@mapNotNull null
                val nbTracks = (obj["nb_tracks"] as? JsonPrimitive)?.intOrNull ?: 0
                if (nbTracks == 0) return@mapNotNull null
                val creator = (obj["user"] as? JsonObject)?.get("name")?.let { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                val art = (obj["picture_xl"] as? JsonPrimitive)?.contentOrNull
                    ?: (obj["picture_big"] as? JsonPrimitive)?.contentOrNull
                    ?: (obj["picture_medium"] as? JsonPrimitive)?.contentOrNull
                val subtitleParts = buildList {
                    add("Deezer")
                    if (!creator.isNullOrBlank()) add(creator)
                    if (nbTracks > 0) add("$nbTracks tracks")
                }
                SearchResultItem(
                    name = title,
                    artist = creator ?: "Deezer",
                    artworkUrl = art,
                    subtitle = subtitleParts.joinToString(" • "),
                    entityId = "dz_$id",
                )
            }
        }

        internal fun parseDeezerPlaylistDetail(entityId: String, body: String): YouTubePlaylistResult? {
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
            val title = (root["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty().ifBlank { "Deezer Playlist" }
            val creator = (root["creator"] as? JsonObject)?.get("name")?.let { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                ?: "Deezer"
            val art = (root["picture_xl"] as? JsonPrimitive)?.contentOrNull
                ?: (root["picture_big"] as? JsonPrimitive)?.contentOrNull
                ?: (root["picture_medium"] as? JsonPrimitive)?.contentOrNull
            val tracksData = root["tracks"]?.jsonObject?.get("data") as? JsonArray ?: return null
            val tracks = tracksData.mapNotNull { el ->
                val t = el as? JsonObject ?: return@mapNotNull null
                val trackTitle = (t["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val artistName = (t["artist"] as? JsonObject)?.get("name")?.let { (it as? JsonPrimitive)?.contentOrNull?.trim() }.orEmpty()
                if (trackTitle.isBlank() || artistName.isBlank()) return@mapNotNull null
                val albumObj = t["album"] as? JsonObject
                val albumTitle = (albumObj?.get("title") as? JsonPrimitive)?.contentOrNull?.trim()
                val trackArt = (albumObj?.get("cover_xl") as? JsonPrimitive)?.contentOrNull
                    ?: (albumObj?.get("cover_big") as? JsonPrimitive)?.contentOrNull
                    ?: art
                val durationSec = (t["duration"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
                YouTubeMusicTrack(
                    videoId = "",
                    title = trackTitle,
                    artist = artistName,
                    album = albumTitle,
                    artworkUrl = trackArt,
                    durationSeconds = durationSec,
                )
            }
            if (tracks.isEmpty()) return null
            val total = (root["nb_tracks"] as? JsonPrimitive)?.intOrNull ?: tracks.size
            return YouTubePlaylistResult(
                id = entityId,
                title = title,
                author = "Deezer • $creator",
                artworkUrl = art ?: tracks.firstOrNull()?.artworkUrl,
                trackCount = maxOf(total, tracks.size),
                tracks = tracks,
                isComplete = true,
            )
        }

        internal fun parseDeezerAlbums(body: String): List<SearchResultItem> {
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
            val data = root["data"] as? JsonArray ?: return emptyList()
            return data.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val title = (obj["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val artist = (obj["artist"] as? JsonObject)?.get("name")?.let { (it as? JsonPrimitive)?.contentOrNull?.trim() }.orEmpty()
                if (title.isBlank() || artist.isBlank()) return@mapNotNull null
                val nbTracks = (obj["nb_tracks"] as? JsonPrimitive)?.intOrNull
                val art = (obj["cover_xl"] as? JsonPrimitive)?.contentOrNull
                    ?: (obj["cover_big"] as? JsonPrimitive)?.contentOrNull
                val sub = buildList {
                    add(artist)
                    if (nbTracks != null && nbTracks > 0) add("$nbTracks tracks")
                    add("Deezer")
                }.joinToString(" • ")
                SearchResultItem(
                    name = title,
                    artist = artist,
                    artworkUrl = art,
                    subtitle = sub,
                    entityId = null,
                )
            }
        }

        internal fun parseDeezerArtists(body: String): List<SearchResultItem> {
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
            val data = root["data"] as? JsonArray ?: return emptyList()
            return data.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (name.isBlank()) return@mapNotNull null
                val art = (obj["picture_xl"] as? JsonPrimitive)?.contentOrNull
                    ?: (obj["picture_big"] as? JsonPrimitive)?.contentOrNull
                SearchResultItem(
                    name = name,
                    artworkUrl = art,
                    subtitle = "Artist • Deezer",
                    entityId = null,
                )
            }
        }

        internal fun parseDeezerTracks(body: String): List<SearchResultItem> {
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
            val data = root["data"] as? JsonArray ?: return emptyList()
            return data.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val title = (obj["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val artist = (obj["artist"] as? JsonObject)?.get("name")?.let { (it as? JsonPrimitive)?.contentOrNull?.trim() }.orEmpty()
                if (title.isBlank() || artist.isBlank()) return@mapNotNull null
                val albumObj = obj["album"] as? JsonObject
                val album = (albumObj?.get("title") as? JsonPrimitive)?.contentOrNull?.trim()
                val art = (albumObj?.get("cover_xl") as? JsonPrimitive)?.contentOrNull
                    ?: (albumObj?.get("cover_big") as? JsonPrimitive)?.contentOrNull
                val durSec = (obj["duration"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L }
                SearchResultItem(
                    name = title,
                    artist = artist,
                    artworkUrl = art,
                    subtitle = album?.takeIf { it.isNotBlank() } ?: "Deezer",
                    durationMs = durSec?.times(1_000L),
                )
            }
        }

        internal fun parseSpotifyPlaylists(body: String): List<SearchResultItem> {
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
            val items = root["playlists"]?.jsonObject?.get("items") as? JsonArray ?: return emptyList()
            return items.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (name.isBlank()) return@mapNotNull null
                val owner = (obj["owner"] as? JsonObject)?.get("display_name")?.let { (it as? JsonPrimitive)?.contentOrNull?.trim() }
                val total = (obj["tracks"] as? JsonObject)?.get("total")?.let { (it as? JsonPrimitive)?.intOrNull }
                val art = (obj["images"] as? JsonArray)?.firstOrNull()?.let {
                    (it as? JsonObject)?.get("url")?.let { u -> (u as? JsonPrimitive)?.contentOrNull }
                }
                val sub = buildList {
                    add("Spotify")
                    if (!owner.isNullOrBlank()) add(owner)
                    if (total != null && total > 0) add("$total tracks")
                }.joinToString(" • ")
                SearchResultItem(
                    name = name,
                    artist = owner ?: "Spotify",
                    artworkUrl = art,
                    subtitle = sub,
                    entityId = "sp_$id",
                )
            }
        }

        internal fun parseSpotifyAlbums(body: String): List<SearchResultItem> {
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
            val items = root["albums"]?.jsonObject?.get("items") as? JsonArray ?: return emptyList()
            return items.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val artist = (obj["artists"] as? JsonArray)?.mapNotNull {
                    (it as? JsonObject)?.get("name")?.let { n -> (n as? JsonPrimitive)?.contentOrNull?.trim() }
                }?.joinToString(", ").orEmpty()
                if (name.isBlank() || artist.isBlank()) return@mapNotNull null
                val year = (obj["release_date"] as? JsonPrimitive)?.contentOrNull?.take(4)
                val art = (obj["images"] as? JsonArray)?.firstOrNull()?.let {
                    (it as? JsonObject)?.get("url")?.let { u -> (u as? JsonPrimitive)?.contentOrNull }
                }
                val sub = listOfNotNull(artist, year, "Spotify").joinToString(" • ")
                SearchResultItem(
                    name = name,
                    artist = artist,
                    artworkUrl = art,
                    subtitle = sub,
                    entityId = null,
                )
            }
        }

        internal fun parseSpotifyArtists(body: String): List<SearchResultItem> {
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
            val items = root["artists"]?.jsonObject?.get("items") as? JsonArray ?: return emptyList()
            return items.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (name.isBlank()) return@mapNotNull null
                val art = (obj["images"] as? JsonArray)?.firstOrNull()?.let {
                    (it as? JsonObject)?.get("url")?.let { u -> (u as? JsonPrimitive)?.contentOrNull }
                }
                SearchResultItem(
                    name = name,
                    artworkUrl = art,
                    subtitle = "Artist • Spotify",
                    entityId = null,
                )
            }
        }

        internal fun parseSpotifyTracks(body: String): List<SearchResultItem> {
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
            val items = root["tracks"]?.jsonObject?.get("items") as? JsonArray ?: return emptyList()
            return items.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val artist = (obj["artists"] as? JsonArray)?.mapNotNull {
                    (it as? JsonObject)?.get("name")?.let { n -> (n as? JsonPrimitive)?.contentOrNull?.trim() }
                }?.joinToString(", ").orEmpty()
                if (name.isBlank() || artist.isBlank()) return@mapNotNull null
                val albumObj = obj["album"] as? JsonObject
                val album = (albumObj?.get("name") as? JsonPrimitive)?.contentOrNull?.trim()
                val art = (albumObj?.get("images") as? JsonArray)?.firstOrNull()?.let {
                    (it as? JsonObject)?.get("url")?.let { u -> (u as? JsonPrimitive)?.contentOrNull }
                }
                val durMs = (obj["duration_ms"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L }
                SearchResultItem(
                    name = name,
                    artist = artist,
                    artworkUrl = art,
                    subtitle = album?.takeIf { it.isNotBlank() } ?: "Spotify",
                    durationMs = durMs,
                )
            }
        }

        internal fun parseItunesAlbums(body: String): List<SearchResultItem> {
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
            val results = root["results"] as? JsonArray ?: return emptyList()
            return results.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val title = (obj["collectionName"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val artist = (obj["artistName"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (title.isBlank() || artist.isBlank()) return@mapNotNull null
                val art = (obj["artworkUrl100"] as? JsonPrimitive)?.contentOrNull
                    ?.replace("100x100bb", "600x600bb")
                val year = (obj["releaseDate"] as? JsonPrimitive)?.contentOrNull?.take(4)
                SearchResultItem(
                    name = title,
                    artist = artist,
                    artworkUrl = art,
                    subtitle = listOfNotNull(artist, year, "Apple Music").joinToString(" • "),
                    entityId = null,
                )
            }
        }

        /** Interleaves multiple ranked source lists cleanly while deduplicating by [keyOf]. */
        fun <T> interleaveDistinct(
            lists: List<List<T>>,
            limit: Int,
            keyOf: (T) -> String,
        ): List<T> {
            val out = ArrayList<T>(limit)
            val seen = HashSet<String>(limit * 2)
            val iterators = lists.map { it.iterator() }
            while (out.size < limit) {
                var progressed = false
                for (it in iterators) {
                    while (it.hasNext() && out.size < limit) {
                        val item = it.next()
                        val key = keyOf(item).lowercase(Locale.ROOT).trim()
                        if (key.isNotBlank() && seen.add(key)) {
                            out += item
                            progressed = true
                            break
                        }
                    }
                    if (out.size >= limit) break
                }
                if (!progressed) break
            }
            return out
        }
    }
}
