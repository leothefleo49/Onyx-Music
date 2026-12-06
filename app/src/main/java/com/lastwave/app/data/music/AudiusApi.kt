package com.lastwave.app.data.music

import com.lastwave.app.data.artwork.awaitSuccessfulBodyOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Public Audius catalog. Its streams are usually 320 kbps MP3, so this gives
 * Onyx a second lossy source that is not limited by YouTube's ~160 kbps Opus
 * ceiling, and a download fallback when a track has no YouTube upload at all.
 */
@Singleton
class AudiusApi @Inject constructor(
    private val http: OkHttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val searchCache = ConcurrentHashMap<String, CachedSearch>()

    data class AudiusTrack(
        val id: String,
        val title: String,
        val artist: String,
        val album: String?,
        val artworkUrl: String?,
        val durationMs: Long?,
        val streamUrl: String,
    )

    suspend fun search(title: String, artist: String, limit: Int = 8): List<AudiusTrack> = withContext(Dispatchers.IO) {
        if (title.isBlank()) return@withContext emptyList()
        val query = listOf(title.trim(), artist.trim()).filter { it.isNotBlank() }.joinToString(" ")
        val key = query.lowercase()
        searchCache[key]?.takeIf { System.currentTimeMillis() - it.atMs < 5 * 60_000L }?.let { return@withContext it.tracks }
        val url = "$BASE/tracks/search?query=${URLEncoder.encode(query, "UTF-8")}&app_name=$APP_NAME&limit=${limit.coerceIn(1, 20)}"
        val body = runCatching {
            val request = Request.Builder().url(url).header("Accept", "application/json").build()
            http.newCall(request).awaitSuccessfulBodyOrNull()
        }.getOrNull() ?: return@withContext emptyList()
        val tracks = runCatching { parse(body) }.getOrDefault(emptyList())
        if (tracks.isNotEmpty()) {
            if (searchCache.size > 80) searchCache.clear()
            searchCache[key] = CachedSearch(System.currentTimeMillis(), tracks)
        }
        tracks
    }

    suspend fun findBest(
        title: String,
        artist: String,
        expectedDurationMs: Long? = null,
    ): AudiusTrack? {
        if (title.isBlank()) return null
        return search(title, artist, limit = 10)
            .mapNotNull { track ->
                if (track.title.isBlank() || track.streamUrl.isBlank()) return@mapNotNull null
                val durationOk = expectedDurationMs == null || expectedDurationMs <= 0L ||
                    track.durationMs == null || track.durationMs <= 0L ||
                    kotlin.math.abs(track.durationMs - expectedDurationMs) <= 30_000L
                val titleOk = TextMatch.isSafeTitleMatch(track.title, title, artist)
                val artistOk = artist.isBlank() ||
                    TextMatch.isVerifiedArtistMatch(track.artist, artist, track.title)
                if (!(titleOk && artistOk && durationOk)) return@mapNotNull null
                val score =
                    (if (TextMatch.normalize(track.title) == TextMatch.normalize(title)) 200 else 0) +
                        (if (TextMatch.normalize(track.artist) == TextMatch.normalize(artist)) 120 else 0) +
                        (if (durationOk && expectedDurationMs != null && track.durationMs != null) 50 else 0)
                score to track
            }
            .maxByOrNull { it.first }
            ?.second
    }

    private fun parse(body: String): List<AudiusTrack> {
        val root = json.parseToJsonElement(body).jsonObject
        return root["data"]?.jsonArray.orEmpty().mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val title = obj["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val user = obj["user"]?.jsonObject
            val artist = user?.get("name")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val artwork = obj["artwork"]?.jsonObject
                ?: obj["cover_art_sizes"]?.jsonPrimitive?.contentOrNull?.let { null }
            val artworkUrl = artwork?.get("1000x1000")?.jsonPrimitive?.contentOrNull
                ?: artwork?.get("480x480")?.jsonPrimitive?.contentOrNull
                ?: artwork?.get("150x150")?.jsonPrimitive?.contentOrNull
            val durationSec = obj["duration"]?.jsonPrimitive?.longOrNull
                ?: obj["duration"]?.jsonPrimitive?.intOrNull?.toLong()
            AudiusTrack(
                id = id,
                title = title,
                artist = artist.ifBlank { "Audius" },
                album = obj["album_backlink"]?.jsonObject?.get("playlist_name")?.jsonPrimitive?.contentOrNull,
                artworkUrl = artworkUrl,
                durationMs = durationSec?.takeIf { it > 0 }?.times(1_000L),
                streamUrl = "$BASE/tracks/$id/stream?app_name=$APP_NAME",
            )
        }
    }

    private data class CachedSearch(val atMs: Long, val tracks: List<AudiusTrack>)

    private companion object {
        const val BASE = "https://discoveryprovider.audius.co/v1"
        const val APP_NAME = "OnyxMusic"
    }
}
