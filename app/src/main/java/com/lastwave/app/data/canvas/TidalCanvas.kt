package com.lastwave.app.data.canvas

import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Shared process-wide circuit breaker for unauthenticated Tidal public search endpoints.
 * Prevents repeated HTTP 401/403 storms when Tidal rotates or revokes the public embed token.
 */
internal object TidalApiCircuitBreaker {
    private const val TAG = "TidalCircuitBreaker"
    private const val TRIP_DURATION_MS = 6L * 60L * 60L * 1000L // 6 hours
    private val disabledUntilMs = AtomicLong(0L)

    fun isOpen(nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs < disabledUntilMs.get()

    fun recordHttpStatus(code: Int, nowMs: Long = System.currentTimeMillis()) {
        if (code == 401 || code == 403) {
            val prev = disabledUntilMs.getAndSet(nowMs + TRIP_DURATION_MS)
            if (nowMs >= prev) {
                Log.w(TAG, "Tidal public search rejected (HTTP $code) — pausing Tidal lookups for 6h")
            }
        }
    }

    internal fun resetForTesting() {
        disabledUntilMs.set(0L)
    }
}

/**
 * Tidal's video cover — square 1280x1280 looping clips.
 *
 * Read through the public search endpoint Tidal's embeddable player uses (no account needed).
 * The track search resolves the album object, which carries a `videoCover` UUID,
 * expandable into a fixed URL on Tidal's CDN.
 */
object TidalCanvas {

    private const val TAG = "TidalCanvas"
    private const val SEARCH = "https://api.tidal.com/v1/search"
    @Volatile private var runtimeToken: String = ""

    fun setRuntimeToken(token: String?) {
        runtimeToken = token?.trim().orEmpty()
    }

    internal fun activeTokenOrNull(): String? = runtimeToken.takeIf { it.isNotBlank() }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val countryCode: String by lazy {
        Locale.getDefault().country.takeIf { it.length == 2 }?.uppercase(Locale.ROOT) ?: "US"
    }

    private fun tidalGet(client: OkHttpClient, url: String): String? {
        val token = activeTokenOrNull() ?: return null
        if (TidalApiCircuitBreaker.isOpen()) return null
        val req = Request.Builder()
            .url(url)
            .header("X-Tidal-Token", token)
            .header("User-Agent", CANVAS_UA)
            .build()
        return try {
            client.newCall(req).execute().use { response ->
                TidalApiCircuitBreaker.recordHttpStatus(response.code)
                if (response.isSuccessful) response.body?.string() else null
            }
        } catch (e: Exception) {
            Log.w(TAG, "GET $url failed: ${e.message}")
            null
        }
    }

    fun search(client: OkHttpClient, title: String, artist: String, album: String?): CanvasArtwork? {
        if (TidalApiCircuitBreaker.isOpen()) return null
        val query = if (album.isNullOrBlank()) "$artist $title" else "$album $artist $title"
        val url = SEARCH.toHttpUrl().newBuilder()
            .addQueryParameter("query", query)
            .addQueryParameter("limit", "10")
            .addQueryParameter("types", "TRACKS")
            .addQueryParameter("countryCode", countryCode)
            .build()
            .toString()

        val body = tidalGet(client, url)
            ?: return null
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null

        val items = root["tracks"]?.jsonObject?.get("items")?.jsonArray ?: return null

        for (item in items) {
            val track = item as? JsonObject ?: continue
            val trackTitle = track["title"]?.jsonPrimitive?.contentOrNull ?: continue

            val artists = track["artists"]?.jsonArray
                ?.mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull }
                .orEmpty()

            if (!isMatch(trackTitle, artists, title, artist)) continue

            val albumObj = track["album"]?.jsonObject
            val videoCover = albumObj?.get("videoCover")?.jsonPrimitive?.contentOrNull
            if (videoCover.isNullOrBlank()) continue
            val videoUrl = coverUrl(videoCover) ?: continue

            Log.d(TAG, "Video cover found for '$trackTitle' by ${artists.joinToString()}")
            return CanvasArtwork(
                url = videoUrl,
                title = trackTitle,
                artist = artists.joinToString(", ").ifBlank { null },
                album = albumObj["title"]?.jsonPrimitive?.contentOrNull,
                source = CanvasSource.TIDAL,
            )
        }
        return null
    }

    fun searchAlbum(client: OkHttpClient, album: String, artist: String): CanvasArtwork? {
        if (TidalApiCircuitBreaker.isOpen()) return null
        val url = SEARCH.toHttpUrl().newBuilder()
            .addQueryParameter("query", "$album $artist")
            .addQueryParameter("limit", "10")
            .addQueryParameter("types", "ALBUMS")
            .addQueryParameter("countryCode", countryCode)
            .build()
            .toString()

        val body = tidalGet(client, url)
            ?: return null
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val items = root["albums"]?.jsonObject?.get("items")?.jsonArray ?: return null

        for (item in items) {
            val record = item as? JsonObject ?: continue
            val recordTitle = record["title"]?.jsonPrimitive?.contentOrNull ?: continue
            val artists = record["artists"]?.jsonArray
                ?.mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.contentOrNull }
                .orEmpty()

            if (!isMatch(recordTitle, artists, album, artist)) continue

            val videoCover = record["videoCover"]?.jsonPrimitive?.contentOrNull
            if (videoCover.isNullOrBlank()) continue
            val videoUrl = coverUrl(videoCover) ?: continue

            Log.d(TAG, "Video cover found for album '$recordTitle' by ${artists.joinToString()}")
            return CanvasArtwork(
                url = videoUrl,
                title = recordTitle,
                artist = artists.joinToString(", ").ifBlank { null },
                album = recordTitle,
                source = CanvasSource.TIDAL,
            )
        }
        return null
    }

    private fun isMatch(
        gotName: String,
        gotArtists: List<String>,
        wantName: String,
        wantArtist: String,
    ): Boolean {
        if (gotName.normalizeForMatch() != wantName.normalizeForMatch()) return false
        val wanted = splitArtists(wantArtist)
        val credited = gotArtists.map { it.normalizeForMatch() }.filter { it.isNotBlank() }
        if (wanted.isEmpty() || credited.isEmpty()) return false
        return wanted.all { want -> credited.any { it == want || it.contains(want) || want.contains(it) } }
    }

    internal fun coverUrl(id: String): String? {
        val parts = id.split("-")
        if (parts.size != 5) return null
        return "https://resources.tidal.com/videos/${parts.joinToString("/")}/1280x1280.mp4"
    }
}
